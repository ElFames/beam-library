package es.fames.beam.connection

import es.fames.beam.core.BeamIO
import es.fames.beam.core.BeamCrypto
import es.fames.beam.core.BeamProtocol
import es.fames.beam.core.DeviceHistoryStore
import es.fames.beam.core.DeviceIdentity
import es.fames.beam.core.LinkState
import es.fames.beam.core.Log
import es.fames.beam.core.BeamPorts
import es.fames.beam.core.PeerRole
import es.fames.beam.core.SecureChannel
import es.fames.beam.sdk.models.BeamResult
import es.fames.beam.sdk.models.ControlMessage
import es.fames.beam.sdk.models.EphemeralOffer
import es.fames.beam.sdk.models.HandshakeHello
import es.fames.beam.sdk.models.PURPOSE_BULK
import es.fames.beam.sdk.models.PURPOSE_MAIN
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import kotlin.io.encoding.Base64

/**
 * Implementación única de [BeamConnection] para Desktop y Android (ambos JVM).
 * Simétrica: cualquier instancia anuncia, descubre, acepta y conecta — solo hay
 * dos [PeerRole] (HUB, NODE), ambos hablan el protocolo completo.
 *
 * Puertos (ver [BeamPorts]): el de descubrimiento sale del [appId]; el TCP lo elige el sistema
 * ([requestedTcpPort] = 0) y se anuncia en el beacon. Los tests fijan los dos.
 */
internal class MeshBeamConnection(
    override val appId: String,
    private val beaconPort: Int = BeamPorts.discoveryPort(appId),
    private val requestedTcpPort: Int = 0,
    private val beaconIntervalMs: Long = 3000,
    private val codePairingTimeoutMs: Long = 15_000,
    private val handshakeTimeoutMs: Int = 10_000,
) : BeamConnection {

    private class PeerSession(
        val id: String,
        val role: PeerRole,
        val deviceType: String,
        val name: String,
        val publicKeyBase64: String,
        val socket: Socket,
        val channel: SecureChannel,
        /** Donde escucha el peer: para abrirle el socket BULK (0 = no se sabe, no hay BULK). */
        val peerTcpPort: Int,
        val writeMutex: Mutex = Mutex(),
        var readJob: Job? = null
    ) {
        val remoteHost: String? get() = socket.inetAddress?.hostAddress
        val bulkMutex = Mutex()
        /** Nuestro socket BULK hacia él (solo escribimos). null = aún no abierto. */
        @Volatile var bulkOut: BulkLink? = null
        /** No se pudo abrir: esta sesión manda lo pesado por el principal, siempre (ver [send]). */
        @Volatile var bulkUnavailable = false
        /** Sus sockets BULK hacia nosotros (solo leemos). */
        val bulkIns = mutableListOf<Socket>()
    }

    private class BulkLink(val socket: Socket, val channel: SecureChannel, val writeMutex: Mutex = Mutex())

    /** Resultado de la negociación (hola + clave efímera firmada + ECDH) de una conexión nueva. */
    internal sealed class Negotiation {
        class Ok(val hello: HandshakeHello, val channel: SecureChannel) : Negotiation()
        class Rejected(val reason: String) : Negotiation()
    }

    /** Por qué se está intentando ESTA conexión saliente — determina cómo resolver el handshake. */
    private sealed class PairingIntent {
        data class Code(val code: String, val result: CompletableDeferred<BeamResult<Unit>>) : PairingIntent()
    }

    private lateinit var identity: DeviceIdentity
    private lateinit var history: DeviceHistoryStore
    private var deviceName: String = "Beam device"
    private var myRole: PeerRole = PeerRole.HUB
    private var myDeviceType: String = "movil"

    private val scope = CoroutineScope(BeamIO + SupervisorJob())
    private val stateMutex = Mutex()

    private var serverSocket: ServerSocket? = null

    override val tcpPort: Int? get() = serverSocket?.takeIf { !it.isClosed }?.localPort
    private var udpSocket: DatagramSocket? = null
    private var beaconSendJob: Job? = null
    private var beaconListenJob: Job? = null
    private var acceptJob: Job? = null

    private val peers = mutableMapOf<String, PeerSession>()
    private val orphanBulkIns = mutableMapOf<String, MutableList<Socket>>()
    private val connectingIds = mutableSetOf<String>()
    private val pairingResultDeferreds = mutableMapOf<String, CompletableDeferred<BeamResult<Unit>>>()

    /** Desde cuándo se ve el beacon de un peer vinculado sin estar conectados (ver [onBeaconReceived]). */
    private val unconnectedSince = mutableMapOf<String, Long>()

    /** Última vez que se le contestó a cada IP con un beacon unicast (ver [replyToBeacon]). */
    private val lastUnicastReply = mutableMapOf<String, Long>()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    override val discoveredDevices = _discoveredDevices.asStateFlow()

    private val _connectedPeers = MutableStateFlow<List<String>>(emptyList())
    override val connectedPeers = _connectedPeers.asStateFlow()

    private val _linkEvents = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 16)
    override val linkEvents = _linkEvents.asSharedFlow()

    private val _sessionOpened = MutableSharedFlow<String>(extraBufferCapacity = 16)
    override val sessionOpened = _sessionOpened.asSharedFlow()

    private val _incomingMessages = MutableSharedFlow<IncomingMessage>(extraBufferCapacity = 8)
    override val incomingMessages = _incomingMessages.asSharedFlow()

    private val _pairingCode = MutableStateFlow<String?>(null)
    override val pairingCode = _pairingCode.asStateFlow()

    override fun start(identity: DeviceIdentity, history: DeviceHistoryStore, deviceName: String, myRole: PeerRole, deviceType: String) {
        if (acceptJob?.isActive == true) stop()
        this.identity = identity
        this.history = history
        this.deviceName = deviceName
        this.myRole = myRole
        this.myDeviceType = deviceType

        // Sin SO_REUSEADDR en el de descubrimiento: si otra app de este dispositivo ya tiene el
        // mismo puerto, mejor fallar aquí con un error claro que repartirse los beacons en
        // silencio (un unicast solo le llega a uno de los dos sockets).
        udpSocket = try {
            DatagramSocket(null).apply {
                broadcast = true
                bind(java.net.InetSocketAddress(beaconPort))
                soTimeout = 1000
            }
        } catch (e: java.net.BindException) {
            throw IllegalStateException(
                "El puerto de descubrimiento $beaconPort ya está en uso (¿otra app con Beam a la que le toca " +
                    "el mismo? Se puede forzar otro con BeamSdk.init(discoveryPort = ...))", e,
            )
        }
        serverSocket = try {
            ServerSocket(requestedTcpPort)
        } catch (e: Exception) {
            runCatching { udpSocket?.close() }
            throw e
        }

        refreshPairingCode()
        beaconSendJob = scope.launch { beaconSendLoop() }
        beaconListenJob = scope.launch { beaconListenLoop() }
        acceptJob = scope.launch { acceptLoop() }
        Log.i("Mesh iniciado: app=$appId id=${identity.id} role=$myRole tcpPort=$tcpPort beaconPort=$beaconPort")
    }

    override fun stop() {
        beaconSendJob?.cancel()
        beaconListenJob?.cancel()
        acceptJob?.cancel()
        // Síncrono a propósito: un start() justo después no debe encontrarse sesiones de antes.
        val (sessions, pending) = runBlocking {
            stateMutex.withLock {
                val s = peers.values.toList()
                val p = pairingResultDeferreds.values.toList()
                peers.clear()
                pairingResultDeferreds.clear()
                connectingIds.clear()
                unconnectedSince.clear()
                s to p
            }
        }
        runBlocking { stateMutex.withLock { orphanBulkIns.values.flatten().also { orphanBulkIns.clear() } } }
            .forEach { runCatching { it.close() } }
        sessions.forEach { session ->
            runCatching { session.socket.close() }
            session.bulkOut?.let { runCatching { it.socket.close() } }
            session.bulkIns.toList().forEach { runCatching { it.close() } }
        }
        pending.forEach { it.complete(BeamResult.Failure("Beam detenido")) }
        runCatching { serverSocket?.close() }
        runCatching { udpSocket?.close() }
        _connectedPeers.value = emptyList()
        _discoveredDevices.value = emptyList()
    }

    /**
     * Todos los dispositivos tienen siempre un código para el siguiente que quiera vincularse con
     * ellos (relación N:N: cualquiera con cualquiera). La app decide si lo enseña. Se cambia tras cada
     * vinculación y tras cada código erróneo (sin fuerza bruta).
     */
    private fun refreshPairingCode() {
        _pairingCode.value = (100_000..999_999).random().toString()
        _pairingCode.value?.let { Log.i("Código de emparejamiento: $it") }
    }

    // ---------------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------------

    /**
     * Direcciones de broadcast a las que probar, además de la global 255.255.255.255.
     * Algunos routers/mesh (o restricciones de un lado, p. ej. permiso de red local
     * de macOS) dejan pasar el broadcast dirigido a la subred (p. ej. 192.168.1.255)
     * pero no el broadcast limitado, o al revés — probar los dos multiplica las
     * posibilidades de que el beacon llegue de verdad.
     */
    private fun broadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                iface.interfaceAddresses
                    // Link-local (169.254/16, p. ej. el cable USB de un iPhone): no hay nadie de Beam
                    // detrás y el envío falla con "Host is down" en cada beacon.
                    .filterNot { it.address.isLinkLocalAddress }
                    .forEach { it.broadcast?.let(addresses::add) }
            }
        }
        addresses.add(InetAddress.getByName("255.255.255.255"))
        return addresses.distinct()
    }

    private fun currentBeacon() = Beacon(appId, identity.id, deviceName, myRole, myDeviceType, tcpPort ?: 0)

    private suspend fun beaconSendLoop() = withContext(BeamIO) {
        val socket = udpSocket ?: return@withContext
        var lastTargets = emptyList<InetAddress>()
        var lastErrors = ""
        while (isActive) {
            // En cada beacon: la red puede aparecer o cambiar después de arrancar (otra WiFi, un
            // hotspot recién creado).
            val targets = broadcastAddresses()
            if (targets != lastTargets) {
                Log.i("Beacon: enviando a ${targets.joinToString { it.hostAddress ?: "?" }} (puerto $beaconPort)")
                lastTargets = targets
            }
            val bytes = BeamProtocol.json.encodeToString(currentBeacon()).encodeToByteArray()
            val errors = targets.mapNotNull { target ->
                runCatching { socket.send(DatagramPacket(bytes, bytes.size, target, beaconPort)) }
                    .exceptionOrNull()?.let { "${target.hostAddress}: ${it.message}" }
            }
            // Basta con que salga por un destino. Y solo se avisa cuando cambia, no cada beacon.
            val failed = if (errors.size == targets.size) errors.joinToString("; ") else ""
            if (failed != lastErrors) {
                if (failed.isNotEmpty()) Log.e("Error enviando beacon: $failed")
                lastErrors = failed
            }
            delay(beaconIntervalMs)
        }
    }

    private suspend fun beaconListenLoop() = withContext(BeamIO) {
        val socket = udpSocket ?: return@withContext
        val buffer = ByteArray(1024)
        while (isActive) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val beacon = runCatching {
                    val text =
                        java.lang.String(packet.data, 0, packet.length, Charset.forName("UTF-8"))
                    BeamProtocol.json.decodeFromString<Beacon>(text.toString())
                }.getOrNull() ?: continue

                if (beacon.id == identity.id || beacon.appId != appId) continue
                val sender = packet.address ?: continue
                replyToBeacon(socket, sender)
                onBeaconReceived(beacon, sender.hostAddress ?: continue)
            } catch (_: SocketTimeoutException) {
                // normal, solo para poder revisar isActive periódicamente
            } catch (e: Exception) {
                Log.e("Error en discovery: ${e.message}")
            }
        }
    }

    /**
     * Contesta con un beacon unicast a quien nos manda el suyo: un iPhone no puede mandar
     * broadcast sin el entitlement de multicast de Apple, pero sí recibirlo y contestar por
     * unicast. Contestando los dos lados, basta con que el broadcast funcione en uno para que se
     * descubran mutuamente. Como mucho uno por intervalo de beacon y por IP.
     */
    private fun replyToBeacon(socket: DatagramSocket, address: InetAddress) {
        val key = address.hostAddress ?: return
        val now = System.currentTimeMillis()
        val due = synchronized(lastUnicastReply) {
            val last = lastUnicastReply[key]
            (last == null || now - last >= beaconIntervalMs).also { if (it) lastUnicastReply[key] = now }
        }
        if (!due) return
        runCatching {
            val bytes = BeamProtocol.json.encodeToString(currentBeacon()).encodeToByteArray()
            socket.send(DatagramPacket(bytes, bytes.size, address, beaconPort))
        }.onFailure { Log.e("No se pudo contestar el beacon de $key: ${it.message}") }
    }

    private suspend fun onBeaconReceived(beacon: Beacon, address: String) {
        val trusted = history.isActive(beacon.id)
        val isNewSighting = stateMutex.withLock {
            val current = _discoveredDevices.value
            val previous = current.firstOrNull { it.id == beacon.id }
            val updated = DiscoveredDevice(beacon.id, beacon.name, beacon.role, beacon.deviceType, address, beacon.tcpPort, trusted)
            if (previous != updated) _discoveredDevices.value = current.filterNot { it.id == beacon.id } + updated
            previous == null
        }
        if (isNewSighting) Log.i("Descubierto: ${beacon.name} (${beacon.id.take(8)}) en $address")

        // La reconexión automática (beacon -> conectar solos) SOLO aplica a un peer YA
        // vinculado y activo. Un emparejamiento nuevo es siempre una acción explícita
        // (pairWithCode) — nunca algo que dispare el discovery pasivo.
        if (!trusted) return

        val shouldConnect = stateMutex.withLock {
            if (peers.containsKey(beacon.id) || beacon.id in connectingIds) {
                unconnectedSince.remove(beacon.id)
                return@withLock false
            }
            // Hub y nodo son simétricos (los dos pueden iniciar o aceptar) — se desempata
            // por id para que no intenten conectar los dos a la vez. Pero si al que le toca no nos
            // oye (p. ej. un iPhone sin broadcast), tras un par de beacons sin conexión conectamos
            // nosotros: si al final llegan las dos, la más nueva sustituye a la otra (registerPeer).
            val now = System.currentTimeMillis()
            val since = unconnectedSince.getOrPut(beacon.id) { now }
            val myTurn = identity.id < beacon.id
            val waitedEnough = now - since >= beaconIntervalMs * 2 + 500
            (myTurn || waitedEnough).also { if (it) connectingIds.add(beacon.id) }
        }
        if (shouldConnect) scope.launch { attemptConnect(address, beacon.tcpPort, beacon.id) }
    }

    private suspend fun attemptConnect(host: String, port: Int, expectedId: String?) {
        try {
            val result = connectDirect(host, port)
            if (result is BeamResult.Failure) Log.e("Intento de conexión a $host:$port falló: ${result.message}")
        } finally {
            stateMutex.withLock { connectingIds.remove(expectedId ?: host) }
        }
    }

    // ---------------------------------------------------------------------
    // Conexión saliente / entrante
    // ---------------------------------------------------------------------

    override suspend fun connectDirect(host: String, port: Int): BeamResult<Unit> = withContext(BeamIO) {
        try {
            performHandshake(openSocket(host, port), isInitiator = true, intent = null)
            BeamResult.Success(Unit)
        } catch (e: Exception) {
            Log.e("Error conectando a $host:$port -> ${e.message}")
            BeamResult.Failure(e.message ?: "Error de conexión")
        }
    }

    override suspend fun pairWithCode(host: String, port: Int, code: String): BeamResult<Unit> = withContext(BeamIO) {
        val result = CompletableDeferred<BeamResult<Unit>>()
        try {
            performHandshake(openSocket(host, port), isInitiator = true, intent = PairingIntent.Code(code, result))
            withTimeout(codePairingTimeoutMs) { result.await() }
        } catch (e: TimeoutCancellationException) {
            BeamResult.Failure("El dispositivo no respondió al código a tiempo")
        } catch (e: Exception) {
            Log.e("Error emparejando con $host:$port -> ${e.message}")
            BeamResult.Failure(e.message ?: "Error de emparejamiento")
        }
    }

    /** Con timeout de conexión: a un host que no responde, `Socket(host, port)` tarda más de un minuto en fallar. */
    private fun openSocket(host: String, port: Int): Socket = Socket().apply {
        connect(java.net.InetSocketAddress(host, port), 5_000)
    }

    private suspend fun acceptLoop() = withContext(BeamIO) {
        val server = serverSocket ?: return@withContext
        while (isActive) {
            try {
                val client = server.accept()
                scope.launch {
                    runCatching { performHandshake(client, isInitiator = false, intent = null) }
                        .onFailure {
                            Log.e("Handshake entrante fallido: ${it.message}")
                            runCatching { client.close() }
                        }
                }
            } catch (e: Exception) {
                if (isActive) Log.e("Error aceptando conexión: ${e.message}")
            }
        }
    }

    /**
     * Protocolo ping-pong: quien inicia manda primero cada mensaje, el otro responde.
     * Evita interbloqueos por lectura simultánea sin necesitar coordinación extra.
     *
     * Tras el ECDH, quién queda "vinculado" (no solo conectado) depende de [intent]
     * — ver docs/BEAM.md §6 para el flujo de código, y la rama `else` de
     * más abajo para el caso "ni vinculado, ni intención, ni auto-link de acceptor:
     * rechazar".
     */
    private suspend fun performHandshake(socket: Socket, isInitiator: Boolean, intent: PairingIntent?) = withContext(BeamIO) {
        val negotiation = negotiate(socket, isInitiator, PURPOSE_MAIN)
        if (negotiation is Negotiation.Rejected) {
            (intent as? PairingIntent.Code)?.result?.complete(BeamResult.Failure(negotiation.reason))
            socket.close()
            return@withContext
        }
        negotiation as Negotiation.Ok
        val theirHello = negotiation.hello
        val channel = negotiation.channel
        val output = socket.getOutputStream()

        if (!isInitiator && theirHello.purpose == PURPOSE_BULK) {
            attachBulkIn(theirHello, socket, channel)
            return@withContext
        }

        val existing = history.get(theirHello.id)
        socket.soTimeout = 0

        when {
            existing?.active == true && intent == null -> {
                // Ya vinculado y activo: reconexión normal, sin volver a pasar por pairing.
                registerPeer(theirHello.id, theirHello.role, theirHello.deviceType, theirHello.name, theirHello.publicKeyBase64, socket, channel, theirHello.tcpPort)
            }

            intent is PairingIntent.Code -> {
                // Conectado, pero SIN vincular todavía: falta que el nodo confirme el código. Se
                // manda también si ya lo teníamos como activo: puede habernos olvidado.
                registerPeer(theirHello.id, theirHello.role, theirHello.deviceType, theirHello.name, theirHello.publicKeyBase64, socket, channel, theirHello.tcpPort)
                stateMutex.withLock { pairingResultDeferreds[theirHello.id] = intent.result }
                sendControlMessage(theirHello.id, ControlMessage.PairCodeSubmit(intent.code))
            }

            !isInitiator -> {
                // Un desconocido que nos conecta: registro temporal hasta su PairCodeSubmit (sin él no
                // se le entregan mensajes de aplicación y el código erróneo lo echa).
                registerPeer(theirHello.id, theirHello.role, theirHello.deviceType, theirHello.name, theirHello.publicKeyBase64, socket, channel, theirHello.tcpPort)
            }

            else -> {
                // Ni vinculado, ni intención explícita, ni auto-link de acceptor aplicable:
                // o es un desconocido, o ya tengo otro dispositivo de ese tipo vinculado.
                Log.i("Rechazando a ${theirHello.id.take(8)}: no vinculado y sin intención de emparejar")
                runCatching { BeamProtocol.sendRaw(output, encodeControl(ControlMessage.LinkStateChanged(LinkState.DESVINCULADO)), channel) }
                intent?.let { (it as? PairingIntent.Code)?.result?.complete(BeamResult.Failure("Rechazado")) }
                socket.close()
            }
        }
    }

    /**
     * Protocolo ping-pong: quien inicia manda primero cada mensaje, el otro responde. Evita
     * interbloqueos por lectura simultánea sin necesitar coordinación extra. Igual para la sesión
     * principal y para un socket BULK ([purpose]).
     */
    internal fun negotiate(socket: Socket, isInitiator: Boolean, purpose: String): Negotiation {
        // Un peer que conecta y no habla no debe bloquear un hilo para siempre; tras el handshake
        // la conexión es de larga duración y se quita el timeout.
        socket.soTimeout = handshakeTimeoutMs
        socket.keepAlive = true
        socket.tcpNoDelay = true
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val myHello = HandshakeHello(
            appId, identity.id, deviceName, myRole, myDeviceType, Base64.encode(identity.publicKeyEncoded),
            purpose = purpose, tcpPort = tcpPort ?: 0,
        )

        val theirHello: HandshakeHello
        if (isInitiator) {
            BeamProtocol.sendPlainObject(output, myHello)
            theirHello = BeamProtocol.receivePlainObject(input)
        } else {
            theirHello = BeamProtocol.receivePlainObject(input)
            BeamProtocol.sendPlainObject(output, myHello)
        }

        if (theirHello.id == identity.id) return Negotiation.Rejected("Conexión consigo mismo")
        if (theirHello.appId != appId) {
            Log.i("Rechazando a ${theirHello.id.take(8)}: es de otra app (${theirHello.appId})")
            return Negotiation.Rejected("Ese dispositivo es de otra app")
        }

        val ephemeral = BeamCrypto.generateKeyPair()
        val mySignature = BeamCrypto.sign(identity.privateKey, ephemeral.publicKeyEncoded)
        val myOffer = EphemeralOffer(Base64.encode(ephemeral.publicKeyEncoded), Base64.encode(mySignature))

        val theirOffer: EphemeralOffer
        if (isInitiator) {
            BeamProtocol.sendPlainObject(output, myOffer)
            theirOffer = BeamProtocol.receivePlainObject(input)
        } else {
            theirOffer = BeamProtocol.receivePlainObject(input)
            BeamProtocol.sendPlainObject(output, myOffer)
        }

        val theirEphemeralBytes = Base64.decode(theirOffer.publicKeyBase64)
        val validSignature = BeamCrypto.verify(
            Base64.decode(theirHello.publicKeyBase64),
            theirEphemeralBytes,
            Base64.decode(theirOffer.signatureBase64)
        )
        if (!validSignature) {
            Log.e("Firma inválida de ${theirHello.id}, cerrando conexión")
            return Negotiation.Rejected("Firma inválida")
        }
        val channel = SecureChannel(BeamCrypto.ecdh(ephemeral.privateKey, theirEphemeralBytes))
        socket.soTimeout = 0
        return Negotiation.Ok(theirHello, channel)
    }

    // ---------------------------------------------------------------------
    // Socket BULK (docs/BEAM.md §2.1)
    // ---------------------------------------------------------------------

    /**
     * Un peer nos abre su socket BULK: solo si es de confianza. Normalmente tiene sesión principal
     * y el socket queda colgado de ella; pero puede venir de otro proceso del mismo dispositivo
     * (la extensión de iOS que emite la pantalla mientras la app está suspendida), y entonces se
     * acepta suelto ([orphanBulkIns]) aunque la sesión de la app se haya caído.
     */
    private suspend fun attachBulkIn(hello: HandshakeHello, socket: Socket, channel: SecureChannel) {
        if (!history.isActive(hello.id)) {
            Log.i("Rechazando socket BULK de ${hello.id.take(8)}: no vinculado")
            socket.close()
            return
        }
        val session = stateMutex.withLock {
            peers[hello.id]?.also { it.bulkIns += socket } ?: null.also { orphanBulkIns.getOrPut(hello.id) { mutableListOf() } += socket }
        }
        scope.launch { bulkReadLoop(hello.id, session, socket, channel) }
    }

    /** Solo mensajes de aplicación: el control va siempre por el principal. */
    private suspend fun bulkReadLoop(peerId: String, session: PeerSession?, socket: Socket, channel: SecureChannel) = withContext(BeamIO) {
        val input = socket.getInputStream()
        try {
            while (isActive) {
                val frame = BeamProtocol.receiveRaw(input, channel)
                val parsed = BeamFrame.parse(frame) as? BeamFrame.Parsed.App ?: continue
                _incomingMessages.emit(IncomingMessage(peerId, parsed.type, frame, parsed.payloadOffset))
            }
        } catch (_: Exception) {
            // Se cerró (lo cierra quien lo abrió, o se cae la sesión): nada que hacer.
        } finally {
            runCatching { socket.close() }
            stateMutex.withLock {
                session?.bulkIns?.remove(socket)
                orphanBulkIns[peerId]?.remove(socket)
            }
        }
    }

    override fun peerEndpoint(peerId: String): Pair<String, Int>? = runBlocking {
        stateMutex.withLock { peers[peerId] }?.let { s -> s.remoteHost?.takeIf { s.peerTcpPort != 0 }?.let { it to s.peerTcpPort } }
    }

    override fun closeIncomingBulk(peerId: String) {
        val sockets = runBlocking {
            stateMutex.withLock { (peers[peerId]?.bulkIns.orEmpty() + orphanBulkIns[peerId].orEmpty()).toList() }
        }
        sockets.forEach { runCatching { it.close() } }
    }

    /** Nuestro socket BULK hacia [session], abriéndolo la primera vez. null = no hay (va por el principal). */
    private suspend fun bulkLinkFor(session: PeerSession): BulkLink? = session.bulkMutex.withLock {
        session.bulkOut?.let { return@withLock it }
        if (session.bulkUnavailable) return@withLock null
        val host = session.remoteHost
        val link = if (host == null || session.peerTcpPort == 0) null else withContext(BeamIO) {
            runCatching {
                val socket = openSocket(host, session.peerTcpPort)
                when (val n = negotiate(socket, isInitiator = true, purpose = PURPOSE_BULK)) {
                    is Negotiation.Ok -> if (n.hello.id == session.id) BulkLink(socket, n.channel) else null.also { socket.close() }
                    is Negotiation.Rejected -> null.also { socket.close() }
                }
            }.onFailure { Log.e("No se pudo abrir el socket BULK con ${session.id.take(8)}: ${it.message}") }.getOrNull()
        }
        // Si no se pudo, esta sesión ya no lo intenta más: cambiar de socket a mitad de una
        // secuencia (los trozos de un archivo) la desordenaría.
        if (link == null) session.bulkUnavailable = true
        // Si la sesión se cayó mientras se abría, no se queda colgado.
        if (link != null && stateMutex.withLock { peers[session.id] !== session }) {
            runCatching { link.socket.close() }
            return@withLock null
        }
        session.bulkOut = link
        link
    }

    private suspend fun registerPeer(
        id: String,
        role: PeerRole,
        deviceType: String,
        name: String,
        publicKeyBase64: String,
        socket: Socket,
        channel: SecureChannel,
        peerTcpPort: Int,
    ) {
        val session = PeerSession(id, role, deviceType, name, publicKeyBase64, socket, channel, peerTcpPort)
        // Si ya había una sesión con ese peer, la nueva la sustituye: que el otro lado haya vuelto
        // a conectar significa que la suya murió (app suspendida, cambio de red...), aunque aquí
        // el socket viejo aún no haya dado error.
        val replaced = stateMutex.withLock {
            unconnectedSince.remove(id)
            peers.put(id, session)
        }
        replaced?.let { closeSession(it) }
        session.readJob = scope.launch { readLoop(session) }
        _connectedPeers.value = stateMutex.withLock { peers.keys.toList() }
        _sessionOpened.tryEmit(id)
        Log.i("Peer conectado: $id ($role, $deviceType)" + if (replaced != null) ", sustituye a la sesión anterior" else "")
    }

    private fun encodeControl(message: ControlMessage): ByteArray =
        BeamFrame.control(Json.encodeToString(ControlMessage.serializer(), message))

    private suspend fun sendControlMessage(peerId: String, message: ControlMessage) {
        send(peerId, encodeControl(message), null, bulk = false)
    }

    private suspend fun readLoop(session: PeerSession) = withContext(BeamIO) {
        val input = session.socket.getInputStream()
        while (isActive) {
            try {
                val frame = BeamProtocol.receiveRaw(input, session.channel)
                when (val parsed = BeamFrame.parse(frame)) {
                    is BeamFrame.Parsed.Control ->
                        runCatching { Json.decodeFromString(ControlMessage.serializer(), parsed.json) }
                            .onSuccess { handleControlMessage(session, it) }
                            .onFailure { Log.e("ControlMessage desconocido de ${session.id.take(8)}: ${it.message}") }
                    is BeamFrame.Parsed.App ->
                        // Un desconocido en pleno emparejamiento todavía no puede mandar nada a la app.
                        if (history.isActive(session.id)) _incomingMessages.emit(IncomingMessage(session.id, parsed.type, frame, parsed.payloadOffset))
                        else Log.i("Mensaje de ${session.id.take(8)} descartado: aún no está vinculado")
                    null -> Log.e("Frame con formato desconocido de ${session.id.take(8)} (${frame.size}B), se descarta")
                }
            } catch (e: Exception) {
                if (cleanupPeer(session)) Log.e("Conexión con ${session.id.take(8)} perdida: ${e.message}")
                failPendingPairing(session.id, "Conexión perdida: ${e.message}")
                return@withContext
            }
        }
    }

    private suspend fun failPendingPairing(peerId: String, message: String) {
        stateMutex.withLock { pairingResultDeferreds.remove(peerId) }?.complete(BeamResult.Failure(message))
    }

    /** `trusted` de la lista de descubiertos se calcula al llegar el beacon: se actualiza ya, sin esperar al siguiente. */
    private suspend fun refreshDiscoveredTrust(deviceId: String) {
        val trusted = history.isActive(deviceId)
        stateMutex.withLock {
            _discoveredDevices.value = _discoveredDevices.value.map { if (it.id == deviceId) it.copy(trusted = trusted) else it }
        }
    }

    private suspend fun handleControlMessage(session: PeerSession, message: ControlMessage) {
        when (message) {
            is ControlMessage.LinkStateChanged -> {
                if (message.state == LinkState.DESVINCULADO) {
                    Log.i("${session.id.take(8)} nos avisa de que ya no estamos vinculados")
                    history.unlink(session.id)
                    refreshPairingCode()
                    cleanupPeer(session)
                    failPendingPairing(session.id, "El otro dispositivo ha rechazado la conexión")
                    refreshDiscoveredTrust(session.id)
                    _linkEvents.emit(LinkEvent.Unlinked(session.id))
                }
            }

            is ControlMessage.PairCodeSubmit -> {
                val expected = _pairingCode.value
                // Si ya estaba vinculado (p. ej. él nos había olvidado y vuelve a emparejar), no hay
                // nada que rechazar.
                val matches = history.isActive(session.id) || (expected != null && expected == message.code)
                if (matches) {
                    // N:N: vincular uno no desactiva a los demás.
                    history.link(session.id, session.role, session.deviceType, session.name, session.publicKeyBase64, exclusive = false)
                    refreshPairingCode()
                    sendControlMessage(session.id, ControlMessage.PairCodeResult(true))
                    refreshDiscoveredTrust(session.id)
                    _linkEvents.emit(LinkEvent.Linked(session.id, session.role, session.name))
                } else {
                    sendControlMessage(session.id, ControlMessage.PairCodeResult(false))
                    if (!history.isActive(session.id)) refreshPairingCode()
                    cleanupPeer(session)
                }
            }

            is ControlMessage.PairCodeResult -> {
                val deferred = stateMutex.withLock { pairingResultDeferreds.remove(session.id) }
                if (message.success) {
                    // N:N: vincular uno no desactiva a los demás.
                    history.link(session.id, session.role, session.deviceType, session.name, session.publicKeyBase64, exclusive = false)
                    refreshDiscoveredTrust(session.id)
                    _linkEvents.emit(LinkEvent.Linked(session.id, session.role, session.name))
                    deferred?.complete(BeamResult.Success(Unit))
                } else {
                    cleanupPeer(session)
                    deferred?.complete(BeamResult.Failure("Código incorrecto"))
                }
            }
        }
    }

    /** Cierra [session] y la quita solo si sigue siendo la vigente de ese peer. True si lo era. */
    private suspend fun cleanupPeer(session: PeerSession): Boolean {
        val removed = stateMutex.withLock {
            (peers[session.id] === session).also { if (it) peers.remove(session.id) }
        }
        closeSession(session)
        if (removed) _connectedPeers.value = stateMutex.withLock { peers.keys.toList() }
        return removed
    }

    /** La sesión y sus sockets BULK, en los dos sentidos. */
    private suspend fun closeSession(session: PeerSession) {
        runCatching { session.socket.close() }
        session.bulkOut?.let { runCatching { it.socket.close() } }
        session.bulkOut = null
        stateMutex.withLock { session.bulkIns.toList() }.forEach { runCatching { it.close() } }
    }

    private suspend fun cleanupPeer(id: String) {
        stateMutex.withLock { peers[id] }?.let { cleanupPeer(it) }
    }

    // ---------------------------------------------------------------------
    // Desvinculación
    // ---------------------------------------------------------------------

    override fun unlink(deviceId: String) {
        scope.launch {
            history.unlink(deviceId)
            refreshPairingCode()
            runCatching { sendControlMessage(deviceId, ControlMessage.LinkStateChanged(LinkState.DESVINCULADO)) }
            cleanupPeer(deviceId)
            refreshDiscoveredTrust(deviceId)
            _linkEvents.emit(LinkEvent.Unlinked(deviceId))
        }
    }

    // ---------------------------------------------------------------------
    // Mensajería
    // ---------------------------------------------------------------------

    override suspend fun send(peerId: String, data: ByteArray, onProgress: ((Float) -> Unit)?, bulk: Boolean): BeamResult<Unit> {
        val session = stateMutex.withLock { peers[peerId] }
            ?: return BeamResult.Failure("No conectado con $peerId")
        if (bulk) {
            val link = bulkLinkFor(session)
            if (link != null) {
                return try {
                    link.writeMutex.withLock {
                        withContext(BeamIO) {
                            BeamProtocol.sendRawWithProgress(link.socket.getOutputStream(), data, link.channel, onProgress = onProgress)
                        }
                    }
                    BeamResult.Success(Unit)
                } catch (e: Exception) {
                    // Sin pasarse al principal: lo que iba por aquí (p. ej. un archivo) se desordenaría.
                    // El siguiente envío pesado abre otro.
                    Log.e("Error enviando por BULK a ${peerId.take(8)}: ${e.message}")
                    runCatching { link.socket.close() }
                    session.bulkMutex.withLock { if (session.bulkOut === link) session.bulkOut = null }
                    BeamResult.Failure(e.message ?: "Error de envío")
                }
            }
        }
        return try {
            session.writeMutex.withLock {
                withContext(BeamIO) {
                    BeamProtocol.sendRawWithProgress(
                        session.socket.getOutputStream(),
                        data,
                        session.channel,
                        onProgress = onProgress
                    )
                }
            }
            BeamResult.Success(Unit)
        } catch (e: Exception) {
            Log.e("Error enviando a $peerId: ${e.message}")
            cleanupPeer(session)
            BeamResult.Failure(e.message ?: "Error de envío")
        }
    }

    /** Para tests: (¿tenemos socket BULK hacia él?, cuántos suyos hacia nosotros). */
    internal suspend fun bulkStatus(peerId: String): Pair<Boolean, Int> {
        val session = stateMutex.withLock { peers[peerId] } ?: return false to 0
        return (session.bulkOut != null) to stateMutex.withLock { session.bulkIns.size }
    }

    override fun disconnect(peerId: String) {
        scope.launch { cleanupPeer(peerId) }
    }
}

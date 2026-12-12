package es.fames.beam.connection

import es.fames.beam.core.BeamCrypto
import es.fames.beam.core.BeamLock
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Implementación de [BeamConnection] para iOS, sobre sockets BSD crudos (`PosixSocket.kt`)
 * en vez de `java.net.*` — misma lógica de protocolo/emparejamiento que
 * `MeshBeamConnection` (jvmCommon), solo cambia la capa de transporte. Ver docs/BEAM.md
 * (cardinalidad §2, estados §3, flujo de emparejamiento §6) para el modelo completo.
 *
 * Lo que aquí es distinto a propósito, por cómo se comporta iOS:
 * - Todo lo bloqueante (accept, recv de cada peer, beacons) va en [Dispatchers.IO]: en
 *   `Dispatchers.Default` (tantos hilos como núcleos) dos o tres peers bastaban para dejar sin
 *   hilos al resto de la app.
 * - Los sockets de escucha (UDP y TCP) se reabren solos si fallan o no se pudieron abrir: iOS los
 *   invalida al suspender la app, y tras un `stop()` el puerto puede tardar un momento en soltarse.
 *   `start()` nunca lanza por eso. Al volver a primer plano se reabren siempre y se manda un beacon
 *   en el acto, sin esperar a que fallen (ver [onForeground]).
 * - iOS no deja mandar broadcast sin el entitlement de multicast, ni conectar a la red local sin
 *   el permiso de "Red local": ver [replyToBeacon] y [pairWithCode].
 * - Puertos (ver [BeamPorts]): el de descubrimiento sale del [appId]; el TCP lo elige el sistema
 *   y se anuncia en el beacon. Al reabrirlo (vuelta a primer plano) se intenta el mismo puerto de
 *   antes, para que los peers no tengan que esperar al siguiente beacon.
 */
internal class IosMeshBeamConnection(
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
        val connection: TcpConnection,
        val channel: SecureChannel,
        /** Donde escucha el peer: para abrirle el socket BULK (0 = no se sabe, no hay BULK). */
        val peerTcpPort: Int,
        val writeMutex: Mutex = Mutex(),
        var readJob: Job? = null
    ) {
        val bulkMutex = Mutex()
        /** Nuestro socket BULK hacia él (solo escribimos). null = aún no abierto. */
        var bulkOut: BulkLink? = null
        /** No se pudo abrir: esta sesión manda lo pesado por el principal, siempre (ver [send]). */
        var bulkUnavailable = false
        /** Sus sockets BULK hacia nosotros (solo leemos). Bajo `lock`. */
        val bulkIns = mutableListOf<TcpConnection>()
    }

    private class BulkLink(val connection: TcpConnection, val channel: SecureChannel, val writeMutex: Mutex = Mutex())


    private sealed class PairingIntent {
        data class Code(val code: String, val result: CompletableDeferred<BeamResult<Unit>>) : PairingIntent()
    }

    private lateinit var identity: DeviceIdentity
    private lateinit var history: DeviceHistoryStore
    private var deviceName: String = "Beam device"
    private var myRole: PeerRole = PeerRole.HUB
    private var myDeviceType: String = "movil"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lock = BeamLock()

    private var loopJobs: List<Job> = emptyList()
    private var foregroundObserver: Any? = null

    /**
     * Pedidos por [onForeground] y atendidos por cada bucle (que es quien usa el socket), para no
     * cerrárselo a mitad de un `sendto`/`accept`.
     */
    private var udpReopenRequested = false
    private var tcpReopenRequested = false
    private var udpSocket: UdpSocket? = null
    private var tcpServer: TcpServer? = null

    /** Último puerto TCP que tuvo el servidor: al reabrirlo se intenta el mismo. */
    private var lastTcpPort: Int = 0

    override val tcpPort: Int? get() = lock.withLock { tcpServer?.port }

    private val peers = mutableMapOf<String, PeerSession>()
    private val connectingIds = mutableSetOf<String>()
    private val pairingResultDeferreds = mutableMapOf<String, CompletableDeferred<BeamResult<Unit>>>()

    /** Desde cuándo se ve el beacon de un peer vinculado sin estar conectados (ver [onBeaconReceived]). */
    private val unconnectedSince = mutableMapOf<String, TimeMark>()

    /** Última vez que se le contestó a cada IP con un beacon unicast (ver [replyToBeacon]). */
    private val lastUnicastReply = mutableMapOf<String, TimeMark>()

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
        if (loopJobs.isNotEmpty()) stop()
        this.identity = identity
        this.history = history
        this.deviceName = deviceName
        this.myRole = myRole
        this.myDeviceType = deviceType

        refreshPairingCode()
        loopJobs = listOf(
            scope.launch { beaconLoop() },
            scope.launch { acceptLoop() },
        )
        foregroundObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = UIApplicationWillEnterForegroundNotification,
            `object` = null,
            queue = null,
        ) { _ -> onForeground() }
        Log.i("Mesh (iOS) iniciado: app=$appId id=${identity.id} role=$myRole beaconPort=$beaconPort")
    }

    override fun stop() {
        foregroundObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        foregroundObserver = null
        loopJobs.forEach { it.cancel() }
        loopJobs = emptyList()
        val (sessions, pending) = lock.withLock {
            val s = peers.values.toList()
            val p = pairingResultDeferreds.values.toList()
            peers.clear()
            pairingResultDeferreds.clear()
            connectingIds.clear()
            unconnectedSince.clear()
            s to p
        }
        sessions.forEach { closeSession(it) }
        pending.forEach { it.complete(BeamResult.Failure("Beam detenido")) }
        lock.withLock {
            tcpServer?.close()
            tcpServer = null
            udpSocket?.close()
            udpSocket = null
        }
        _connectedPeers.value = emptyList()
        _discoveredDevices.value = emptyList()
    }

    /**
     * Tras una suspensión iOS puede haber dejado inservibles los sockets de escucha sin que
     * `recvfrom`/`accept` lo digan enseguida: se tiran y los bucles abren otros, y se anuncia el
     * dispositivo ya para que los peers vinculados reconecten sin esperar al siguiente beacon. Las
     * sesiones TCP no se tocan: si murieron, falla su `recv` (o el keepalive) y se reconecta.
     */
    private fun onForeground() {
        Log.i("App en primer plano: se reabren los sockets de escucha")
        lock.withLock {
            unconnectedSince.clear()
            udpReopenRequested = true
            tcpReopenRequested = true
        }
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

    /** Abre el servidor TCP si hace falta: sin él no hay puerto que anunciar. */
    private fun currentBeacon() = Beacon(appId, identity.id, deviceName, myRole, myDeviceType, currentTcpServer()?.port ?: 0)

    private fun beaconBytes() = IosFraming.json.encodeToString(currentBeacon()).encodeToByteArray()

    /** El socket UDP vigente, abriéndolo si hace falta (null si ahora mismo no se puede). */
    private fun currentUdpSocket(): UdpSocket? = lock.withLock {
        udpSocket ?: runCatching { UdpSocket.open(beaconPort) }
            .onFailure { Log.e("No se pudo abrir el socket de beacons: ${it.message}") }
            .getOrNull()
            ?.also { udpSocket = it }
    }

    private fun discardUdpSocket(socket: UdpSocket) {
        lock.withLock { if (udpSocket === socket) udpSocket = null }
        socket.close()
    }

    /**
     * Envía y escucha beacons en el mismo bucle: el envío toca cada [beaconIntervalMs] y entre
     * medias se escucha (`receive` vuelve como mucho cada segundo). Si el socket deja de servir se
     * tira y se abre otro en la siguiente vuelta.
     */
    private suspend fun beaconLoop() = withContext(Dispatchers.IO) {
        var lastSent: TimeMark? = null
        var lastSendErrors = ""
        while (isActive) {
            val reopen = lock.withLock { udpReopenRequested.also { udpReopenRequested = false } }
            if (reopen) lock.withLock { udpSocket }?.let { discardUdpSocket(it) }
            val socket = currentUdpSocket()
            if (socket == null) {
                delay(1000)
                continue
            }
            // Tras reabrir, beacon en el acto para que los peers vinculados reconecten ya.
            if (reopen || lastSent == null || lastSent.elapsedNow() >= beaconIntervalMs.milliseconds) {
                lastSent = TimeSource.Monotonic.markNow()
                val errors = sendBeacons(socket)
                // Solo cuando cambian, para no llenar el log cada 3 s con lo mismo.
                if (errors != lastSendErrors) {
                    if (errors.isNotEmpty()) Log.e("Error enviando beacon: $errors")
                    lastSendErrors = errors
                }
            }
            try {
                val (bytes, address) = socket.receive() ?: continue
                val beacon = runCatching { IosFraming.json.decodeFromString<Beacon>(bytes.decodeToString()) }.getOrNull() ?: continue
                if (beacon.id == identity.id || beacon.appId != appId) continue
                onBeaconReceived(beacon, address)
            } catch (e: Exception) {
                if (!isActive) break
                Log.e("Socket de beacons inválido (${e.message}), se reabre")
                discardUdpSocket(socket)
                delay(500)
            }
        }
    }

    /**
     * Al broadcast global y al dirigido de cada subred: según la red (y en iOS, según los
     * permisos) pasa uno u otro. Devuelve los errores si no salió ninguno; vacío si alguno salió.
     */
    private fun sendBeacons(socket: UdpSocket): String {
        val bytes = beaconBytes()
        val targets = (listOf(0xFFFFFFFFu) + localIPv4Interfaces().map { it.broadcast }).distinct()
        val errors = targets.mapNotNull { target ->
            runCatching { socket.sendTo(target, beaconPort, bytes) }.exceptionOrNull()?.message
        }
        return if (errors.size == targets.size) errors.joinToString("; ") else ""
    }

    /**
     * Contesta con un beacon unicast a quien nos manda el suyo. iOS no deja mandar broadcast sin
     * el entitlement de multicast de Apple, pero sí recibirlo y mandar unicast: así el otro lado nos
     * descubre en cuanto nosotros le oímos a él. Como mucho uno por intervalo de beacon y por IP.
     */
    private fun replyToBeacon(address: String) {
        val due = lock.withLock {
            val last = lastUnicastReply[address]
            (last == null || last.elapsedNow() >= beaconIntervalMs.milliseconds).also {
                if (it) lastUnicastReply[address] = TimeSource.Monotonic.markNow()
            }
        }
        if (!due) return
        val socket = currentUdpSocket() ?: return
        runCatching { socket.sendTo(address, beaconPort, beaconBytes()) }
            .onFailure { Log.e("No se pudo contestar el beacon de $address: ${it.message}") }
    }

    private fun onBeaconReceived(beacon: Beacon, address: String) {
        replyToBeacon(address)
        val trusted = history.isActive(beacon.id)
        val isNewSighting = lock.withLock {
            val current = _discoveredDevices.value
            val previous = current.firstOrNull { it.id == beacon.id }
            val updated = DiscoveredDevice(beacon.id, beacon.name, beacon.role, beacon.deviceType, address, beacon.tcpPort, trusted)
            if (previous != updated) _discoveredDevices.value = current.filterNot { it.id == beacon.id } + updated
            previous == null
        }
        if (isNewSighting) Log.i("Descubierto: ${beacon.name} (${beacon.id.take(8)}) en $address")

        // La reconexión automática SOLO aplica a un peer ya vinculado y activo; un emparejamiento
        // nuevo es siempre una acción explícita (pairWithCode).
        if (!trusted) return

        val shouldConnect = lock.withLock {
            if (peers.containsKey(beacon.id) || beacon.id in connectingIds) {
                unconnectedSince.remove(beacon.id)
                return@withLock false
            }
            // Se desempata por id para que no conecten los dos a la vez. Pero si al que le toca no
            // nos oye (p. ej. iOS sin broadcast), tras un par de beacons sin conexión conectamos
            // nosotros: si al final llegan las dos, la más nueva sustituye a la otra (registerPeer).
            val since = unconnectedSince.getOrPut(beacon.id) { TimeSource.Monotonic.markNow() }
            val myTurn = identity.id < beacon.id
            val waitedEnough = since.elapsedNow() >= (beaconIntervalMs * 2 + 500).milliseconds
            (myTurn || waitedEnough).also { if (it) connectingIds.add(beacon.id) }
        }
        if (shouldConnect) scope.launch { attemptConnect(address, beacon.tcpPort, beacon.id) }
    }

    private suspend fun attemptConnect(host: String, port: Int, expectedId: String) {
        try {
            val result = connectDirect(host, port)
            if (result is BeamResult.Failure) Log.e("Reconexión a $host:$port falló: ${result.message}")
        } finally {
            lock.withLock { connectingIds.remove(expectedId) }
        }
    }

    // ---------------------------------------------------------------------
    // Conexión saliente / entrante
    // ---------------------------------------------------------------------

    override suspend fun connectDirect(host: String, port: Int): BeamResult<Unit> = withContext(Dispatchers.IO) {
        try {
            performHandshake(connectTcp(host, port), isInitiator = true, intent = null)
            BeamResult.Success(Unit)
        } catch (e: Exception) {
            Log.e("Error conectando a $host:$port -> ${e.message}")
            BeamResult.Failure(e.message ?: "Error de conexión")
        }
    }

    /**
     * Los fallos de conexión se reintentan hasta [codePairingTimeoutMs]: la primera vez que la
     * app toca la red local, iOS enseña el permiso de "Red local" y mientras tanto el `connect`
     * falla al instante. Un código incorrecto no se reintenta.
     */
    override suspend fun pairWithCode(host: String, port: Int, code: String): BeamResult<Unit> = withContext(Dispatchers.IO) {
        var lastError = "sin respuesta"
        try {
            withTimeout(codePairingTimeoutMs) {
                var connection: TcpConnection? = null
                while (connection == null) {
                    connection = try {
                        connectTcp(host, port)
                    } catch (e: PosixSocketException) {
                        lastError = e.message ?: "Error de conexión"
                        Log.e("Emparejando con $host:$port: $lastError, se reintenta")
                        delay(1000)
                        null
                    }
                }
                val result = CompletableDeferred<BeamResult<Unit>>()
                performHandshake(connection, isInitiator = true, intent = PairingIntent.Code(code, result))
                result.await()
            }
        } catch (e: TimeoutCancellationException) {
            BeamResult.Failure("El dispositivo no respondió a tiempo ($lastError). ¿Tiene la app permiso de Red local?")
        } catch (e: Exception) {
            Log.e("Error emparejando con $host:$port -> ${e.message}")
            BeamResult.Failure(e.message ?: "Error de emparejamiento")
        }
    }

    private fun currentTcpServer(): TcpServer? = lock.withLock {
        tcpServer ?: runCatching {
            // El mismo puerto que antes si sigue libre (los peers ya lo conocen); si no, otro.
            if (lastTcpPort != 0) runCatching { TcpServer.open(lastTcpPort) }.getOrNull() ?: TcpServer.open(requestedTcpPort)
            else TcpServer.open(requestedTcpPort)
        }
            .onFailure { Log.e("No se pudo abrir el servidor TCP: ${it.message}") }
            .getOrNull()
            ?.also { tcpServer = it; lastTcpPort = it.port }
    }

    private suspend fun acceptLoop() = withContext(Dispatchers.IO) {
        while (isActive) {
            if (lock.withLock { tcpReopenRequested.also { tcpReopenRequested = false } }) {
                lock.withLock { tcpServer.also { tcpServer = null } }?.close()
            }
            val server = currentTcpServer()
            if (server == null) {
                delay(1000)
                continue
            }
            try {
                val client = server.accept(timeoutMs = 1000) ?: continue
                scope.launch {
                    runCatching { performHandshake(client, isInitiator = false, intent = null) }
                        .onFailure { Log.e("Handshake entrante de ${client.remoteAddress} fallido: ${it.message}") }
                }
            } catch (e: Exception) {
                if (!isActive) break
                Log.e("Servidor TCP inválido (${e.message}), se reabre")
                lock.withLock { if (tcpServer === server) tcpServer = null }
                server.close()
                delay(500)
            }
        }
    }

    /**
     * Protocolo ping-pong: quien inicia manda primero cada mensaje, el otro responde.
     * Misma lógica de vinculación que `MeshBeamConnection.performHandshake` (jvmCommon) —
     * ver docs/BEAM.md §6 para el detalle de cada rama. Si falla, cierra la conexión y resuelve
     * el emparejamiento en curso (si lo hay) con el error, además de relanzarlo.
     */
    private suspend fun performHandshake(connection: TcpConnection, isInitiator: Boolean, intent: PairingIntent?) = withContext(Dispatchers.IO) {
        try {
            connection.setReadTimeout(handshakeTimeoutMs)
            handshake(connection, isInitiator, intent)
        } catch (e: Exception) {
            connection.close()
            (intent as? PairingIntent.Code)?.result?.complete(BeamResult.Failure(e.message ?: "Error en el handshake"))
            throw e
        }
    }

    private suspend fun handshake(connection: TcpConnection, isInitiator: Boolean, intent: PairingIntent?) {
        val negotiation = negotiate(connection, isInitiator, PURPOSE_MAIN)
        if (negotiation is Negotiation.Rejected) {
            connection.close()
            (intent as? PairingIntent.Code)?.result?.complete(BeamResult.Failure(negotiation.reason))
            return
        }
        negotiation as Negotiation.Ok
        val theirHello = negotiation.hello
        val channel = negotiation.channel

        if (!isInitiator && theirHello.purpose == PURPOSE_BULK) {
            attachBulkIn(theirHello, connection, channel)
            return
        }

        val existing = history.get(theirHello.id)
        // Desde aquí la conexión es de larga duración: sin timeout de lectura (el keepalive TCP
        // detecta si el otro lado desaparece).
        connection.setReadTimeout(0)

        when {
            existing?.active == true && intent == null -> registerPeer(theirHello, connection, channel)

            intent is PairingIntent.Code -> {
                // También si ya lo teníamos como activo: el nodo puede habernos olvidado
                // (reinstalado, desvinculado sin enterarnos), así que el código se manda siempre.
                val session = registerPeer(theirHello, connection, channel)
                lock.withLock { pairingResultDeferreds[theirHello.id] = intent.result }
                sendTo(session, encodeControl(ControlMessage.PairCodeSubmit(intent.code)))
            }

            !isInitiator -> {
                // Un desconocido que nos conecta: registro temporal hasta su PairCodeSubmit (sin él no
                // se le entregan mensajes de aplicación y el código erróneo lo echa).
                registerPeer(theirHello, connection, channel)
            }

            else -> {
                Log.i("Rechazando a ${theirHello.id.take(8)}: no vinculado y sin intención de emparejar")
                runCatching { IosFraming.sendRaw(connection, encodeControl(ControlMessage.LinkStateChanged(LinkState.DESVINCULADO)), channel) }
                (intent as? PairingIntent.Code)?.result?.complete(BeamResult.Failure("Rechazado"))
                connection.close()
            }
        }
    }

    /** Hola + clave efímera firmada + ECDH, igual para la sesión principal y para un socket BULK. */
    private fun negotiate(connection: TcpConnection, isInitiator: Boolean, purpose: String): Negotiation {
        val myHello = HandshakeHello(
            appId, identity.id, deviceName, myRole, myDeviceType, Base64.encode(identity.publicKeyEncoded),
            purpose = purpose, tcpPort = tcpPort ?: 0,
        )
        return negotiateIos(connection, identity, myHello, isInitiator)
    }

    // ---------------------------------------------------------------------
    // Socket BULK (docs/BEAM.md §2.1)
    // ---------------------------------------------------------------------

    /** Un peer nos abre su socket BULK: solo si es de confianza y ya tiene sesión principal. */
    private fun attachBulkIn(hello: HandshakeHello, connection: TcpConnection, channel: SecureChannel) {
        val session = lock.withLock { peers[hello.id] }
        if (session == null || !history.isActive(hello.id)) {
            Log.i("Rechazando socket BULK de ${hello.id.take(8)}: sin sesión principal")
            connection.close()
            return
        }
        connection.setReadTimeout(0)
        lock.withLock { session.bulkIns += connection }
        scope.launch { bulkReadLoop(session, connection, channel) }
    }

    /** Solo mensajes de aplicación: el control va siempre por el principal. */
    private suspend fun bulkReadLoop(session: PeerSession, connection: TcpConnection, channel: SecureChannel) = withContext(Dispatchers.IO) {
        try {
            while (isActive) {
                val frame = IosFraming.receiveRaw(connection, channel)
                val parsed = BeamFrame.parse(frame) as? BeamFrame.Parsed.App ?: continue
                _incomingMessages.emit(IncomingMessage(session.id, parsed.type, frame, parsed.payloadOffset))
            }
        } catch (_: Exception) {
            // Se cerró (lo cierra quien lo abrió, o se cae la sesión): nada que hacer.
        } finally {
            connection.close()
            lock.withLock { session.bulkIns.remove(connection) }
        }
    }

    /** Nuestro socket BULK hacia [session], abriéndolo la primera vez. null = no hay (va por el principal). */
    private suspend fun bulkLinkFor(session: PeerSession): BulkLink? = session.bulkMutex.withLock {
        session.bulkOut?.let { return@withLock it }
        if (session.bulkUnavailable) return@withLock null
        val link = if (session.peerTcpPort == 0) null else withContext(Dispatchers.IO) {
            runCatching {
                val connection = connectTcp(session.connection.remoteAddress, session.peerTcpPort)
                connection.setReadTimeout(handshakeTimeoutMs)
                when (val n = negotiate(connection, isInitiator = true, purpose = PURPOSE_BULK)) {
                    is Negotiation.Ok -> if (n.hello.id == session.id) BulkLink(connection, n.channel) else null.also { connection.close() }
                    is Negotiation.Rejected -> null.also { connection.close() }
                }
            }.onFailure { Log.e("No se pudo abrir el socket BULK con ${session.id.take(8)}: ${it.message}") }.getOrNull()
        }
        // Si no se pudo, esta sesión ya no lo intenta más: cambiar de socket a mitad de una
        // secuencia (los trozos de un archivo) la desordenaría.
        if (link == null) session.bulkUnavailable = true
        if (link != null && lock.withLock { peers[session.id] !== session }) {
            link.connection.close()
            return@withLock null
        }
        session.bulkOut = link
        link
    }

    override fun peerEndpoint(peerId: String): Pair<String, Int>? =
        lock.withLock { peers[peerId] }?.let { s -> s.peerTcpPort.takeIf { it != 0 }?.let { s.connection.remoteAddress to it } }

    override fun closeIncomingBulk(peerId: String) {
        lock.withLock { peers[peerId]?.bulkIns?.toList().orEmpty() }.forEach { it.close() }
    }

    /** La sesión y sus sockets BULK, en los dos sentidos. */
    private fun closeSession(session: PeerSession) {
        session.connection.close()
        session.bulkOut?.connection?.close()
        session.bulkOut = null
        lock.withLock { session.bulkIns.toList() }.forEach { it.close() }
    }

    /**
     * Si ya había una sesión con ese peer, la nueva la sustituye: que el otro lado haya vuelto a
     * conectar significa que la suya murió (se suspendió la app, cambió de red...), aunque aquí el
     * socket viejo aún no haya dado error.
     */
    private fun registerPeer(hello: HandshakeHello, connection: TcpConnection, channel: SecureChannel): PeerSession {
        val session = PeerSession(hello.id, hello.role, hello.deviceType, hello.name, hello.publicKeyBase64, connection, channel, hello.tcpPort)
        val replaced = lock.withLock {
            unconnectedSince.remove(hello.id)
            peers.put(hello.id, session)
        }
        replaced?.let { closeSession(it) }
        session.readJob = scope.launch { readLoop(session) }
        publishConnectedPeers()
        _sessionOpened.tryEmit(hello.id)
        Log.i(
            "Peer conectado: ${hello.id} (${hello.role}, ${hello.deviceType}) desde ${connection.remoteAddress}" +
                if (replaced != null) ", sustituye a la sesión anterior" else ""
        )
        return session
    }

    private fun publishConnectedPeers() {
        _connectedPeers.value = lock.withLock { peers.keys.toList() }
    }

    private fun encodeControl(message: ControlMessage): ByteArray =
        BeamFrame.control(Json.encodeToString(ControlMessage.serializer(), message))

    private suspend fun sendControlMessage(peerId: String, message: ControlMessage) {
        send(peerId, encodeControl(message), null, bulk = false)
    }

    private suspend fun readLoop(session: PeerSession) = withContext(Dispatchers.IO) {
        while (isActive) {
            try {
                val frame = IosFraming.receiveRaw(session.connection, session.channel)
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

    private fun failPendingPairing(peerId: String, message: String) {
        lock.withLock { pairingResultDeferreds.remove(peerId) }?.complete(BeamResult.Failure(message))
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
                    sendTo(session, encodeControl(ControlMessage.PairCodeResult(true)))
                    refreshDiscoveredTrust(session.id)
                    _linkEvents.emit(LinkEvent.Linked(session.id, session.role, session.name))
                } else {
                    sendTo(session, encodeControl(ControlMessage.PairCodeResult(false)))
                    if (!history.isActive(session.id)) refreshPairingCode()
                    cleanupPeer(session)
                }
            }

            is ControlMessage.PairCodeResult -> {
                val deferred = lock.withLock { pairingResultDeferreds.remove(session.id) }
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

    /** `trusted` de la lista de descubiertos se calcula al llegar el beacon: se actualiza ya, sin esperar al siguiente. */
    private fun refreshDiscoveredTrust(deviceId: String) {
        val trusted = history.isActive(deviceId)
        lock.withLock {
            _discoveredDevices.value = _discoveredDevices.value.map { if (it.id == deviceId) it.copy(trusted = trusted) else it }
        }
    }

    /** Cierra [session] y la quita solo si sigue siendo la vigente de ese peer. True si lo era. */
    private fun cleanupPeer(session: PeerSession): Boolean {
        val removed = lock.withLock {
            if (peers[session.id] === session) {
                peers.remove(session.id)
                true
            } else false
        }
        closeSession(session)
        if (removed) publishConnectedPeers()
        return removed
    }

    override fun unlink(deviceId: String) {
        scope.launch {
            history.unlink(deviceId)
            refreshPairingCode()
            runCatching { sendControlMessage(deviceId, ControlMessage.LinkStateChanged(LinkState.DESVINCULADO)) }
            lock.withLock { peers[deviceId] }?.let { cleanupPeer(it) }
            refreshDiscoveredTrust(deviceId)
            _linkEvents.emit(LinkEvent.Unlinked(deviceId))
        }
    }

    override suspend fun send(peerId: String, data: ByteArray, onProgress: ((Float) -> Unit)?, bulk: Boolean): BeamResult<Unit> {
        val session = lock.withLock { peers[peerId] }
            ?: return BeamResult.Failure("No conectado con $peerId")
        if (bulk) {
            val link = bulkLinkFor(session)
            if (link != null) {
                return try {
                    link.writeMutex.withLock {
                        withContext(Dispatchers.IO) { IosFraming.sendRaw(link.connection, data, link.channel, onProgress) }
                    }
                    BeamResult.Success(Unit)
                } catch (e: Exception) {
                    // Sin pasarse al principal: lo que iba por aquí (p. ej. un archivo) se desordenaría.
                    Log.e("Error enviando por BULK a ${peerId.take(8)}: ${e.message}")
                    link.connection.close()
                    session.bulkMutex.withLock { if (session.bulkOut === link) session.bulkOut = null }
                    BeamResult.Failure(e.message ?: "Error de envío")
                }
            }
        }
        return sendTo(session, data, onProgress)
    }

    private suspend fun sendTo(session: PeerSession, data: ByteArray, onProgress: ((Float) -> Unit)? = null): BeamResult<Unit> {
        return try {
            session.writeMutex.withLock {
                withContext(Dispatchers.IO) {
                    IosFraming.sendRaw(session.connection, data, session.channel, onProgress)
                }
            }
            BeamResult.Success(Unit)
        } catch (e: Exception) {
            Log.e("Error enviando a ${session.id.take(8)}: ${e.message}")
            cleanupPeer(session)
            BeamResult.Failure(e.message ?: "Error de envío")
        }
    }

    override fun disconnect(peerId: String) {
        lock.withLock { peers[peerId] }?.let { cleanupPeer(it) }
    }
}

/** Resultado de la negociación (hola + clave efímera firmada + ECDH) de una conexión nueva. */
internal sealed class Negotiation {
    class Ok(val hello: HandshakeHello, val channel: SecureChannel) : Negotiation()
    class Rejected(val reason: String) : Negotiation()
}

/**
 * La negociación de iOS, fuera de la clase para poder usarla también desde la extensión de
 * emisión de pantalla (`IosBroadcastSender`), que abre su socket BULK sin una conexión entera.
 * Ping-pong: quien inicia manda primero cada mensaje, el otro responde.
 */
internal fun negotiateIos(connection: TcpConnection, identity: DeviceIdentity, myHello: HandshakeHello, isInitiator: Boolean): Negotiation {
    val theirHello: HandshakeHello
    if (isInitiator) {
        IosFraming.sendPlainObject(connection, myHello)
        theirHello = IosFraming.receivePlainObject(connection)
    } else {
        theirHello = IosFraming.receivePlainObject(connection)
        IosFraming.sendPlainObject(connection, myHello)
    }

    if (theirHello.id == identity.id) return Negotiation.Rejected("Conexión consigo mismo")
    if (theirHello.appId != myHello.appId) {
        Log.i("Rechazando a ${theirHello.id.take(8)}: es de otra app (${theirHello.appId})")
        return Negotiation.Rejected("Ese dispositivo es de otra app")
    }

    val ephemeral = BeamCrypto.generateKeyPair()
    val mySignature = BeamCrypto.sign(identity.privateKey, ephemeral.publicKeyEncoded)
    val myOffer = EphemeralOffer(Base64.encode(ephemeral.publicKeyEncoded), Base64.encode(mySignature))

    val theirOffer: EphemeralOffer
    if (isInitiator) {
        IosFraming.sendPlainObject(connection, myOffer)
        theirOffer = IosFraming.receivePlainObject(connection)
    } else {
        theirOffer = IosFraming.receivePlainObject(connection)
        IosFraming.sendPlainObject(connection, myOffer)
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
    return Negotiation.Ok(theirHello, SecureChannel(BeamCrypto.ecdh(ephemeral.privateKey, theirEphemeralBytes)))
}

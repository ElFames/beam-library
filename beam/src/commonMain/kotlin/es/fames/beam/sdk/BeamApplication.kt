package es.fames.beam.sdk

import es.fames.beam.connection.BeamConnection
import es.fames.beam.connection.BeamFrame
import es.fames.beam.connection.DiscoveredDevice
import es.fames.beam.connection.LinkEvent
import es.fames.beam.core.BeamStorage
import es.fames.beam.core.DeviceHistoryStore
import es.fames.beam.core.DeviceIdentity
import es.fames.beam.core.LinkedDevice
import es.fames.beam.core.Log
import es.fames.beam.files.BeamFileSource
import es.fames.beam.files.BeamFileTransfers
import es.fames.beam.files.ReceivedBeamFile
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.models.BeamResult
import es.fames.beam.sdk.models.BeamState
import es.fames.beam.sdk.models.onFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

class BeamApplication internal constructor(
    private val storage: BeamStorage,
    private val beamConnection: BeamConnection,
) {
    /** La red de esta app (ver [BeamSdk.init]). */
    val appId: String get() = beamConnection.appId

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val rpc = BeamRpc(scope, beamConnection::send, beamConnection.connectedPeers)
    // Todo lo de un archivo (principio, trozos y final) por el socket BULK: en orden y sin
    // bloquear el principal.
    private val files = BeamFileTransfers({ storage.filesDirectory }, { peer, frame -> beamConnection.send(peer, frame, null, bulk = true) })
    private lateinit var identity: DeviceIdentity
    private lateinit var history: DeviceHistoryStore

    private val _state = MutableStateFlow<BeamState>(BeamState.Disabled)
    val state: StateFlow<BeamState> = _state.asStateFlow()

    val deviceId: String get() = identity.id

    /** Nombre, papel y tipo con los que se llamó a [start] por última vez (null antes de arrancar). */
    var deviceName: String? = null
        private set
    var deviceRole: PeerRole? = null
        private set
    var deviceType: String? = null
        private set
    val discoveredDevices: StateFlow<List<DiscoveredDevice>> get() = beamConnection.discoveredDevices
    val connectedPeers: StateFlow<List<String>> get() = beamConnection.connectedPeers
    val linkEvents: Flow<LinkEvent> get() = beamConnection.linkEvents

    /**
     * Id del peer cada vez que se abre una sesión con él, también cuando sustituye a una anterior
     * (en ese caso [connectedPeers] no cambia). Para rehacer lo que dependa de la sesión, como
     * volver a suscribirse a algo.
     */
    val peerSessions: Flow<String> get() = beamConnection.sessionOpened

    /** Código que este Desktop está mostrando ahora mismo para que un Android se empareje (null si no aplica). */
    val pairingCode: StateFlow<String?> get() = beamConnection.pairingCode

    private var peersJob: Job? = null

    init {
        // Un único colector, vivo lo mismo que esta instancia, para las peticiones/respuestas
        // (ver BeamRpc): no depende de que la app esté escuchando cuando llegan.
        beamConnection.incomingMessages.onEach { rpc.dispatch(it) }.launchIn(scope)
        // Aparte del de RPC: escribir un trozo en disco no debe retrasar una respuesta.
        beamConnection.incomingMessages.onEach { files.dispatch(it) }.launchIn(scope)
        var previousPeers = emptySet<String>()
        beamConnection.connectedPeers.onEach { peers ->
            (previousPeers - peers.toSet()).forEach(files::peerGone)
            previousPeers = peers.toSet()
        }.launchIn(scope)
    }

    /**
     * Archivos que han llegado enteros, ya en disco (`BeamStorage.filesDirectory/received`). Como
     * [observeIncoming], no guarda nada para quien se suscriba tarde: hay que escuchar desde algo
     * que viva lo mismo que la app (o usar [awaitIncomingFile] si se conoce el id).
     */
    val incomingFiles: SharedFlow<ReceivedBeamFile> get() = files.received

    /**
     * Envía un archivo por trozos, de disco a disco (ver docs/BEAM.md §10.2): memoria constante
     * sea cual sea su tamaño, y entre trozo y trozo pueden pasar otros mensajes. Devuelve el id de
     * la transferencia, el mismo que le llega a quien recibe en [ReceivedBeamFile.transferId].
     */
    suspend fun sendFile(
        peerId: String,
        source: BeamFileSource,
        description: String = "",
        onProgress: ((Float) -> Unit)? = null,
    ): BeamResult<String> = try {
        files.send(peerId, source, description, onProgress)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        BeamResult.Failure(e.message ?: "Error enviando el archivo")
    }

    /** El archivo [transferId] cuando termine de llegar (o ya llegado); null si no llega en [timeoutMs]. */
    suspend fun awaitIncomingFile(transferId: String, timeoutMs: Long = 60_000): ReceivedBeamFile? =
        files.await(transferId, timeoutMs)

    /**
     * Genera (o recupera) la identidad de este dispositivo y empieza a anunciarse/descubrir. Se
     * puede volver a llamar tras [shutdown]. Si la red no se puede abrir (p. ej. el puerto sigue
     * ocupado), el estado pasa a [BeamState.Error] en vez de lanzar.
     */
    /**
     * [role]: [PeerRole.HUB] para el centro de la red (el móvil), [PeerRole.NODE] para el resto.
     * [deviceType]: qué es este dispositivo, en texto libre ("movil", "pc", "lavadora"...).
     */
    fun start(deviceName: String, role: PeerRole, deviceType: String) {
        if (!::identity.isInitialized) {
            identity = DeviceIdentity.loadOrCreate(storage)
            history = DeviceHistoryStore(storage)
        }
        this.deviceName = deviceName
        this.deviceRole = role
        this.deviceType = deviceType
        try {
            beamConnection.start(identity, history, deviceName, role, deviceType)
        } catch (e: Exception) {
            Log.e("No se pudo iniciar Beam: ${e.message}")
            _state.value = BeamState.Error(e.message ?: "No se pudo iniciar Beam")
            return
        }
        _state.value = BeamState.Activated

        peersJob?.cancel()
        peersJob = beamConnection.connectedPeers.onEach { peers ->
            _state.value = when {
                peers.isNotEmpty() -> BeamState.Connected(peers.first())
                _state.value is BeamState.Connected -> BeamState.Activated
                else -> _state.value
            }
        }.launchIn(scope)
    }

    /**
     * Conexión manual a una IP y puerto TCP conocidos; para cuando el discovery automático no
     * basta (o para pruebas). El puerto TCP lo elige cada dispositivo al arrancar: ver
     * [tcpPort] en el otro lado.
     */
    suspend fun connectTo(host: String, port: Int): BeamResult<Unit> {
        _state.value = BeamState.Connecting
        return beamConnection.connectDirect(host, port)
            .onFailure { _state.value = BeamState.Error(it) }
    }

    /** Empareja (siendo hub) con un nodo mandando el [code] que se lee en su pantalla o etiqueta. */
    suspend fun pairWithCode(host: String, port: Int, code: String): BeamResult<Unit> =
        beamConnection.pairWithCode(host, port, code)

    /** Puerto TCP en el que escucha este dispositivo (lo elige el sistema al arrancar; null si no ha arrancado). */
    val tcpPort: Int? get() = beamConnection.tcpPort

    /** Desvincula localmente; si el otro lado está conectado ahora mismo, se le avisa. */
    fun unlink(deviceId: String) = beamConnection.unlink(deviceId)

    fun disconnect(peerId: String) = beamConnection.disconnect(peerId)

    /** Historial completo de dispositivos (vinculados o no) con los que se ha interactuado. */
    fun linkedDevices(): List<LinkedDevice> = history.all()

    /** El primer activo con un papel dado: en el móvil, su PC ([PeerRole.NODE]). En el PC, ver [activeDevices]. */
    fun activeDevice(role: PeerRole): LinkedDevice? = history.activeDevice(role)

    /** Todos los dispositivos activos con un papel dado — para [PeerRole.NODE] puede haber más de uno (ver docs/BEAM.md §2). */
    fun activeDevices(role: PeerRole): List<LinkedDevice> = history.activeDevices(role)

    fun shutdown() {
        peersJob?.cancel()
        peersJob = null
        beamConnection.stop()
        _state.value = BeamState.Disabled
    }

    suspend fun <T> send(
        peerId: String,
        data: T,
        serializer: KSerializer<T>,
        onProgress: ((Float) -> Unit)? = null
    ): BeamResult<Unit> {
        return try {
            val frame = BeamFrame.app(serializer.descriptor.serialName, Json.encodeToString(serializer, data))
            beamConnection.send(peerId, frame, onProgress)
        } catch (e: Exception) {
            BeamResult.Failure(e.message ?: "Error de envío")
        }
    }

    /**
     * Emite (idPeerEmisor, mensaje) para cada mensaje entrante cuyo frame declare el
     * mismo tipo que [serializer] (ver docs/BEAM.md §10) — un mensaje de otro tipo se
     * descarta por su `type` (ya extraído de la cabecera) sin tocar el payload.
     */
    fun <T> observeIncoming(serializer: KSerializer<T>): Flow<Pair<String, T>> {
        val wantedType = serializer.descriptor.serialName
        return beamConnection.incomingMessages
            .filter { it.type == wantedType }
            .mapNotNull { msg ->
                runCatching { msg.peerId to Json.decodeFromString(serializer, msg.payloadAsString()) }.getOrNull()
            }
    }

    /**
     * Le manda [request] a [peerId] y espera su respuesta (ver [serve] en el otro lado). Falla
     * si no se puede enviar, si el otro lado no atiende ese tipo de petición o su manejador
     * lanza, si se pierde la conexión mientras se espera, o al pasar [timeoutMs].
     */
    suspend fun <Req, Res> request(
        peerId: String,
        request: Req,
        requestSerializer: KSerializer<Req>,
        responseSerializer: KSerializer<Res>,
        timeoutMs: Long = 30_000,
    ): BeamResult<Res> = try {
        rpc.request(peerId, request, requestSerializer, responseSerializer, timeoutMs)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        BeamResult.Failure(e.message ?: "Error en la petición")
    }

    /**
     * Atiende las peticiones de tipo [requestSerializer] que lleguen de cualquier peer: cada una
     * en su propia corrutina, así una lenta no bloquea a las demás. Un segundo registro para el
     * mismo tipo sustituye al primero. Lo que lance [handler] le llega al que pregunta como
     * [BeamResult.Failure].
     */
    fun <Req, Res> serve(
        requestSerializer: KSerializer<Req>,
        responseSerializer: KSerializer<Res>,
        handler: suspend (peerId: String, request: Req) -> Res,
    ): BeamRegistration = rpc.serve(requestSerializer, responseSerializer, handler)

    /** Para capas del mismo módulo (pantallas): una trama ya hecha por el socket BULK. */
    internal suspend fun sendBulkFrame(peerId: String, frame: ByteArray): BeamResult<Unit> =
        beamConnection.send(peerId, frame, null, bulk = true)

    /** Para capas del mismo módulo: todos los mensajes de aplicación que llegan, sin filtrar. */
    internal val incomingRaw get() = beamConnection.incomingMessages

    /** Para capas del mismo módulo: dónde escucha [peerId] (IP, puerto TCP). */
    internal fun peerEndpoint(peerId: String): Pair<String, Int>? = beamConnection.peerEndpoint(peerId)

    /** Para capas del mismo módulo: corta lo pesado que [peerId] nos esté mandando. */
    internal fun closeIncomingBulk(peerId: String) = beamConnection.closeIncomingBulk(peerId)
}

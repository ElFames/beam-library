package es.fames.beam.screen

import es.fames.beam.connection.BeamFrame
import es.fames.beam.core.BeamLock
import es.fames.beam.core.Log
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.BeamRegistration
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Captura de la pantalla de ESTE dispositivo (una por plataforma: `DesktopScreenCapturer`,
 * `AndroidScreenCapturer`...). [start] puede pedir permiso al usuario y tardar; [capture] da la
 * pantalla tal como está ahora, en JPEG.
 */
interface ScreenCapturer {
    /** Prepara la captura (permisos, consentimiento del sistema...). false si no se puede. */
    suspend fun start(): Boolean

    /** Si [start] ha dado false, por qué, en palabras para el usuario (se le enseña a quien mira). */
    val unavailableReason: String? get() = null

    /** La pantalla ahora, en JPEG de como mucho [maxWidth] px de ancho. null si aún no hay imagen. */
    suspend fun capture(maxWidth: Int, jpegQuality: Int): ByteArray?

    fun stop()
}

/**
 * Para plataformas donde los fotogramas no los puede mandar la app, sino otro proceso (iOS: una
 * Broadcast Upload Extension, que es lo único que puede capturar la pantalla entera, mientras la
 * app queda suspendida). [begin] prepara la emisión y espera a que arranque (en iOS el usuario
 * pulsa "Iniciar emisión"); ese proceso abre su propio socket BULK hacia [ExternalShareRequest.host]
 * y manda `screen.frame|<streamId>` igual que lo haría [BeamScreens].
 */
interface ExternalScreenShare {
    suspend fun begin(request: ExternalShareRequest): Boolean
    fun end(streamId: String)
}

@Serializable
data class ExternalShareRequest(
    val appId: String,
    val streamId: String,
    val peerId: String,
    val host: String,
    val port: Int,
    val quality: ScreenQuality,
)

/** Cuánto pesa lo que se pide: [THUMBNAIL] para la cuadrícula, [FULL] para verla en grande. */
@Serializable
data class ScreenQuality(val maxWidth: Int, val maxFps: Int, val jpegQuality: Int) {
    companion object {
        val THUMBNAIL = ScreenQuality(maxWidth = 480, maxFps = 2, jpegQuality = 45)
        val FULL = ScreenQuality(maxWidth = 1600, maxFps = 12, jpegQuality = 70)
    }
}

/** Un fotograma recibido: JPEG listo para decodificar. [seq] crece con cada uno. */
class ScreenFrame(val jpeg: ByteArray, val seq: Long, internal val receivedAt: kotlin.time.TimeMark)

sealed interface WatchState {
    data object Starting : WatchState
    data object Live : WatchState
    data class Ended(val reason: String) : WatchState
}

/** Una pantalla ajena que se está mirando. Solo guarda el último fotograma: nunca hay cola. */
class ScreenWatch internal constructor(
    val peerId: String,
    internal val streamId: String,
    private val owner: BeamScreens,
) {
    internal val _frame = MutableStateFlow<ScreenFrame?>(null)
    val frame: StateFlow<ScreenFrame?> = _frame.asStateFlow()

    internal val _state = MutableStateFlow<WatchState>(WatchState.Starting)
    val state: StateFlow<WatchState> = _state.asStateFlow()

    /** P. ej. pasar de miniatura a grande al tocarla. */
    suspend fun setQuality(quality: ScreenQuality) = owner.update(this, quality)

    suspend fun stop() = owner.stopWatching(this)
}

/*
 * Protocolo (docs/SCREEN.md). Control por RPC en el socket principal; fotogramas en binario
 * (`A screen.frame|<streamId>\n<jpeg>`) por el socket BULK.
 */

@Serializable
@SerialName("screen.start")
internal data class ScreenStart(val streamId: String, val quality: ScreenQuality)

@Serializable
@SerialName("screen.start_result")
internal data class ScreenStartResult(val ok: Boolean, val reason: String = "")

@Serializable
@SerialName("screen.update")
internal data class ScreenUpdate(val streamId: String, val quality: ScreenQuality)

@Serializable
@SerialName("screen.update_result")
internal data class ScreenUpdateResult(val ok: Boolean)

/** Sin respuesta, en los dos sentidos: quien mira ya no quiere más, o quien comparte ya no da más. */
@Serializable
@SerialName("screen.stop")
internal data class ScreenStop(val streamId: String, val reason: String = "")

internal const val FRAME_TYPE = "screen.frame|"

/**
 * Pantallas compartidas sobre Beam (sin IA): ver la de otro dispositivo ([watch]) y dejar ver la
 * propia si hay [capturer]. Ver docs/SCREEN.md.
 *
 * Ritmo, en los dos lados, "solo el más reciente": quien comparte captura justo antes de enviar,
 * y no captura el siguiente hasta que el anterior ha salido (TCP frena si la red o quien mira va
 * lento: los estados intermedios de la pantalla simplemente no se envían). Quien mira solo guarda
 * el último fotograma.
 *
 * @param acceptRequest decide si se deja ver la pantalla a quien la pide (por defecto, sí: todos
 *   los dispositivos vinculados son del mismo usuario).
 */
class BeamScreens(
    private val beam: BeamApplication,
    private val capturer: ScreenCapturer?,
    private val acceptRequest: suspend (peerId: String) -> Boolean = { true },
    /** En vez de [capturer], cuando los fotogramas los manda otro proceso (iOS). */
    private val external: ExternalScreenShare? = null,
) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val lock = BeamLock()

    /** Lo que se está compartiendo: streamId -> emisión. */
    private class Outgoing(val peerId: String, @kotlin.concurrent.Volatile var quality: ScreenQuality, var job: Job? = null)

    private val outgoing = mutableMapOf<String, Outgoing>()
    private val watches = mutableMapOf<String, ScreenWatch>()
    private val captureMutex = Mutex()
    private var captureStarted = false

    private val _sharingWith = MutableStateFlow<Set<String>>(emptySet())

    /** A quién se le está enseñando la pantalla de este dispositivo ahora mismo. */
    val sharingWith: StateFlow<Set<String>> = _sharingWith.asStateFlow()

    val canShare: Boolean get() = capturer != null || external != null

    private val externalStreams = mutableMapOf<String, String>() // streamId -> peerId

    private val registrations: List<BeamRegistration> = listOf(
        beam.serve(ScreenStart.serializer(), ScreenStartResult.serializer(), ::onStart),
        beam.serve(ScreenUpdate.serializer(), ScreenUpdateResult.serializer()) { peerId, update ->
            val stream = lock.withLock { outgoing[update.streamId]?.takeIf { it.peerId == peerId } }
            stream?.quality = update.quality
            ScreenUpdateResult(stream != null)
        },
    )

    init {
        scope.launch {
            beam.observeIncoming(ScreenStop.serializer()).collect { (peerId, stop) ->
                lock.withLock { outgoing[stop.streamId]?.takeIf { it.peerId == peerId } }?.let { endOutgoing(stop.streamId) }
                if (lock.withLock { externalStreams[stop.streamId] == peerId }) {
                    lock.withLock { externalStreams.remove(stop.streamId) }
                    external?.end(stop.streamId)
                    publishSharing()
                }
                lock.withLock { watches[stop.streamId]?.takeIf { it.peerId == peerId } }?.let {
                    it._state.value = WatchState.Ended(stop.reason.ifEmpty { "Ha dejado de compartir" })
                    lock.withLock { watches.remove(stop.streamId) }
                }
            }
        }
        scope.launch {
            var seq = 0L
            beam.incomingRaw.collect { message ->
                if (!message.type.startsWith(FRAME_TYPE)) return@collect
                val watch = lock.withLock { watches[message.type.removePrefix(FRAME_TYPE)] } ?: return@collect
                if (watch.peerId != message.peerId) return@collect
                val jpeg = message.frame.copyOfRange(message.payloadOffset, message.frame.size)
                watch._frame.value = ScreenFrame(jpeg, ++seq, TimeSource.Monotonic.markNow())
                if (watch._state.value != WatchState.Live) watch._state.value = WatchState.Live
            }
        }
        scope.launch {
            beam.connectedPeers.collect { peers ->
                lock.withLock { outgoing.filterValues { it.peerId !in peers }.keys.toList() }.forEach { endOutgoing(it) }
                lock.withLock { externalStreams.filterValues { it !in peers }.keys.toList() }.forEach { streamId ->
                    lock.withLock { externalStreams.remove(streamId) }
                    external?.end(streamId)
                    publishSharing()
                }
            }
        }
        // Quien mira: una pantalla se da por perdida si su dispositivo no está conectado Y hace
        // rato que no llega nada. Solo lo primero no basta: en iOS los fotogramas los manda la
        // extensión aunque la sesión de la app (suspendida) se haya caído.
        scope.launch {
            while (isActive) {
                delay(1_000)
                val peers = beam.connectedPeers.value
                lock.withLock { watches.values.toList() }.filter { watch ->
                    watch.peerId !in peers &&
                        (watch._frame.value?.receivedAt?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE) > STALE_MS
                }.forEach {
                    it._state.value = WatchState.Ended("Se ha perdido la conexión")
                    lock.withLock { watches.remove(it.streamId) }
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Mirar la pantalla de otro
    // ---------------------------------------------------------------------

    /** Empieza a mirar la pantalla de [peerId]. El permiso puede tardar (en Android lo acepta el usuario). */
    @OptIn(ExperimentalUuidApi::class)
    fun watch(peerId: String, quality: ScreenQuality = ScreenQuality.FULL): ScreenWatch {
        val watch = ScreenWatch(peerId, Uuid.random().toString(), this)
        lock.withLock { watches[watch.streamId] = watch }
        scope.launch {
            val result = beam.request(
                peerId, ScreenStart(watch.streamId, quality), ScreenStart.serializer(), ScreenStartResult.serializer(),
                timeoutMs = START_TIMEOUT_MS,
            )
            val refused = when (result) {
                is BeamResult.Failure -> result.message
                is BeamResult.Success -> result.data.reason.takeIf { !result.data.ok }
            }
            if (refused != null) {
                lock.withLock { watches.remove(watch.streamId) }
                watch._state.value = WatchState.Ended(refused.ifEmpty { "No ha querido compartir" })
            }
        }
        return watch
    }

    internal suspend fun update(watch: ScreenWatch, quality: ScreenQuality) {
        beam.request(watch.peerId, ScreenUpdate(watch.streamId, quality), ScreenUpdate.serializer(), ScreenUpdateResult.serializer())
    }

    internal suspend fun stopWatching(watch: ScreenWatch) {
        if (lock.withLock { watches.remove(watch.streamId) } == null) return
        watch._state.value = WatchState.Ended("Parado")
        beam.send(watch.peerId, ScreenStop(watch.streamId), ScreenStop.serializer())
        // Si emite otro proceso (iOS), puede que la app no reciba el aviso (suspendida): al cerrarle
        // el socket por el que manda, deja de emitir. Si era un BULK normal, el siguiente envío
        // pesado abre otro.
        if (lock.withLock { watches.values.none { it.peerId == watch.peerId } }) beam.closeIncomingBulk(watch.peerId)
    }

    // ---------------------------------------------------------------------
    // Dejar ver la pantalla propia
    // ---------------------------------------------------------------------

    private suspend fun onStart(peerId: String, start: ScreenStart): ScreenStartResult {
        if (external != null) {
            if (!acceptRequest(peerId)) return ScreenStartResult(false, "No ha aceptado compartir la pantalla")
            val (host, port) = beam.peerEndpoint(peerId) ?: return ScreenStartResult(false, "No se sabe cómo llegar a ese dispositivo")
            val request = ExternalShareRequest(beam.appId, start.streamId, peerId, host, port, start.quality)
            if (!external.begin(request)) return ScreenStartResult(false, "No se ha empezado a emitir la pantalla")
            lock.withLock { externalStreams[start.streamId] = peerId }
            publishSharing()
            return ScreenStartResult(true)
        }
        val capturer = capturer ?: return ScreenStartResult(false, "Este dispositivo no puede compartir su pantalla")
        if (!acceptRequest(peerId)) return ScreenStartResult(false, "No ha aceptado compartir la pantalla")
        val ready = captureMutex.withLock {
            if (!captureStarted) captureStarted = runCatching { capturer.start() }.getOrDefault(false)
            captureStarted
        }
        if (!ready) {
            val reason = capturer.unavailableReason ?: "No se ha podido capturar la pantalla (¿permiso denegado?)"
            Log.e("No se comparte la pantalla con ${peerId.take(8)}: $reason")
            return ScreenStartResult(false, reason)
        }

        val stream = Outgoing(peerId, start.quality)
        lock.withLock { outgoing[start.streamId] = stream }
        publishSharing()
        stream.job = scope.launch { sendLoop(start.streamId, stream, capturer) }
        return ScreenStartResult(true)
    }

    private suspend fun sendLoop(streamId: String, stream: Outgoing, capturer: ScreenCapturer) {
        val type = FRAME_TYPE + streamId
        val clock = TimeSource.Monotonic
        while (scope.isActive && lock.withLock { outgoing[streamId] === stream }) {
            val started = clock.markNow()
            val quality = stream.quality
            // Se captura justo antes de enviar: siempre sale lo último, nunca una cola de antes.
            val jpeg = runCatching { capturer.capture(quality.maxWidth, quality.jpegQuality) }
                .onFailure { Log.e("Captura de pantalla fallida: ${it.message}") }
                .getOrNull()
            if (jpeg != null) {
                // Suspende hasta que sale entero: si la red va lenta, aquí se frena el ritmo.
                val sent = beam.sendBulkFrame(stream.peerId, BeamFrame.appBinary(type, jpeg, 0, jpeg.size))
                if (sent is BeamResult.Failure) {
                    Log.e("No se pudo mandar la pantalla a ${stream.peerId.take(8)}: ${sent.message}")
                    endOutgoing(streamId, notify = false)
                    return
                }
            }
            val minInterval = 1000L / quality.maxFps.coerceIn(1, 60)
            val wait = minInterval - started.elapsedNow().inWholeMilliseconds
            delay(if (jpeg == null) 100 else wait.coerceAtLeast(0))
        }
    }

    /** Deja de compartir con quien mira [streamId] (o con todos, con [stopSharing]). */
    private suspend fun endOutgoing(streamId: String, notify: Boolean = true, reason: String = "") {
        val stream = lock.withLock { outgoing.remove(streamId) } ?: return
        stream.job?.cancel()
        if (notify) beam.send(stream.peerId, ScreenStop(streamId, reason), ScreenStop.serializer())
        publishSharing()
        captureMutex.withLock {
            if (lock.withLock { outgoing.isEmpty() } && captureStarted) {
                captureStarted = false
                runCatching { capturer?.stop() }
            }
        }
    }

    /** Corta todo lo que se está compartiendo (p. ej. un botón "Dejar de compartir"). */
    suspend fun stopSharing() {
        lock.withLock { outgoing.keys.toList() }.forEach { endOutgoing(it, reason = "Ha dejado de compartir") }
        lock.withLock { externalStreams.toMap().also { externalStreams.clear() } }.forEach { (streamId, peerId) ->
            external?.end(streamId)
            beam.send(peerId, ScreenStop(streamId, "Ha dejado de compartir"), ScreenStop.serializer())
        }
        publishSharing()
    }

    private fun publishSharing() {
        _sharingWith.value = lock.withLock { (outgoing.values.map { it.peerId } + externalStreams.values).toSet() }
    }

    fun close() {
        registrations.forEach { it.cancel() }
        scope.cancel()
        runCatching { capturer?.stop() }
    }

    private companion object {
        // Dar tiempo a que el usuario acepte el permiso de captura en su pantalla.
        const val START_TIMEOUT_MS = 60_000L
        const val STALE_MS = 5_000L
    }
}

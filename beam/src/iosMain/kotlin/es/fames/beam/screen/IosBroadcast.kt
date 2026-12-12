@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package es.fames.beam.screen

import es.fames.beam.connection.BeamFrame
import es.fames.beam.connection.IosFraming
import es.fames.beam.connection.Negotiation
import es.fames.beam.connection.TcpConnection
import es.fames.beam.connection.connectTcp
import es.fames.beam.connection.negotiateIos
import es.fames.beam.core.DeviceIdentity
import es.fames.beam.core.Log
import es.fames.beam.core.PeerRole
import es.fames.beam.core.SecureChannel
import es.fames.beam.core.toByteArray
import es.fames.beam.sdk.models.HandshakeHello
import es.fames.beam.sdk.models.PURPOSE_BULK
import es.fames.beam.storage.IosBeamStorage
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSUserDefaults
import platform.ReplayKit.RPSystemBroadcastPickerView
import platform.UIKit.UIApplication
import platform.UIKit.UIButton
import platform.UIKit.UIControlEventTouchUpInside
import kotlin.io.encoding.Base64

/*
 * Pantalla del iPhone (docs/SCREEN.md §iOS). iOS solo deja capturar la pantalla entera desde una
 * Broadcast Upload Extension: otro proceso, que arranca el usuario ("Iniciar emisión"), mientras
 * la app queda en segundo plano y suspendida. Por eso los fotogramas no los manda la app sino la
 * extensión, abriendo ella el socket BULK hacia el PC con la identidad del móvil. App y extensión
 * se hablan por los NSUserDefaults del App Group:
 *
 *   beam.broadcast.request  ← la app: a quién mandar y cómo (ExternalShareRequest en JSON)
 *   beam.broadcast.state    ← la extensión: "live:<streamId>" o "ended:<streamId>:<motivo>"
 *   beam.broadcast.stop     ← la app: <streamId> que hay que dejar de emitir
 */

private const val KEY_REQUEST = "beam.broadcast.request"
private const val KEY_STATE = "beam.broadcast.state"
private const val KEY_STOP = "beam.broadcast.stop"

/** Lado de la app: implementa [ExternalScreenShare] para [BeamScreens]. */
class IosBroadcastShare internal constructor(
    appGroup: String,
    /** Bundle id de la extensión, para que el panel del sistema la ofrezca directamente. */
    private val extensionBundleId: String,
    private val startTimeoutMs: Long,
    /** Solo tests: en vez del panel del sistema, arranca la emisión y devuelve cómo recogerla. */
    private val launcher: (suspend () -> (() -> Unit))?,
) : ExternalScreenShare {
    constructor(appGroup: String, extensionBundleId: String) : this(appGroup, extensionBundleId, 55_000, null)

    private val defaults = NSUserDefaults(suiteName = appGroup)

    override suspend fun begin(request: ExternalShareRequest): Boolean {
        defaults.setObject(Json.encodeToString(ExternalShareRequest.serializer(), request), forKey = KEY_REQUEST)
        defaults.removeObjectForKey(KEY_STOP)
        defaults.setObject("waiting:${request.streamId}", forKey = KEY_STATE)
        defaults.synchronize()

        val dismiss: () -> Unit = launcher?.invoke()
            ?: withContext(Dispatchers.Main) { showPicker() }?.let { picker -> { picker.removeFromSuperview() } }
            ?: return false
        try {
            // Hasta que la extensión diga que está emitiendo (el usuario ha pulsado "Iniciar emisión").
            return withTimeoutOrNull(startTimeoutMs) {
                while (true) {
                    val state = defaults.stringForKey(KEY_STATE).orEmpty()
                    if (state == "live:${request.streamId}") return@withTimeoutOrNull true
                    if (state.startsWith("ended:${request.streamId}")) return@withTimeoutOrNull false
                    delay(300)
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: false
        } finally {
            withContext(Dispatchers.Main) { dismiss() }
        }
    }

    override fun end(streamId: String) {
        defaults.setObject(streamId, forKey = KEY_STOP)
        defaults.synchronize()
    }

    /**
     * El panel del sistema para elegir y arrancar la emisión. No hay API para abrirlo: se crea el
     * botón del sistema (RPSystemBroadcastPickerView) y se "pulsa" su botón interno.
     */
    private fun showPicker(): RPSystemBroadcastPickerView? {
        val root = UIApplication.sharedApplication.keyWindow?.rootViewController?.view ?: return null
        val picker = RPSystemBroadcastPickerView(frame = CGRectMake(0.0, 0.0, 44.0, 44.0))
        picker.preferredExtension = extensionBundleId
        picker.showsMicrophoneButton = false
        picker.alpha = 0.02
        root.addSubview(picker)
        val button = picker.subviews.firstOrNull { it is UIButton } as? UIButton
        if (button == null) {
            picker.removeFromSuperview()
            return null
        }
        button.sendActionsForControlEvents(UIControlEventTouchUpInside)
        return picker
    }
}

/**
 * Lado de la extensión (se usa desde Swift, en el `RPBroadcastSampleHandler`): lee la petición
 * del App Group, abre el socket BULK hacia el PC con la identidad del móvil y le manda los JPEG.
 * Todo síncrono: la extensión lo llama desde su propia cola.
 */
class IosBroadcastSender(appGroup: String) {
    private val defaults = NSUserDefaults(suiteName = appGroup)
    private val storage = IosBeamStorage(defaults)
    private val request: ExternalShareRequest? = defaults.stringForKey(KEY_REQUEST)?.let {
        runCatching { Json.decodeFromString(ExternalShareRequest.serializer(), it) }.getOrNull()
    }
    private var connection: TcpConnection? = null
    private var channel: SecureChannel? = null

    val maxWidth: Int get() = request?.quality?.maxWidth ?: ScreenQuality.FULL.maxWidth
    val maxFps: Int get() = request?.quality?.maxFps ?: ScreenQuality.FULL.maxFps
    val jpegQuality: Int get() = request?.quality?.jpegQuality ?: ScreenQuality.FULL.jpegQuality

    /** null si se ha conectado; si no, el motivo, para enseñarlo al terminar la emisión. */
    fun connect(): String? {
        val request = request ?: return "Ningún dispositivo ha pedido la pantalla. Pídela desde el PC."
        val identity = DeviceIdentity.loadExisting(storage)
            ?: return "La app no ha compartido su identidad con la extensión (App Group)"
        return try {
            val connection = connectTcp(request.host, request.port)
            connection.setReadTimeout(10_000)
            val hello = HandshakeHello(
                request.appId, identity.id, "iPhone", PeerRole.HUB, "movil", Base64.encode(identity.publicKeyEncoded),
                purpose = PURPOSE_BULK, tcpPort = 0,
            )
            when (val n = negotiateIos(connection, identity, hello, isInitiator = true)) {
                is Negotiation.Rejected -> {
                    connection.close()
                    n.reason
                }
                is Negotiation.Ok -> if (n.hello.id != request.peerId) {
                    connection.close()
                    "Ese no es el dispositivo que pidió la pantalla"
                } else {
                    this.connection = connection
                    this.channel = n.channel
                    setState("live:${request.streamId}")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e("Emisión: no se pudo conectar con ${request.host}:${request.port}: ${e.message}")
            "No se pudo conectar con el PC: ${e.message}"
        }
    }

    /** Manda un fotograma. false si la conexión se ha perdido (o el PC ha dejado de mirar). */
    fun sendJpeg(data: NSData): Boolean {
        val request = request ?: return false
        val connection = connection ?: return false
        val channel = channel ?: return false
        val bytes = data.toByteArray()
        return try {
            IosFraming.sendRaw(connection, BeamFrame.appBinary(FRAME_TYPE + request.streamId, bytes, 0, bytes.size), channel)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** La app ha pedido parar (el PC dejó de mirar mientras la app estaba despierta). */
    fun shouldStop(): Boolean = request != null && defaults.stringForKey(KEY_STOP) == request.streamId

    fun finish(reason: String) {
        connection?.close()
        connection = null
        request?.let { setState("ended:${it.streamId}:$reason") }
    }

    private fun setState(state: String) {
        defaults.setObject(state, forKey = KEY_STATE)
        defaults.synchronize()
    }
}

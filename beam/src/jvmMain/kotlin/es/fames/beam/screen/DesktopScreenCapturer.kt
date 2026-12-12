package es.fames.beam.screen

import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Pantalla principal del ordenador con `java.awt.Robot`. Pensado para la prueba de concepto: una
 * versión fina usaría ScreenCaptureKit en Swift (como BeamCryptoKit).
 *
 * **macOS**: el proceso necesita el permiso de "Grabación de pantalla" (Ajustes del Sistema ›
 * Privacidad y seguridad). Sin él macOS no da error: devuelve una captura con solo la barra de
 * menús, el fondo y las ventanas del PROPIO proceso; las del resto de apps no salen. Por eso
 * [start] lo comprueba antes (`CGPreflightScreenCaptureAccess`) y, si falta, lo pide al sistema y
 * no arranca (ver [unavailableReason]). El permiso es del proceso que lanza la JVM (Terminal, el
 * IDE o la .app empaquetada) y macOS no lo aplica hasta reiniciar ese proceso.
 */
class DesktopScreenCapturer : ScreenCapturer {
    private var robot: Robot? = null

    override var unavailableReason: String? = null
        private set

    override suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        unavailableReason = null
        if (GraphicsEnvironment.isHeadless()) {
            unavailableReason = "Este ordenador no tiene pantalla"
            return@withContext false
        }
        if (!MacScreenRecordingPermission.granted()) {
            MacScreenRecordingPermission.request()
            unavailableReason = "Falta el permiso de Grabación de pantalla en el Mac. Actívalo en Ajustes del " +
                "Sistema › Privacidad y seguridad › Grabación de pantalla (para la app, o para Terminal/el IDE " +
                "si la lanzas desde ahí) y vuelve a abrirla."
            return@withContext false
        }
        robot = runCatching { Robot() }.getOrNull()
        if (robot == null) unavailableReason = "No se ha podido acceder a la pantalla del ordenador"
        robot != null
    }

    override suspend fun capture(maxWidth: Int, jpegQuality: Int): ByteArray? = withContext(Dispatchers.IO) {
        val robot = robot ?: return@withContext null
        val bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
        val screen = robot.createScreenCapture(Rectangle(bounds))
        jpeg(scaleToWidth(screen, maxWidth), jpegQuality)
    }

    override fun stop() {
        robot = null
    }

    private fun scaleToWidth(image: BufferedImage, maxWidth: Int): BufferedImage {
        if (image.width <= maxWidth) return image.toRgb()
        val height = (image.height.toLong() * maxWidth / image.width).toInt().coerceAtLeast(1)
        val scaled = BufferedImage(maxWidth, height, BufferedImage.TYPE_INT_RGB)
        val g = scaled.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(image, 0, 0, maxWidth, height, null)
        g.dispose()
        return scaled
    }

    private fun BufferedImage.toRgb(): BufferedImage {
        if (type == BufferedImage.TYPE_INT_RGB) return this
        val rgb = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply { drawImage(this@toRgb, 0, 0, null); dispose() }
        return rgb
    }

    private fun jpeg(image: BufferedImage, quality: Int): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { stream ->
            writer.output = stream
            val params = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = (quality.coerceIn(1, 100) / 100f)
            }
            writer.write(null, IIOImage(image, null, null), params)
            writer.dispose()
        }
        return out.toByteArray()
    }
}

/**
 * El permiso de "Grabación de pantalla" de macOS (10.15+), por CoreGraphics. Fuera de macOS, o si
 * no se puede preguntar (macOS antiguo, JNA sin su nativo), se da por concedido: no se bloquea la
 * captura por no saberlo.
 */
internal object MacScreenRecordingPermission {
    // C `bool` es 1 byte: se lee como Byte (con Boolean JNA leería 4 y podría coger basura).
    @Suppress("FunctionName")
    private interface CoreGraphics : Library {
        fun CGPreflightScreenCaptureAccess(): Byte
        fun CGRequestScreenCaptureAccess(): Byte
    }

    private val isMac = System.getProperty("os.name").orEmpty().startsWith("Mac")

    private val coreGraphics: CoreGraphics? by lazy {
        if (!isMac) return@lazy null
        runCatching {
            Native.load("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", CoreGraphics::class.java)
        }.getOrNull()
    }

    /** null si no es macOS; si no, si se ha podido preguntar a CoreGraphics. Para los tests. */
    internal val canAsk: Boolean? get() = if (!isMac) null else coreGraphics != null

    /** Si el proceso puede ver las ventanas de otras apps. macOS lo cachea: no cambia sin reiniciar. */
    fun granted(): Boolean {
        val cg = coreGraphics ?: return true
        return runCatching { cg.CGPreflightScreenCaptureAccess() != 0.toByte() }.getOrDefault(true)
    }

    /** Pide el permiso: la primera vez sale el aviso del sistema y la app aparece en la lista de Ajustes. */
    fun request() {
        runCatching { coreGraphics?.CGRequestScreenCaptureAccess() }
    }
}

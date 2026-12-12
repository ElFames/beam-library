package es.fames.beam.screen

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Captura de verdad con Robot. Solo corre con SCREEN_LIVE=1 (necesita pantalla, y en macOS el
 * permiso de Grabación de pantalla). No guarda ni enseña la imagen: solo comprueba que es un
 * JPEG válido y del ancho pedido. Sin el permiso, start() da false con el motivo.
 */
class DesktopScreenCapturerTest {
    /** En macOS, JNA tiene que llegar a CoreGraphics; si no, el permiso no se comprobaría nunca. */
    @Test
    fun preguntaPorElPermisoEnMac() {
        val canAsk = MacScreenRecordingPermission.canAsk ?: return
        assertTrue(canAsk, "No se ha podido cargar CoreGraphics con JNA")
        println("permiso de Grabación de pantalla: ${MacScreenRecordingPermission.granted()}")
    }

    @Test
    fun capturaDeVerdad() = runBlocking<Unit> {
        if (System.getenv("SCREEN_LIVE") != "1") return@runBlocking
        val capturer = DesktopScreenCapturer()
        assertTrue(capturer.start(), capturer.unavailableReason)
        val started = System.currentTimeMillis()
        val jpeg = assertNotNull(capturer.capture(maxWidth = 1280, jpegQuality = 70))
        val ms = System.currentTimeMillis() - started
        val image = assertNotNull(ImageIO.read(ByteArrayInputStream(jpeg)), "No es un JPEG válido")
        val colors = HashSet<Int>()
        for (x in 0 until image.width step 37) for (y in 0 until image.height step 37) colors += image.getRGB(x, y)
        println("captura: ${image.width}x${image.height}, ${jpeg.size / 1024} KB, ${ms} ms, colores muestreados=${colors.size}")
        assertTrue(image.width <= 1280)
        capturer.stop()
    }
}

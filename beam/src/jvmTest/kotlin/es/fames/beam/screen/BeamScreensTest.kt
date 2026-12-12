package es.fames.beam.screen

import es.fames.beam.shutdown
import es.fames.beam.startNetwork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Captura de mentira: cada fotograma lleva su número y el ancho pedido, para poder comprobarlo. */
private class FakeCapturer(private val captureMs: Long = 0, private val allow: Boolean = true) : ScreenCapturer {
    val starts = AtomicInteger()
    val stops = AtomicInteger()
    val widths: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    private val counter = AtomicInteger()
    override suspend fun start(): Boolean = allow.also { starts.incrementAndGet() }
    override suspend fun capture(maxWidth: Int, jpegQuality: Int): ByteArray {
        if (captureMs > 0) delay(captureMs)
        widths += maxWidth
        return "frame ${counter.incrementAndGet()} w=$maxWidth".encodeToByteArray()
    }
    override fun stop() {
        stops.incrementAndGet()
    }
    val captured: Int get() = counter.get()
}

private fun ScreenFrame.text() = jpeg.decodeToString()

class BeamScreensTest {

    @Test
    fun `el movil ve la pantalla del PC y puede cambiar la calidad al vuelo`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(26000, listOf("PC"))
        val desktop = desktops.single()
        val capturer = FakeCapturer()
        try {
            BeamScreens(desktop.beam, capturer)
            val viewer = BeamScreens(mobile.beam, capturer = null)

            val watch = viewer.watch(desktop.beam.deviceId, ScreenQuality.THUMBNAIL)
            val first = withTimeout(5_000) { watch.frame.first { it != null }!! }
            assertEquals(WatchState.Live, watch.state.value)
            assertTrue(first.text().endsWith("w=480"), first.text())

            watch.setQuality(ScreenQuality.FULL)
            withTimeout(5_000) { watch.frame.first { it?.text()?.endsWith("w=1600") == true } }

            watch.stop()
            withTimeout(5_000) { while (capturer.stops.get() == 0) delay(20) }
            val after = capturer.captured
            delay(600)
            assertTrue(capturer.captured <= after + 1, "Sigue capturando tras parar: ${capturer.captured} vs $after")
            assertIs<WatchState.Ended>(watch.state.value)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `respeta los fotogramas por segundo pedidos`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(26020, listOf("PC"))
        val desktop = desktops.single()
        val capturer = FakeCapturer()
        try {
            BeamScreens(desktop.beam, capturer)
            val watch = BeamScreens(mobile.beam, null).watch(desktop.beam.deviceId, ScreenQuality(320, maxFps = 5, jpegQuality = 50))
            withTimeout(5_000) { watch.frame.first { it != null } }
            val before = capturer.captured
            delay(2_000)
            val perSecond = (capturer.captured - before) / 2.0
            assertTrue(perSecond in 3.0..6.0, "Se pidieron 5 fps y van $perSecond")
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `sin captura o sin permiso se rechaza, y si se va quien comparte se acaba`() = runBlocking<Unit> {
        // Sin captura: se rechaza.
        val (mobile, desktops) = startNetwork(26040, listOf("PC"))
        try {
            BeamScreens(desktops[0].beam, capturer = null)
            val noCapturer = BeamScreens(mobile.beam, null).watch(desktops[0].beam.deviceId)
            assertIs<WatchState.Ended>(withTimeout(5_000) { noCapturer.state.first { it is WatchState.Ended } })
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }

        // Sin permiso: se rechaza y se dice por qué.
        val (mobile1, desktops1) = startNetwork(26050, listOf("PC"))
        try {
            BeamScreens(desktops1[0].beam, FakeCapturer(allow = false))
            val denied = BeamScreens(mobile1.beam, null).watch(desktops1[0].beam.deviceId)
            val deniedState = withTimeout(5_000) { denied.state.first { it is WatchState.Ended } } as WatchState.Ended
            assertTrue("permiso" in deniedState.reason, deniedState.reason)
        } finally {
            mobile1.shutdown(); desktops1.forEach { it.shutdown() }
        }

        val (mobile2, desktops2) = startNetwork(26060, listOf("PC"))
        try {
            BeamScreens(desktops2.single().beam, FakeCapturer())
            val watch = BeamScreens(mobile2.beam, null).watch(desktops2.single().beam.deviceId)
            withTimeout(5_000) { watch.frame.first { it != null } }
            desktops2.single().shutdown()
            val ended = withTimeout(10_000) { watch.state.first { it is WatchState.Ended } }
            assertIs<WatchState.Ended>(ended)
        } finally {
            mobile2.shutdown(); desktops2.forEach { it.shutdown() }
        }
    }

    @Test
    fun `si quien mira va lento no se acumula nada - se salta a lo ultimo`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(26080, listOf("PC"))
        val desktop = desktops.single()
        // Fotogramas grandes y muchos por segundo: el emisor va al ritmo que deja TCP.
        val capturer = object : ScreenCapturer {
            val n = AtomicInteger()
            override suspend fun start() = true
            override suspend fun capture(maxWidth: Int, jpegQuality: Int) =
                ByteArray(2_000_000).also { it[0] = (n.incrementAndGet() and 0x7F).toByte() }
            override fun stop() = Unit
        }
        try {
            BeamScreens(desktop.beam, capturer)
            val watch = BeamScreens(mobile.beam, null).watch(desktop.beam.deviceId, ScreenQuality(4000, maxFps = 60, jpegQuality = 90))
            withTimeout(10_000) { watch.frame.first { it != null } }
            delay(1_500)
            val seen = watch.frame.value!!.seq
            // Cada fotograma que llega es el último que había: el número capturado y el recibido
            // van a la par (no hay una cola de fotogramas viejos esperando).
            assertTrue(capturer.n.get() - seen <= 3, "Capturados ${capturer.n.get()}, recibidos $seen: se está acumulando")
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }
}

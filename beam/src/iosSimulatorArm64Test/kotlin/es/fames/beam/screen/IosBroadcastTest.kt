package es.fames.beam.screen

import es.fames.beam.TEST_APP_ID
import es.fames.beam.connection.IosMeshBeamConnection
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.models.BeamResult
import es.fames.beam.storage.IosBeamStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.dataUsingEncoding
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Lo que haría la extensión, sin ReplayKit: cuando el usuario "pulsa Iniciar emisión", un
 * IosBroadcastSender con la identidad del App Group se conecta y manda fotogramas numerados.
 */
private class FakeExtension(private val appGroup: String) {
    val scope = CoroutineScope(Dispatchers.Default)
    var job: Job? = null

    /** Lo que se le pasa a IosBroadcastShare en lugar de abrir el panel del sistema. */
    suspend fun startBroadcast(): () -> Unit {
        job = scope.launch {
            val sender = IosBroadcastSender(appGroup)
            val error = sender.connect()
            if (error != null) {
                sender.finish(error)
                return@launch
            }
            var n = 0
            while (isActive && !sender.shouldStop()) {
                @Suppress("CAST_NEVER_SUCCEEDS")
                val data = ("frame ${++n} w=${sender.maxWidth}" as NSString).dataUsingEncoding(NSUTF8StringEncoding) as NSData
                if (!sender.sendJpeg(data)) break
                delay(1000L / sender.maxFps)
            }
            sender.finish("fin")
        }
        return {}
    }
}

class IosBroadcastTest {

    @Test
    fun `el PC ve la pantalla del iPhone emitida por otro proceso con la identidad del App Group`() = runBlocking<Unit> {
        val group = "test.beam.${Random.nextInt(1_000_000)}"
        val desktop = BeamApplication(IosBeamStorage(NSUserDefaults(suiteName = "$group.pc")), IosMeshBeamConnection(TEST_APP_ID, beaconPort = 28971, requestedTcpPort = 29971))
        val iphone = BeamApplication(IosBeamStorage.shared(group), IosMeshBeamConnection(TEST_APP_ID, beaconPort = 28972, requestedTcpPort = 29972))
        val fake = FakeExtension(group)
        try {
            desktop.start("PC", PeerRole.NODE, "pc")
            iphone.start("iPhone", PeerRole.HUB, "movil")
            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            assertTrue(iphone.pairWithCode("127.0.0.1", 29971, code) is BeamResult.Success)
            withTimeout(10_000) { desktop.connectedPeers.first { it.isNotEmpty() } }

            BeamScreens(iphone, capturer = null, external = IosBroadcastShare(group, "test.extension", 10_000, fake::startBroadcast))
            val watch = BeamScreens(desktop, capturer = null).watch(iphone.deviceId, ScreenQuality(640, maxFps = 10, jpegQuality = 50))

            val frame = withTimeout(10_000) { watch.frame.first { it != null }!! }
            assertEquals(WatchState.Live, watch.state.value)
            assertTrue(frame.jpeg.decodeToString().endsWith("w=640"), frame.jpeg.decodeToString())
            assertEquals("live:${watch.streamId}", NSUserDefaults(suiteName = group).stringForKey("beam.broadcast.state"))

            // Dejar de mirar corta la emisión aunque la app no se entere (le cierra el socket).
            watch.stop()
            withTimeout(5_000) { while (fake.job?.isActive == true) delay(50) }
            assertIs<WatchState.Ended>(watch.state.value)
        } finally {
            fake.scope.coroutineContext[Job]?.cancel()
            desktop.shutdown()
            iphone.shutdown()
        }
    }
}

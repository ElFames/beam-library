package es.fames.beam

import es.fames.beam.connection.IosMeshBeamConnection
import es.fames.beam.core.BeamStorage
import es.fames.beam.core.PeerRole
import es.fames.beam.files.BeamFileSource
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class DirStorage(name: String) : BeamStorage {
    private val map = mutableMapOf<String, String>()
    override fun readString(key: String): String? = map[key]
    override fun writeString(key: String, value: String) {
        map[key] = value
    }
    override val filesDirectory: String = NSTemporaryDirectory() + "beam-test-$name-${Random.nextInt(1_000_000)}"
}

/** Archivos por trozos y socket BULK con el transporte y el disco de iOS (POSIX + CryptoKit). */
class IosBeamFileTransferTest {

    @Test
    fun `un archivo de varios trozos va y vuelve por BULK y llega identico a disco`() = runBlocking<Unit> {
        val desktop = BeamApplication(DirStorage("pc"), IosMeshBeamConnection(TEST_APP_ID, beaconPort = 28951, requestedTcpPort = 29951))
        val mobile = BeamApplication(DirStorage("movil"), IosMeshBeamConnection(TEST_APP_ID, beaconPort = 28952, requestedTcpPort = 29952))
        try {
            desktop.start("PC", PeerRole.NODE, "pc")
            mobile.start("Movil", PeerRole.HUB, "movil")
            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            assertTrue(mobile.pairWithCode("127.0.0.1", 29951, code) is BeamResult.Success)
            withTimeout(10_000) { desktop.connectedPeers.first { it.isNotEmpty() } }

            val bytes = Random(7).nextBytes(1_000_000) // 8 trozos
            val sent = mobile.sendFile(desktop.deviceId, BeamFileSource.fromBytes("datos.bin", "application/octet-stream", bytes))
            val id = (sent as BeamResult.Success).data
            val file = assertNotNull(desktop.awaitIncomingFile(id, 15_000))
            assertEquals(bytes.size.toLong(), file.size)
            assertTrue(bytes.contentEquals(file.readBytes()), "El contenido no coincide")

            // De vuelta, leyendo ahora de disco con BeamFs de iOS.
            val back = desktop.sendFile(mobile.deviceId, BeamFileSource.fromPath(file.path))
            val backFile = assertNotNull(mobile.awaitIncomingFile((back as BeamResult.Success).data, 15_000))
            assertTrue(bytes.contentEquals(backFile.readBytes()))
        } finally {
            desktop.shutdown()
            mobile.shutdown()
        }
    }
}

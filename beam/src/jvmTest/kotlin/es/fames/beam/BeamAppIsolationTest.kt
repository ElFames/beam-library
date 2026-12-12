package es.fames.beam

import es.fames.beam.MemoryStorage
import es.fames.beam.connection.Beacon
import es.fames.beam.connection.MeshBeamConnection
import es.fames.beam.core.BeamProtocol
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.models.BeamResult
import es.fames.beam.sdk.models.BeamState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Varias apps con Beam: puertos que no chocan y redes que no se mezclan (docs/BEAM.md §12). */
class BeamAppIsolationTest {

    private fun beam(appId: String, beaconPort: Int, tcpPort: Int = 0) =
        BeamApplication(MemoryStorage(), MeshBeamConnection(appId, beaconPort, tcpPort))

    @Test
    fun `el puerto TCP lo elige el sistema y con el se empareja`() = runBlocking<Unit> {
        val node = beam(TEST_APP_ID, beaconPort = 23001)
        val hub = beam(TEST_APP_ID, beaconPort = 23002)
        try {
            node.start("PC", PeerRole.NODE, "pc")
            hub.start("Movil", PeerRole.HUB, "movil")
            val port = assertNotNull(node.tcpPort)
            assertTrue(port > 0)

            val code = withTimeout(5_000) { node.pairingCode.filterNotNull().first() }
            assertIs<BeamResult.Success<Unit>>(hub.pairWithCode("127.0.0.1", port, code))
            assertEquals(PeerRole.HUB, node.activeDevice(PeerRole.HUB)?.role)
            assertEquals("movil", node.activeDevice(PeerRole.HUB)?.deviceType)
            assertEquals("pc", hub.activeDevices(PeerRole.NODE).single().deviceType)
        } finally {
            node.shutdown(); hub.shutdown()
        }
    }

    @Test
    fun `un hub de otra app no puede emparejar`() = runBlocking<Unit> {
        val node = beam(TEST_APP_ID, beaconPort = 23011)
        val otherHub = beam("com.otra.app", beaconPort = 23012)
        try {
            node.start("PC", PeerRole.NODE, "pc")
            otherHub.start("Movil", PeerRole.HUB, "movil")
            val code = withTimeout(5_000) { node.pairingCode.filterNotNull().first() }

            val result = otherHub.pairWithCode("127.0.0.1", node.tcpPort!!, code)

            assertIs<BeamResult.Failure>(result)
            assertTrue("otra app" in result.message, result.message)
            assertTrue(node.linkedDevices().isEmpty())
            assertEquals(code, node.pairingCode.value, "Sigue esperando a su hub")
        } finally {
            node.shutdown(); otherHub.shutdown()
        }
    }

    @Test
    fun `los beacons de otra app se ignoran`() = runBlocking<Unit> {
        val node = beam(TEST_APP_ID, beaconPort = 23021)
        try {
            node.start("PC", PeerRole.NODE, "pc")
            DatagramSocket().use { socket ->
                fun sendBeacon(appId: String, id: String) {
                    val bytes = BeamProtocol.json.encodeToString(Beacon.serializer(), Beacon(appId, id, "Movil", PeerRole.HUB, "movil", 1234))
                        .encodeToByteArray()
                    socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getLoopbackAddress(), 23021))
                }
                sendBeacon("com.otra.app", "otra")
                sendBeacon(TEST_APP_ID, "misma")
                withTimeout(5_000) { node.discoveredDevices.first { devices -> devices.any { it.id == "misma" } } }
                delay(300)
            }
            assertEquals(listOf("misma"), node.discoveredDevices.value.map { it.id })
        } finally {
            node.shutdown()
        }
    }

    @Test
    fun `si otra app ya tiene el puerto de descubrimiento el arranque lo dice`() = runBlocking<Unit> {
        val first = beam(TEST_APP_ID, beaconPort = 23031)
        val second = beam("com.otra.app", beaconPort = 23031)
        try {
            first.start("A", PeerRole.NODE, "pc")
            second.start("B", PeerRole.NODE, "pc")

            val state = second.state.value
            assertIs<BeamState.Error>(state)
            assertTrue("23031" in state.message && "discoveryPort" in state.message, state.message)
        } finally {
            first.shutdown(); second.shutdown()
        }
    }
}

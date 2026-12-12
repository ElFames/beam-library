package es.fames.beam

import es.fames.beam.connection.MeshBeamConnection
import es.fames.beam.core.BeamStorage
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertTrue

internal class MemoryStorage(
    override val filesDirectory: String? = java.nio.file.Files.createTempDirectory("beam-files").toString(),
) : BeamStorage {
    private val map = mutableMapOf<String, String>()
    override fun readString(key: String): String? = map[key]
    override fun writeString(key: String, value: String) { map[key] = value }
}

internal class TestDevice(val beam: BeamApplication, val tcpPort: Int, val storage: MemoryStorage, val mesh: MeshBeamConnection)

/** Dos peers de verdad por loopback (handshake, cifrado, tramas), sin depender del broadcast. */
internal fun loopbackDevice(beaconPort: Int, tcpPort: Int, appId: String = TEST_APP_ID, storage: MemoryStorage = MemoryStorage()): TestDevice {
    val mesh = MeshBeamConnection(appId, beaconPort, tcpPort)
    return TestDevice(BeamApplication(storage, mesh), tcpPort, storage, mesh)
}

/** Un móvil (hub) emparejado con un PC (nodo) por loopback. Los puertos salen de [basePort]. */
internal suspend fun startPair(basePort: Int, desktopName: String = "PC"): Pair<TestDevice, TestDevice> {
    val mobile = loopbackDevice(basePort, basePort + 100)
    val desktop = loopbackDevice(basePort + 1, basePort + 101)
    mobile.beam.start("MiMovil", PeerRole.HUB, "movil")
    desktop.beam.start(desktopName, PeerRole.NODE, "pc")
    pair(mobile, desktop)
    return mobile to desktop
}

internal suspend fun pair(mobile: TestDevice, desktop: TestDevice) {
    val code = withTimeout(5_000) { desktop.beam.pairingCode.filterNotNull().first() }
    val paired = mobile.beam.pairWithCode("127.0.0.1", desktop.tcpPort, code)
    assertTrue(paired is BeamResult.Success, "Emparejamiento falló: $paired")
    withTimeout(10_000) {
        mobile.beam.connectedPeers.first { desktop.beam.deviceId in it }
        desktop.beam.connectedPeers.first { mobile.beam.deviceId in it }
    }
}

/** un móvil y N PCs (aquí, solo 1: el móvil tiene un PC). */
internal suspend fun startNetwork(basePort: Int, desktopNames: List<String>): Pair<TestDevice, List<TestDevice>> {
    require(desktopNames.size == 1) { "En Beam un móvil tiene un solo PC" }
    val (mobile, desktop) = startPair(basePort, desktopNames.single())
    return mobile to listOf(desktop)
}

internal fun TestDevice.shutdown() = beam.shutdown()

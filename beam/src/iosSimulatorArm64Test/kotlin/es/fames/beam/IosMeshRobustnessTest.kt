package es.fames.beam

import es.fames.beam.connection.IosMeshBeamConnection
import es.fames.beam.core.BeamStorage
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class MapStorage : BeamStorage {
    private val map = mutableMapOf<String, String>()
    override fun readString(key: String): String? = map[key]
    override fun writeString(key: String, value: String) {
        map[key] = value
    }
}

/**
 * Lo que fallaba en el iPhone y no cubría [IosMeshBeamConnectionTest]: parar y volver a iniciar
 * Beam en los mismos puertos ("Desconectar todo" + "Iniciar SDK"), y que dos peers ya vinculados
 * se vuelvan a encontrar solos después (beacons por loopback, mismo puerto de beacons para los
 * dos gracias a SO_REUSEPORT).
 */
class IosMeshRobustnessTest {

    @Test
    fun `stop y start en los mismos puertos vuelve a aceptar conexiones`() = runBlocking {
        val desktop = BeamApplication(MapStorage(), IosMeshBeamConnection(TEST_APP_ID, beaconPort = 28891, requestedTcpPort = 29993))
        val mobile = BeamApplication(MapStorage(), IosMeshBeamConnection(TEST_APP_ID, beaconPort = 28892, requestedTcpPort = 29994))
        try {
            desktop.start("Desktop", PeerRole.NODE, "pc")
            mobile.start("Mobile", PeerRole.HUB, "movil")
            delay(300)
            desktop.shutdown()
            desktop.start("Desktop", PeerRole.NODE, "pc")

            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            val pair = mobile.pairWithCode("127.0.0.1", 29993, code)
            assertTrue(pair is BeamResult.Success, "Tras reiniciar no se pudo emparejar: $pair")
        } finally {
            desktop.shutdown()
            mobile.shutdown()
            delay(200)
        }
    }

    @Test
    fun `peers vinculados se reconectan solos tras reiniciar uno`() = runBlocking {
        // Mismo puerto de beacons para los dos: se oyen por broadcast/loopback como en una WiFi.
        val beaconPort = 28895
        val desktopStorage = MapStorage()
        val desktop = BeamApplication(desktopStorage, IosMeshBeamConnection(TEST_APP_ID, beaconPort = beaconPort, requestedTcpPort = 29995, beaconIntervalMs = 500))
        val mobile = BeamApplication(MapStorage(), IosMeshBeamConnection(TEST_APP_ID, beaconPort = beaconPort, requestedTcpPort = 29996, beaconIntervalMs = 500))
        try {
            desktop.start("Desktop", PeerRole.NODE, "pc")
            mobile.start("Mobile", PeerRole.HUB, "movil")
            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            val pair = mobile.pairWithCode("127.0.0.1", 29995, code)
            assertTrue(pair is BeamResult.Success, "Emparejamiento falló: $pair")

            // El Desktop se reinicia: el móvil pierde la conexión y debe recuperarla solo.
            desktop.shutdown()
            withTimeout(5_000) { mobile.connectedPeers.first { it.isEmpty() } }
            desktop.start("Desktop", PeerRole.NODE, "pc")

            withTimeout(15_000) {
                mobile.connectedPeers.first { it == listOf(desktop.deviceId) }
                desktop.connectedPeers.first { it == listOf(mobile.deviceId) }
            }

            // Y el canal funciona de verdad tras reconectar.
            val sent = mobile.send(desktop.deviceId, "hola", String.serializer())
            assertTrue(sent is BeamResult.Success, "Envío tras reconectar falló: $sent")
            val received = withTimeout(5_000) {
                desktop.observeIncoming(String.serializer()).first()
            }
            assertEquals(mobile.deviceId to "hola", received)
        } finally {
            desktop.shutdown()
            mobile.shutdown()
            delay(200)
        }
    }
}

package es.fames.beam.connectivity

import es.fames.beam.sdk.models.BeamResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class DesktopWifiJoinerTest {
    @Test
    fun `un fallo con codigo 0 no se da por bueno`() {
        assertIs<BeamResult.Failure>(DesktopWifiJoiner.joinResult(0, "Could not find network X.\n"))
        assertIs<BeamResult.Failure>(DesktopWifiJoiner.joinResult(1, ""))
        assertIs<BeamResult.Success<Unit>>(DesktopWifiJoiner.joinResult(0, ""))
    }

    @Test
    fun `encuentra la interfaz WiFi entre las demas`() {
        val output = "\nHardware Port: Ethernet\nDevice: en5\nEthernet Address: aa\n\nHardware Port: Wi-Fi\nDevice: en0\nEthernet Address: bb\n"
        assertEquals("en0", DesktopWifiJoiner.parseWifiDevice(output))
        assertNull(DesktopWifiJoiner.parseWifiDevice("Hardware Port: Ethernet\nDevice: en5\n"))
    }
}

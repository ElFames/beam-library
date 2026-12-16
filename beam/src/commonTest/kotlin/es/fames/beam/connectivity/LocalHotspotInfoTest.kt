package es.fames.beam.connectivity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LocalHotspotInfoTest {
    @Test
    fun `el QR de WiFi lleva el nombre y la clave`() {
        assertEquals("WIFI:T:WPA;S:AndroidShare_1234;P:abcd1234;;", LocalHotspotInfo("AndroidShare_1234", "abcd1234").toWifiQr())
    }

    @Test
    fun `los caracteres reservados van escapados`() {
        assertEquals("""WIFI:T:WPA;S:a\;b\:c;P:x\\y\,z\"w;;""", LocalHotspotInfo("a;b:c", "x\\y,z\"w").toWifiQr())
    }

    @Test
    fun `la clave no sale al imprimirlo`() {
        assertFalse("secreta1" in LocalHotspotInfo("red", "secreta1").toString())
    }
}

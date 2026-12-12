package es.fames.beam

import es.fames.beam.core.BeamPorts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * El puerto de descubrimiento tiene que salir igual en todas las plataformas (y en cualquier
 * implementación futura fuera de Kotlin): valores fijados calculados aparte con FNV-1a 32.
 */
class BeamPortsTest {

    @Test
    fun puertoDerivadoDelAppIdFijado() {
        assertEquals(40975, BeamPorts.discoveryPort("es.fames.test"))
        assertEquals(46520, BeamPorts.discoveryPort("es.fames.appintegration"))
        assertEquals(42326, BeamPorts.discoveryPort("com.empresa.app"))
        assertEquals(43091, BeamPorts.discoveryPort("ñandú"))
    }

    @Test
    fun siempreDentroDelRango() {
        (0 until 500).map { BeamPorts.discoveryPort("app.$it") }.forEach {
            assertTrue(it in BeamPorts.DISCOVERY_BASE until BeamPorts.DISCOVERY_BASE + BeamPorts.DISCOVERY_RANGE, "$it")
        }
    }
}

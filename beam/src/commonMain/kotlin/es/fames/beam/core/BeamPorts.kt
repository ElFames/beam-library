package es.fames.beam.core

/**
 * Puertos de Beam por app (ver docs/BEAM.md §12). Varias apps con Beam en el mismo dispositivo
 * no pueden compartir puertos fijos, así que:
 *
 * - **Descubrimiento (UDP)**: se deriva del `appId`. Todos los dispositivos de una misma app
 *   calculan el mismo sin configurar nada, y apps distintas caen (casi siempre) en puertos
 *   distintos: 1 entre [DISCOVERY_RANGE] de coincidir. Si coinciden, el arranque falla con un
 *   error claro y la app puede forzar otro puerto.
 * - **Conexiones (TCP)**: puerto libre que elige el sistema al arrancar, anunciado en el beacon.
 *   No puede chocar.
 *
 * El hash es FNV-1a de 32 bits sobre los bytes UTF-8, implementado a mano: tiene que dar lo
 * mismo en JVM, iOS y en cualquier implementación futura fuera de Kotlin.
 */
object BeamPorts {
    const val DISCOVERY_BASE = 40_000
    const val DISCOVERY_RANGE = 9_000

    fun discoveryPort(appId: String): Int {
        // En Long y no en UInt: el backend de Android de Kotlin 2.2 revienta al evaluar en
        // compilación conversiones a UInt de constantes. Mismo resultado (BeamPortsTest).
        var hash = 0x811C9DC5L
        for (byte in appId.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash = (hash * 0x01000193L) and 0xFFFFFFFFL
        }
        return DISCOVERY_BASE + (hash % DISCOVERY_RANGE).toInt()
    }
}

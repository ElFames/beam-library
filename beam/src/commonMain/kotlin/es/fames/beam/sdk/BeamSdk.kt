package es.fames.beam.sdk

import es.fames.beam.connection.BeamConnection
import es.fames.beam.core.BeamLock
import es.fames.beam.core.BeamPorts
import es.fames.beam.core.BeamStorage
import es.fames.beam.core.Locator

/**
 * Cada plataforma provee su propia implementación de [BeamConnection] (en JVM/Android
 * es `MeshBeamConnection`, con sockets `java.net.*`; en iOS `IosMeshBeamConnection`, con
 * sockets POSIX) — `commonMain` nunca puede nombrar la clase concreta.
 */
internal expect fun createDefaultBeamConnection(appId: String, discoveryPort: Int): BeamConnection

object BeamSdk {
    private val lock = BeamLock()

    /**
     * Entrada de Beam (solo transporte, sin IA).
     *
     * @param appId identifica la red de esta app: solo se descubren y conectan entre sí los
     *   dispositivos con el mismo [appId] (p. ej. el applicationId / bundle id). Del [appId] sale
     *   también el puerto de descubrimiento, así que varias apps con Beam en el mismo dispositivo
     *   no chocan (ver docs/BEAM.md §12).
     * @param discoveryPort solo si hace falta forzarlo (dos apps a las que les toque el mismo):
     *   todos los dispositivos de la app tienen que usar el mismo.
     */
    fun init(
        storage: BeamStorage,
        appId: String,
        discoveryPort: Int = BeamPorts.discoveryPort(appId),
    ): BeamApplication {
        require(appId.isNotBlank()) { "appId no puede estar vacío" }
        val connection = lock.withLock {
            Locator.connections.getOrPut(appId) { createDefaultBeamConnection(appId, discoveryPort) }
        }
        return BeamApplication(storage, connection)
    }
}

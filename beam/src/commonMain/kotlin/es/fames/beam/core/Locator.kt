package es.fames.beam.core

import es.fames.beam.connection.BeamConnection

/** Una conexión por app (`appId`) y proceso: dos `BeamSdk.init` de la misma app comparten la suya. */
internal object Locator {
    val connections = mutableMapOf<String, BeamConnection>()
}

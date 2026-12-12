package es.fames.beam.sdk

import es.fames.beam.connection.BeamConnection
import es.fames.beam.connection.IosMeshBeamConnection

internal actual fun createDefaultBeamConnection(appId: String, discoveryPort: Int): BeamConnection =
    IosMeshBeamConnection(appId, beaconPort = discoveryPort)

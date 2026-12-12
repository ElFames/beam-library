package es.fames.beam.sdk

import es.fames.beam.connection.BeamConnection
import es.fames.beam.connection.MeshBeamConnection

internal actual fun createDefaultBeamConnection(appId: String, discoveryPort: Int): BeamConnection =
    MeshBeamConnection(appId, beaconPort = discoveryPort)

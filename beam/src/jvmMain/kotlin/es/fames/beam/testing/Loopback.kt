package es.fames.beam.testing

import es.fames.beam.connection.MeshBeamConnection
import es.fames.beam.core.BeamStorage
import es.fames.beam.sdk.BeamApplication

/**
 * Para tests de los protocolos que van encima de Beam: un peer con puertos fijos que se conecta por
 * loopback (127.0.0.1) sin depender del broadcast. No usar en producción.
 */
fun loopbackBeam(storage: BeamStorage, appId: String, beaconPort: Int, tcpPort: Int): BeamApplication =
    BeamApplication(storage, MeshBeamConnection(appId, beaconPort, tcpPort))

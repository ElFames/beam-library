package es.fames.beam.connection

import es.fames.beam.core.PeerRole
import kotlinx.serialization.Serializable

/**
 * Anuncio UDP periódico: "aquí estoy, soy este id, con este papel, y escucho TCP en este
 * puerto". Sin esto no hay discovery. [appId] separa las redes de apps distintas: un beacon de
 * otra app se ignora aunque llegue al mismo puerto. [tcpPort] lo elige el sistema al arrancar
 * (ver [BeamPorts]), así que solo se conoce por aquí.
 */
@Serializable
internal data class Beacon(
    val appId: String,
    val id: String,
    val name: String,
    val role: PeerRole,
    val deviceType: String,
    val tcpPort: Int
)

data class DiscoveredDevice(
    val id: String,
    val name: String,
    val role: PeerRole,
    val deviceType: String,
    val address: String,
    val port: Int,
    val trusted: Boolean
)

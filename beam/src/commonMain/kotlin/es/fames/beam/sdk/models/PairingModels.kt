package es.fames.beam.sdk.models

import es.fames.beam.core.PeerRole
import kotlinx.serialization.Serializable

/**
 * Primer mensaje del handshake TCP: cada lado se presenta con su identidad estable.
 * No lleva secretos, solo la clave pública (que es pública por definición). [appId] tiene que
 * coincidir (si no, es otra app y se corta). [role] hace falta para saber quién teclea el código
 * y para la invariante de cardinalidad del historial (ver docs/BEAM.md §2).
 */
@Serializable
internal data class HandshakeHello(
    val appId: String,
    val id: String,
    val name: String,
    val role: PeerRole,
    val deviceType: String,
    val publicKeyBase64: String,
    /** [PURPOSE_MAIN] = la sesión de siempre; [PURPOSE_BULK] = segundo socket solo para lo pesado (docs/BEAM.md §2.1). */
    val purpose: String = PURPOSE_MAIN,
    /** Puerto TCP en el que escucha quien se presenta: hace falta para abrirle el socket BULK. */
    val tcpPort: Int = 0,
)

internal const val PURPOSE_MAIN = "main"
internal const val PURPOSE_BULK = "bulk"

/**
 * Clave efímera ECDH de esta sesión, firmada con la clave de identidad de quien la envía.
 * La firma evita que alguien intercepte la conexión y sustituya la clave efímera por la suya:
 * solo el dueño de la identidad anunciada en el [HandshakeHello] pudo haber firmado esto.
 */
@Serializable
internal data class EphemeralOffer(
    val publicKeyBase64: String,
    val signatureBase64: String
)

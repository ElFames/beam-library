package es.fames.beam.sdk.models

import es.fames.beam.core.LinkState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Mensajes de PROTOCOLO de Beam (no de aplicación): viajan cifrados por el mismo
 * canal que cualquier mensaje normal, pero [MeshBeamConnection] los intercepta y
 * los gestiona internamente en vez de entregárselos a la app vía `observeIncoming`.
 * Se distinguen del payload de aplicación por el campo "type" (el nombre de
 * serialización de cada variante, ver cada @SerialName).
 */
@Serializable
sealed class ControlMessage {

    /** "Ya no eres el dispositivo activo" — dispara auto-desvinculación en quien lo recibe. */
    @Serializable
    @SerialName("link_state_changed")
    data class LinkStateChanged(val state: LinkState) : ControlMessage()

    /** El hub manda el código que ha leído en la pantalla (o la etiqueta) del nodo. */
    @Serializable
    @SerialName("pair_code_submit")
    data class PairCodeSubmit(val code: String) : ControlMessage()

    /** El nodo confirma o rechaza el código recibido. */
    @Serializable
    @SerialName("pair_code_result")
    data class PairCodeResult(val success: Boolean) : ControlMessage()
}

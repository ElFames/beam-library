package es.fames.beam.connection

import es.fames.beam.core.PeerRole

/**
 * Mensaje de aplicación ya descifrado, con el id del peer que lo mandó (imprescindible en cuanto
 * hay más de dos nodos). Guarda el frame entero y el offset del payload en vez de recortarlo, para
 * no duplicar en memoria un mensaje que puede pesar varios MB (un archivo, por ejemplo).
 */
internal class IncomingMessage(
    val peerId: String,
    val type: String,
    val frame: ByteArray,
    val payloadOffset: Int
) {
    fun payloadAsString(): String = frame.decodeToString(payloadOffset, frame.size)

    val payloadSize: Int get() = frame.size - payloadOffset
}

/**
 * Notifica a la app de cambios en el estado de vinculación, para que pueda
 * reflejarlo en la UI (pantalla *Devices*, historial...). Sustituye al antiguo
 * `PairingRequestEvent`/fingerprint-a-confirmar: ahora la confirmación la da el
 * código de Desktop, no un código a comparar en ambos lados.
 */
sealed class LinkEvent {
    data class Linked(val deviceId: String, val role: PeerRole, val name: String) : LinkEvent()
    data class Unlinked(val deviceId: String) : LinkEvent()
}

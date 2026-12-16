package es.fames.beam.connectivity

import kotlinx.coroutines.flow.StateFlow

/** Red WiFi creada por este dispositivo: lo que necesita otro para unirse. */
data class LocalHotspotInfo(val ssid: String, val passphrase: String) {

    /**
     * Texto para un código QR de WiFi. La cámara de Android y la de iOS lo reconocen y ofrecen
     * unirse a la red, sin teclear la clave.
     */
    fun toWifiQr(): String = "WIFI:T:WPA;S:${escapeWifiQr(ssid)};P:${escapeWifiQr(passphrase)};;"

    // La clave no debe acabar en un log por imprimir el objeto.
    override fun toString(): String = "LocalHotspotInfo(ssid=$ssid)"
}

private fun escapeWifiQr(value: String): String = buildString {
    value.forEach { c ->
        if (c in "\\;,:\"") append('\\')
        append(c)
    }
}

/**
 * Crea una red WiFi local para cuando no hay ninguna que compartir (ver BEAM.md §9). Solo hay
 * implementación en Android (`LocalHotspotController`): iOS no deja que una app active el suyo.
 *
 * El nombre y la clave los elige el sistema al azar cada vez, así que hay que pasárselos al otro
 * lado (p. ej. con [LocalHotspotInfo.toWifiQr]).
 */
interface HotspotController {
    /** La red activa, o null si no hay. */
    val hotspot: StateFlow<LocalHotspotInfo?>

    /** Por qué no se pudo crear, o null. */
    val error: StateFlow<String?>

    fun start()
    fun stop()
}

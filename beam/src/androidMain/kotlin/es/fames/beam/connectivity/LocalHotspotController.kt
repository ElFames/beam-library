package es.fames.beam.connectivity

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import es.fames.beam.core.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Crea una red WiFi local con `WifiManager.startLocalOnlyHotspot`: sin internet y sin que el
 * usuario tenga que activar nada en Ajustes.
 *
 * Permisos (los declara y los pide la app, no Beam, para no imponérselos a quien no use esto):
 * - `CHANGE_WIFI_STATE`.
 * - Android 13+: `NEARBY_WIFI_DEVICES`. Antes: `ACCESS_FINE_LOCATION` y la ubicación encendida.
 *
 * La red vive mientras viva el proceso y nadie llame a [stop]. Para mantenerla con la app en segundo
 * plano, la app necesita un servicio en primer plano.
 */
class LocalHotspotController(context: Context) : HotspotController {

    private val wifiManager = context.applicationContext
        .getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val lock = Any()
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    // Android tarda en contestar y no admite otra petición mientras tanto (IllegalStateException).
    private var starting = false

    // Se ha llamado a stop() antes de que Android contestara: al llegar la red, se cierra.
    private var stopRequested = false

    private val _hotspot = MutableStateFlow<LocalHotspotInfo?>(null)
    override val hotspot: StateFlow<LocalHotspotInfo?> = _hotspot.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error.asStateFlow()

    private val callback = object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) = synchronized(lock) {
            starting = false
            val info = extractInfo(res)
            when {
                stopRequested -> res.close()
                info == null -> {
                    res.close()
                    fail("Android no ha dado el nombre o la clave del hotspot local")
                }
                else -> {
                    reservation = res
                    _error.value = null
                    _hotspot.value = info
                    Log.i("Hotspot local activo: ${info.ssid}")
                }
            }
        }

        override fun onStopped() = synchronized(lock) {
            starting = false
            reservation = null
            _hotspot.value = null
            Log.i("Hotspot local detenido")
        }

        override fun onFailed(reason: Int) = synchronized(lock) {
            starting = false
            reservation = null
            fail("No se pudo crear el hotspot local: ${describe(reason)}")
        }
    }

    @SuppressLint("MissingPermission") // Lo pide la app; sin él, SecurityException (abajo).
    override fun start(): Unit = synchronized(lock) {
        stopRequested = false
        if (reservation != null || starting) return
        _error.value = null
        starting = true
        try {
            wifiManager.startLocalOnlyHotspot(callback, null)
        } catch (e: SecurityException) {
            starting = false
            fail("Falta el permiso de dispositivos cercanos/ubicación, o la ubicación está apagada")
        } catch (e: IllegalStateException) {
            starting = false
            fail("Esta app ya tiene otro hotspot local activo")
        }
    }

    override fun stop(): Unit = synchronized(lock) {
        stopRequested = starting
        reservation?.close()
        reservation = null
        _hotspot.value = null
    }

    private fun fail(message: String) {
        _hotspot.value = null
        _error.value = message
        Log.e(message)
    }

    private fun describe(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "no hay canal WiFi disponible"
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "el WiFi está en un modo incompatible (¿compartiendo internet?)"
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "este dispositivo no lo permite"
        else -> "error de Android $reason"
    }

    @Suppress("DEPRECATION")
    private fun extractInfo(res: WifiManager.LocalOnlyHotspotReservation): LocalHotspotInfo? {
        val (ssid, passphrase) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            res.softApConfiguration.let { it.ssid to it.passphrase }
        } else {
            res.wifiConfiguration.let { it?.SSID?.removeSurrounding("\"") to it?.preSharedKey?.removeSurrounding("\"") }
        }
        return if (ssid == null || passphrase == null) null else LocalHotspotInfo(ssid, passphrase)
    }
}

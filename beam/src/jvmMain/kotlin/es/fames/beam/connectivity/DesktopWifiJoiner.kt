package es.fames.beam.connectivity

import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Une este ordenador a una red WiFi, p. ej. la que ha creado un móvil con `LocalHotspotController`.
 * Solo macOS, con `networksetup` (viene con el sistema).
 *
 * Desconecta el equipo de su WiFi actual: llámalo solo cuando lo pida el usuario.
 */
class DesktopWifiJoiner {

    suspend fun join(ssid: String, passphrase: String): BeamResult<Unit> = withContext(Dispatchers.IO) {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) {
            return@withContext BeamResult.Failure("Unirse a una WiFi desde la app solo está disponible en macOS")
        }
        try {
            val device = parseWifiDevice(run("-listallhardwareports").second)
                ?: return@withContext BeamResult.Failure("No se encontró la interfaz WiFi")
            val (exitCode, output) = run("-setairportnetwork", device, ssid, passphrase)
            joinResult(exitCode, output)
        } catch (e: java.io.IOException) {
            BeamResult.Failure("No se pudo ejecutar networksetup: ${e.message}")
        }
    }

    private fun run(vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder("networksetup", *args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }

    internal companion object {
        /** `networksetup` sale con código 0 aunque no se haya unido: el fallo solo se ve en el texto. */
        fun joinResult(exitCode: Int, output: String): BeamResult<Unit> =
            if (exitCode == 0 && output.isBlank()) BeamResult.Success(Unit)
            else BeamResult.Failure(output.trim().ifEmpty { "networksetup terminó con código $exitCode" })

        /** La interfaz (`en0`...) del puerto WiFi en la salida de `-listallhardwareports`. */
        fun parseWifiDevice(output: String): String? {
            val lines = output.lines()
            val port = lines.indexOfFirst { it.startsWith("Hardware Port:") && ("Wi-Fi" in it || "AirPort" in it) }
            if (port == -1) return null
            return lines.getOrNull(port + 1)?.substringAfter("Device:", "")?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}

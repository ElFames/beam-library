package es.fames.beam.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Estado de una vinculación, compartido por los dos lados (móvil, Desktop) —
 * ver docs/BEAM.md §3.
 */
enum class LinkState { FABRICA, DESCUBRIENDO, VINCULANDO, VINCULADO, DESVINCULADO }

/**
 * Papel de un dispositivo en la red (ver docs/BEAM.md §2):
 * - [HUB]: el móvil. Es quien teclea el código para emparejar. Tiene como mucho un PC activo.
 * - [NODE]: cualquier otro dispositivo (un PC...). Es quien tiene el código (en pantalla, o impreso
 *   si no tiene pantalla) y puede tener varios móviles vinculados a la vez.
 *
 * El tipo concreto de dispositivo ("pc", "lavadora"...) no cambia el protocolo: va aparte, como
 * texto libre (`deviceType`), para enseñarlo y para que la IA sepa qué es cada cosa.
 */
enum class PeerRole { HUB, NODE }

@Serializable
data class LinkedDevice(
    val deviceId: String,
    val role: PeerRole,
    val deviceType: String,
    val name: String,
    val publicKeyBase64: String,
    val state: LinkState,
    val active: Boolean
)

/**
 * Guarda un HISTÓRICO de todos los peers con los que se ha intentado/logrado
 * vincular, cada uno con su propio estado — no solo "confío en este id".
 * Invariante de `active` (ver docs/BEAM.md §2):
 * - Un PC (nodo) puede tener a la vez **N móviles (hubs) activos**.
 * - Un móvil (hub) tiene como mucho **1 PC activo**: vincular otro desvincula el anterior.
 */
internal class DeviceHistoryStore(private val storage: BeamStorage) {

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = BeamLock()
    private var cache: MutableMap<String, LinkedDevice> = load()

    private fun load(): MutableMap<String, LinkedDevice> {
        val raw = storage.readString(KEY) ?: return mutableMapOf()
        return try {
            json.decodeFromString<List<LinkedDevice>>(raw).associateBy { it.deviceId }.toMutableMap()
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun persist() {
        storage.writeString(KEY, json.encodeToString(cache.values.toList()))
    }

    fun get(deviceId: String): LinkedDevice? = lock.withLock { cache[deviceId] }

    fun isActive(deviceId: String): Boolean = lock.withLock { cache[deviceId]?.active == true }

    /** Primer activo con este [role] (en el móvil, su único PC). */
    fun activeDevice(role: PeerRole): LinkedDevice? = lock.withLock { cache.values.firstOrNull { it.role == role && it.active } }

    /** Todos los activos con este [role] (en el PC, sus móviles). */
    fun activeDevices(role: PeerRole): List<LinkedDevice> = lock.withLock { cache.values.filter { it.role == role && it.active } }

    fun all(): List<LinkedDevice> = lock.withLock { cache.values.toList() }

    /**
     * Marca [deviceId] como vinculado y activo. Se llama solo desde un flujo de
     * emparejamiento EXPLÍCITO (código confirmado) — nunca automáticamente por el
     * discovery pasivo.
     *
     * Con [exclusive] (el móvil vinculando un PC) desactiva cualquier otro activo con el mismo papel;
     * sin él (el PC vinculando un móvil) los demás siguen. Devuelve los que se han desactivado, para
     * que la conexión les avise y los cierre.
     */
    fun link(deviceId: String, role: PeerRole, deviceType: String, name: String, publicKeyBase64: String, exclusive: Boolean): List<String> = lock.withLock {
        val replaced = if (!exclusive) emptyList() else cache.values.filter { it.role == role && it.active && it.deviceId != deviceId }
        replaced.forEach { cache[it.deviceId] = it.copy(active = false, state = LinkState.DESVINCULADO) }
        cache[deviceId] = LinkedDevice(deviceId, role, deviceType, name, publicKeyBase64, LinkState.VINCULADO, active = true)
        persist()
        replaced.map { it.deviceId }
    }

    fun unlink(deviceId: String) = lock.withLock {
        cache[deviceId]?.let { cache[deviceId] = it.copy(active = false, state = LinkState.DESVINCULADO) }
        persist()
    }

    private companion object {
        const val KEY = "beam.device_history"
    }
}

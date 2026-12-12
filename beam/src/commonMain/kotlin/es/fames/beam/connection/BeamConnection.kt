package es.fames.beam.connection

import es.fames.beam.core.DeviceHistoryStore
import es.fames.beam.core.DeviceIdentity
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Transporte de red de Beam. Simétrico a propósito (cualquiera anuncia, descubre,
 * acepta y conecta) — solo hay dos [PeerRole] (HUB, NODE). Cuando no comparten
 * red ya (fuera de casa/oficina), el móvil comparte su propia conexión (hotspot local
 * en Android, Hotspot personal en iOS) y el Desktop se une a ella como a cualquier
 * WiFi — sin ningún dispositivo ni protocolo intermedio (ver docs/BEAM.md §9).
 */
internal interface BeamConnection {
    /** La red de esta app: beacons y handshakes de otro `appId` se ignoran. */
    val appId: String

    /** Puerto TCP en el que se escucha ahora mismo (lo elige el sistema), null si no ha arrancado. */
    val tcpPort: Int?

    val discoveredDevices: StateFlow<List<DiscoveredDevice>>
    val connectedPeers: StateFlow<List<String>>
    val linkEvents: SharedFlow<LinkEvent>

    /**
     * Id del peer cada vez que se abre una sesión con él, también cuando sustituye a otra que
     * seguía abierta (el otro lado volvió a conectar tras suspenderse o cambiar de red). En ese caso
     * [connectedPeers] no cambia, así que quien necesite rehacer algo por sesión (volver a pedir
     * datos, resuscribirse) debe escuchar esto.
     */
    val sessionOpened: SharedFlow<String>
    val incomingMessages: SharedFlow<IncomingMessage>

    /** Código de emparejamiento que este nodo está mostrando ahora mismo (null si no aplica). */
    val pairingCode: StateFlow<String?>

    fun start(identity: DeviceIdentity, history: DeviceHistoryStore, deviceName: String, myRole: PeerRole, deviceType: String)
    fun stop()

    /** Conexión directa a una IP conocida, saltándose el discovery (fallback manual / tests). */
    suspend fun connectDirect(host: String, port: Int): BeamResult<Unit>

    /** Empareja (siendo hub) con un nodo enviando el código que se está leyendo en su pantalla o etiqueta. */
    suspend fun pairWithCode(host: String, port: Int, code: String): BeamResult<Unit>

    /** Desvincula localmente y avisa al otro lado si está conectado ahora mismo. */
    fun unlink(deviceId: String)

    /**
     * [bulk] = por el segundo socket de ese peer (lo pesado: trozos de archivo, fotogramas), para
     * no bloquear el principal. Lo que forme una secuencia (los trozos de un archivo) tiene que ir
     * entero por el mismo [bulk]: entre sockets no hay orden garantizado.
     */
    suspend fun send(peerId: String, data: ByteArray, onProgress: ((Float) -> Unit)? = null, bulk: Boolean = false): BeamResult<Unit>
    fun disconnect(peerId: String)

    /** Dónde escucha [peerId] (IP y puerto TCP), para que otro proceso le abra un socket BULK. */
    fun peerEndpoint(peerId: String): Pair<String, Int>?

    /** Cierra los sockets BULK que [peerId] nos ha abierto (p. ej. para que deje de mandar pantalla). */
    fun closeIncomingBulk(peerId: String)
}

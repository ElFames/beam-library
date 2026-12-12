package es.fames.beam.sdk

import es.fames.beam.connection.BeamFrame
import es.fames.beam.connection.IncomingMessage
import es.fames.beam.core.BeamLock
import es.fames.beam.core.Log
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Quita un manejador registrado con [BeamApplication.serve]. */
fun interface BeamRegistration {
    fun cancel()
}

/**
 * Petición/respuesta sobre los mensajes de aplicación de Beam (ver docs/BEAM.md §10). No cambia
 * el formato de la trama: la correlación va en el `type` del frame de aplicación, que nunca
 * choca con un `serialName` de la app porque lleva `|`:
 *
 * ```
 * A rpc.req|<id>|<serialName de la petición>\n<json de la petición>
 * A rpc.res|<id>\n<json de la respuesta>
 * A rpc.err|<id>\n<json string con el motivo>
 * ```
 *
 * El JSON de la petición y de la respuesta viaja tal cual, sin envolverlo en otro JSON: un
 * mensaje grande (un archivo adjunto) no se copia ni se escapa dos veces.
 *
 * Los manejadores se registran por tipo de petición y los atiende un único colector que vive lo
 * mismo que el [BeamApplication]: a diferencia de `observeIncoming`, una petición que llega
 * antes de que nadie "escuche" no se pierde si su manejador ya estaba registrado, y si no hay
 * manejador el que pregunta recibe un error en vez de esperar al timeout.
 */
internal class BeamRpc(
    private val scope: CoroutineScope,
    private val sendFrame: suspend (peerId: String, frame: ByteArray) -> BeamResult<Unit>,
    private val connectedPeers: Flow<List<String>>,
) {
    private sealed interface Reply {
        class Ok(val json: String) : Reply
        class Err(val message: String) : Reply
    }

    // Lock no suspendible: registrar un manejador es síncrono, para que una petición que llegue
    // justo después de `serve()` ya lo encuentre.
    private val lock = BeamLock()
    private val pending = mutableMapOf<String, CompletableDeferred<Reply>>()
    private val handlers = mutableMapOf<String, suspend (peerId: String, json: String) -> String>()

    /** Lo llama [BeamApplication] con cada mensaje entrante. Devuelve true si era de RPC. */
    fun dispatch(message: IncomingMessage): Boolean {
        val type = message.type
        when {
            type.startsWith(RESPONSE) -> complete(type.removePrefix(RESPONSE), Reply.Ok(message.payloadAsString()))
            type.startsWith(ERROR) -> {
                val reason = runCatching { Json.decodeFromString(String.serializer(), message.payloadAsString()) }
                    .getOrDefault("Error desconocido")
                complete(type.removePrefix(ERROR), Reply.Err(reason))
            }
            type.startsWith(REQUEST) -> handleRequest(message)
            else -> return false
        }
        return true
    }

    fun <Req, Res> serve(
        requestSerializer: KSerializer<Req>,
        responseSerializer: KSerializer<Res>,
        handler: suspend (peerId: String, request: Req) -> Res,
    ): BeamRegistration {
        val type = requestSerializer.descriptor.serialName
        val raw: suspend (String, String) -> String = { peerId, json ->
            val request = Json.decodeFromString(requestSerializer, json)
            Json.encodeToString(responseSerializer, handler(peerId, request))
        }
        lock.withLock { handlers[type] = raw }
        return BeamRegistration {
            lock.withLock { if (handlers[type] === raw) handlers.remove(type) }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    suspend fun <Req, Res> request(
        peerId: String,
        request: Req,
        requestSerializer: KSerializer<Req>,
        responseSerializer: KSerializer<Res>,
        timeoutMs: Long,
    ): BeamResult<Res> {
        val id = Uuid.random().toString()
        val reply = CompletableDeferred<Reply>()
        lock.withLock { pending[id] = reply }

        // Si el peer se va mientras se espera, se falla ya en vez de esperar al timeout.
        val watcher = scope.launch {
            connectedPeers.first { peerId !in it }
            reply.complete(Reply.Err("Se ha perdido la conexión con el dispositivo"))
        }
        try {
            val frame = BeamFrame.app(
                "$REQUEST$id|${requestSerializer.descriptor.serialName}",
                Json.encodeToString(requestSerializer, request),
            )
            val sent = sendFrame(peerId, frame)
            if (sent is BeamResult.Failure) return sent

            return when (val result = withTimeoutOrNull(timeoutMs) { reply.await() }) {
                null -> BeamResult.Failure("El dispositivo no respondió a tiempo")
                is Reply.Err -> BeamResult.Failure(result.message)
                is Reply.Ok -> runCatching { Json.decodeFromString(responseSerializer, result.json) }
                    .fold({ BeamResult.Success(it) }, { BeamResult.Failure("Respuesta ilegible: ${it.message}") })
            }
        } finally {
            watcher.cancel()
            lock.withLock { pending.remove(id) }
        }
    }

    private fun complete(id: String, reply: Reply) {
        lock.withLock { pending[id] }?.complete(reply)
    }

    private fun handleRequest(message: IncomingMessage) {
        val rest = message.type.removePrefix(REQUEST)
        val separator = rest.indexOf('|')
        if (separator <= 0) return
        val id = rest.substring(0, separator)
        val requestType = rest.substring(separator + 1)
        val handler = lock.withLock { handlers[requestType] }
        val peerId = message.peerId

        scope.launch {
            val frame = if (handler == null) {
                errorFrame(id, "El dispositivo no atiende \"$requestType\"")
            } else {
                runCatching { handler(peerId, message.payloadAsString()) }.fold(
                    onSuccess = { BeamFrame.app("$RESPONSE$id", it) },
                    onFailure = {
                        Log.e("RPC $requestType de ${peerId.take(8)} falló: ${it.message}")
                        errorFrame(id, it.message ?: "Error ejecutando la petición")
                    },
                )
            }
            sendFrame(peerId, frame)
        }
    }

    private fun errorFrame(id: String, reason: String) =
        BeamFrame.app("$ERROR$id", Json.encodeToString(String.serializer(), reason))

    private companion object {
        const val REQUEST = "rpc.req|"
        const val RESPONSE = "rpc.res|"
        const val ERROR = "rpc.err|"
    }
}

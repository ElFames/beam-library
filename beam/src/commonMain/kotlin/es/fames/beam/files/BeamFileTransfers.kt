package es.fames.beam.files

import es.fames.beam.core.BeamIO
import es.fames.beam.connection.BeamFrame
import es.fames.beam.connection.IncomingMessage
import es.fames.beam.core.BeamLock
import es.fames.beam.core.Log
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Envío y recepción de archivos por trozos, de disco a disco (ver docs/BEAM.md §10.2). Memoria
 * constante: como mucho un trozo ([CHUNK_SIZE]) por transferencia en cada lado.
 *
 * Recibir: lo llama un colector propio de cada `BeamApplication` con cada mensaje entrante, en
 * orden (el mismo socket garantiza que `file_begin`, los trozos y `file_end` llegan en orden).
 */
internal class BeamFileTransfers(
    private val filesDirectory: () -> String?,
    private val sendFrame: suspend (peerId: String, frame: ByteArray) -> BeamResult<Unit>,
) {
    private class Incoming(
        val peerId: String,
        val begin: FileBegin,
        val partPath: String,
        val finalPath: String,
        val writer: BeamFileWriter,
        var received: Long = 0,
    )

    private val lock = BeamLock()
    private val incoming = mutableMapOf<String, Incoming>()

    // Los últimos recibidos, para quien pregunte por uno que ya llegó (awaitIncomingFile).
    private val completed = LinkedHashMap<String, ReceivedBeamFile>()

    private val _received = MutableSharedFlow<ReceivedBeamFile>(extraBufferCapacity = 64)
    val received: SharedFlow<ReceivedBeamFile> = _received.asSharedFlow()

    // ---------------------------------------------------------------------
    // Enviar
    // ---------------------------------------------------------------------

    @OptIn(ExperimentalUuidApi::class)
    suspend fun send(
        peerId: String,
        source: BeamFileSource,
        description: String,
        onProgress: ((Float) -> Unit)?,
    ): BeamResult<String> = withContext(BeamIO) {
        val transferId = Uuid.random().toString()
        val size = source.size
        val begin = FileBegin(transferId, source.name, source.mimeType, size, description)
        sendFrame(peerId, json(FileBegin.serializer(), begin)).let { if (it is BeamResult.Failure) return@withContext it }

        val reader = try {
            source.openReader()
        } catch (e: Exception) {
            abort(peerId, transferId, "No se pudo abrir el archivo: ${e.message}")
            return@withContext BeamResult.Failure("No se pudo abrir ${source.name}: ${e.message}")
        }
        val type = FILE_CHUNK_TYPE + transferId
        val buffer = ByteArray(CHUNK_SIZE)
        var sent = 0L
        try {
            while (true) {
                val n = reader.read(buffer)
                if (n <= 0) break
                val result = sendFrame(peerId, BeamFrame.appBinary(type, buffer, 0, n))
                if (result is BeamResult.Failure) return@withContext result
                sent += n
                if (size > 0) onProgress?.invoke((sent.toFloat() / size).coerceAtMost(1f))
            }
        } catch (e: CancellationException) {
            abort(peerId, transferId, "Cancelado")
            throw e
        } catch (e: Exception) {
            abort(peerId, transferId, "Error leyendo el archivo: ${e.message}")
            return@withContext BeamResult.Failure("Error leyendo ${source.name}: ${e.message}")
        } finally {
            reader.close()
        }
        val end = sendFrame(peerId, json(FileEnd.serializer(), FileEnd(transferId)))
        if (end is BeamResult.Failure) return@withContext end
        onProgress?.invoke(1f)
        BeamResult.Success(transferId)
    }

    private suspend fun abort(peerId: String, transferId: String, reason: String) {
        runCatching { sendFrame(peerId, json(FileAbort.serializer(), FileAbort(transferId, reason))) }
    }

    // ---------------------------------------------------------------------
    // Recibir
    // ---------------------------------------------------------------------

    /** Devuelve true si el mensaje era de una transferencia. */
    suspend fun dispatch(message: IncomingMessage): Boolean {
        val type = message.type
        when {
            type.startsWith(FILE_CHUNK_TYPE) -> withContext(BeamIO) { onChunk(message, type.removePrefix(FILE_CHUNK_TYPE)) }
            type == BEGIN -> decode(message, FileBegin.serializer())?.let { withContext(BeamIO) { onBegin(message.peerId, it) } }
            type == END -> decode(message, FileEnd.serializer())?.let { withContext(BeamIO) { onEnd(message.peerId, it.transferId) } }
            type == ABORT -> decode(message, FileAbort.serializer())?.let {
                Log.i("Transferencia ${it.transferId.take(8)} cancelada por el otro lado: ${it.reason}")
                discard(it.transferId)
            }
            else -> return false
        }
        return true
    }

    /** Lo que estuviera llegando de [peerId] ya no va a terminar: se borra. */
    fun peerGone(peerId: String) {
        val gone = lock.withLock { incoming.values.filter { it.peerId == peerId }.map { it.begin.transferId } }
        gone.forEach { discard(it) }
    }

    suspend fun await(transferId: String, timeoutMs: Long): ReceivedBeamFile? = withTimeoutOrNull(timeoutMs) {
        coroutineScope {
            // Primero suscrito y luego se mira si ya estaba: al revés, si termina justo entre las
            // dos cosas, el aviso se pierde y se espera hasta el timeout.
            val arriving = async(start = CoroutineStart.UNDISPATCHED) { received.first { it.transferId == transferId } }
            val already = lock.withLock { completed[transferId] }
            if (already != null) {
                arriving.cancel()
                already
            } else {
                arriving.await()
            }
        }
    }

    private fun onBegin(peerId: String, begin: FileBegin) {
        val base = filesDirectory()
        if (base == null) {
            Log.e("Llega \"${begin.name}\" pero esta app no tiene carpeta para archivos (BeamStorage.filesDirectory): se ignora")
            return
        }
        val dir = "$base/received"
        BeamFs.mkdirs(dir)
        val finalPath = uniquePath(dir, safeName(begin.name))
        val partPath = "$finalPath.part"
        val writer = try {
            BeamFs.openWrite(partPath)
        } catch (e: Exception) {
            Log.e("No se pudo crear $partPath: ${e.message}")
            return
        }
        lock.withLock { incoming[begin.transferId] = Incoming(peerId, begin, partPath, finalPath, writer) }
    }

    private fun onChunk(message: IncomingMessage, transferId: String) {
        val transfer = lock.withLock { incoming[transferId] } ?: return
        if (transfer.peerId != message.peerId) return
        try {
            transfer.writer.write(message.frame, message.payloadOffset, message.payloadSize)
            transfer.received += message.payloadSize
        } catch (e: Exception) {
            Log.e("Error escribiendo \"${transfer.begin.name}\": ${e.message}")
            discard(transferId)
            return
        }
        if (transfer.begin.size >= 0 && transfer.received > transfer.begin.size) {
            Log.e("\"${transfer.begin.name}\" trae más bytes de los anunciados: se descarta")
            discard(transferId)
        }
    }

    private suspend fun onEnd(peerId: String, transferId: String) {
        val transfer = lock.withLock { incoming.remove(transferId) } ?: return
        if (transfer.peerId != peerId) return
        runCatching { transfer.writer.close() }
        val begin = transfer.begin
        if (begin.size >= 0 && transfer.received != begin.size) {
            Log.e("\"${begin.name}\" incompleto (${transfer.received} de ${begin.size} bytes): se descarta")
            BeamFs.delete(transfer.partPath)
            return
        }
        if (!BeamFs.rename(transfer.partPath, transfer.finalPath)) {
            Log.e("No se pudo dejar \"${begin.name}\" en ${transfer.finalPath}")
            BeamFs.delete(transfer.partPath)
            return
        }
        val file = ReceivedBeamFile(
            transferId, peerId, begin.name, begin.mimeType, transfer.received, begin.description, transfer.finalPath,
        )
        lock.withLock {
            completed[transferId] = file
            if (completed.size > 100) completed.remove(completed.keys.first())
        }
        _received.emit(file)
    }

    private fun discard(transferId: String) {
        val transfer = lock.withLock { incoming.remove(transferId) } ?: return
        runCatching { transfer.writer.close() }
        BeamFs.delete(transfer.partPath)
    }

    private fun <T> decode(message: IncomingMessage, serializer: kotlinx.serialization.KSerializer<T>): T? =
        runCatching { Json.decodeFromString(serializer, message.payloadAsString()) }.getOrNull()

    private fun <T> json(serializer: kotlinx.serialization.KSerializer<T>, value: T): ByteArray =
        BeamFrame.app(serializer.descriptor.serialName, Json.encodeToString(serializer, value))

    /** Sin rutas dentro del nombre: un nombre malicioso no puede escribir fuera de la carpeta. */
    private fun safeName(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\').trim().trimStart('.').ifEmpty { "archivo" }

    /** "foto.jpg", y si ya existe (o se está recibiendo) "foto (1).jpg", "foto (2).jpg"... */
    private fun uniquePath(dir: String, name: String): String {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        val taken = lock.withLock { incoming.values.map { it.finalPath }.toSet() }
        return generateSequence(0) { it + 1 }
            .map { n -> "$dir/" + if (n == 0) name else "$base ($n)$ext" }
            .first { !BeamFs.exists(it) && !BeamFs.exists("$it.part") && it !in taken }
    }

    companion object {
        const val CHUNK_SIZE = 128 * 1024
        private val BEGIN = FileBegin.serializer().descriptor.serialName
        private val END = FileEnd.serializer().descriptor.serialName
        private val ABORT = FileAbort.serializer().descriptor.serialName
    }
}

package es.fames.beam.files

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Lectura secuencial de un archivo, trozo a trozo (nunca entero en memoria).
 * [read] devuelve cuántos bytes ha dejado en [buffer], o -1 al llegar al final.
 */
interface BeamFileReader {
    fun read(buffer: ByteArray): Int
    fun close()
}

/**
 * Un archivo que se puede enviar con `BeamApplication.sendFile`. Se lee al enviarlo, trozo a
 * trozo: puede ser un archivo en disco ([fromPath]), unos bytes que ya estén en memoria
 * ([fromBytes]) o lo que la app sepa abrir como flujo (p. ej. un `content://` de Android).
 */
interface BeamFileSource {
    val name: String
    val mimeType: String

    /** Tamaño en bytes; -1 si no se sabe (entonces quien recibe no puede comprobarlo). */
    val size: Long

    fun openReader(): BeamFileReader

    companion object {
        fun fromPath(path: String, name: String = path.substringAfterLast('/'), mimeType: String = mimeTypeFor(name)): BeamFileSource =
            object : BeamFileSource {
                override val name = name
                override val mimeType = mimeType
                override val size: Long get() = BeamFs.size(path)
                override fun openReader(): BeamFileReader = BeamFs.openRead(path)
            }

        fun fromBytes(name: String, mimeType: String, bytes: ByteArray): BeamFileSource =
            object : BeamFileSource {
                override val name = name
                override val mimeType = mimeType
                override val size: Long = bytes.size.toLong()
                override fun openReader(): BeamFileReader = object : BeamFileReader {
                    private var position = 0
                    override fun read(buffer: ByteArray): Int {
                        if (position >= bytes.size) return -1
                        val n = minOf(buffer.size, bytes.size - position)
                        bytes.copyInto(buffer, 0, position, position + n)
                        position += n
                        return n
                    }
                    override fun close() = Unit
                }
            }
    }
}

/** Un archivo que ha llegado entero y ya está en disco, en [path]. */
data class ReceivedBeamFile(
    val transferId: String,
    val peerId: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val description: String,
    val path: String,
) {
    /** Sus bytes, para los que sí quepan en memoria (p. ej. una miniatura). null si pasa de [maxBytes]. */
    fun readBytes(maxBytes: Long = 16L * 1024 * 1024): ByteArray? {
        if (size > maxBytes) return null
        val reader = BeamFs.openRead(path)
        try {
            val out = ByteArray(size.toInt())
            var offset = 0
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = reader.read(buffer)
                if (n <= 0) break
                if (offset + n > out.size) return null
                buffer.copyInto(out, offset, 0, n)
                offset += n
            }
            return if (offset == out.size) out else out.copyOf(offset)
        } finally {
            reader.close()
        }
    }
}

/*
 * Mensajes de la transferencia (ver docs/BEAM.md §10.2). El principio y el final van en JSON; los
 * trozos, en binario: `A beam.file_chunk|<transferId>\n<bytes>`.
 */

@Serializable
@SerialName("beam.file_begin")
internal data class FileBegin(
    val transferId: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val description: String = "",
)

@Serializable
@SerialName("beam.file_end")
internal data class FileEnd(val transferId: String)

@Serializable
@SerialName("beam.file_abort")
internal data class FileAbort(val transferId: String, val reason: String)

internal const val FILE_CHUNK_TYPE = "beam.file_chunk|"

/** Lo justo para elegir un tipo por la extensión cuando nadie lo dice. */
fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "heic" -> "image/heic"
    "pdf" -> "application/pdf"
    "apk" -> "application/vnd.android.package-archive"
    "txt", "md", "log" -> "text/plain"
    "json" -> "application/json"
    "zip" -> "application/zip"
    "mp4" -> "video/mp4"
    "mov" -> "video/quicktime"
    "mp3" -> "audio/mpeg"
    "doc" -> "application/msword"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    else -> "application/octet-stream"
}

/** Escritura secuencial a disco (solo la usa quien recibe). */
internal interface BeamFileWriter {
    fun write(bytes: ByteArray, offset: Int, length: Int)
    fun close()
}

/** Acceso a disco por plataforma (java.io en JVM/Android, POSIX + NSFileManager en iOS). */
internal expect object BeamFs {
    fun openRead(path: String): BeamFileReader
    fun openWrite(path: String): BeamFileWriter

    /** -1 si no existe. */
    fun size(path: String): Long
    fun exists(path: String): Boolean
    fun delete(path: String)
    fun rename(from: String, to: String): Boolean
    fun mkdirs(path: String)
}

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package es.fames.beam.files

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite

internal actual object BeamFs {
    actual fun openRead(path: String): BeamFileReader {
        val file = fopen(path, "rb") ?: error("No se pudo abrir $path")
        return object : BeamFileReader {
            override fun read(buffer: ByteArray): Int {
                if (buffer.isEmpty()) return 0
                val n = buffer.usePinned { fread(it.addressOf(0), 1u, buffer.size.convert(), file) }.toInt()
                return if (n <= 0) -1 else n
            }
            override fun close() {
                fclose(file)
            }
        }
    }

    actual fun openWrite(path: String): BeamFileWriter {
        val file = fopen(path, "wb") ?: error("No se pudo crear $path")
        return object : BeamFileWriter {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length == 0) return
                val written = bytes.usePinned { fwrite(it.addressOf(offset), 1u, length.convert(), file) }.toInt()
                if (written != length) error("Escritura incompleta en $path")
            }
            override fun close() {
                fclose(file)
            }
        }
    }

    actual fun size(path: String): Long {
        val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return -1L
        return (attributes[NSFileSize] as? NSNumber)?.longLongValue ?: -1L
    }

    actual fun exists(path: String): Boolean = NSFileManager.defaultManager.fileExistsAtPath(path)

    actual fun delete(path: String) {
        NSFileManager.defaultManager.removeItemAtPath(path, null)
    }

    actual fun rename(from: String, to: String): Boolean =
        NSFileManager.defaultManager.moveItemAtPath(from, toPath = to, error = null)

    actual fun mkdirs(path: String) {
        NSFileManager.defaultManager.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
    }
}

package es.fames.beam.files

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

internal actual object BeamFs {
    actual fun openRead(path: String): BeamFileReader {
        val input = FileInputStream(path)
        return object : BeamFileReader {
            override fun read(buffer: ByteArray): Int = input.read(buffer)
            override fun close() = input.close()
        }
    }

    actual fun openWrite(path: String): BeamFileWriter {
        val output = FileOutputStream(path)
        return object : BeamFileWriter {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = output.write(bytes, offset, length)
            override fun close() = output.close()
        }
    }

    actual fun size(path: String): Long = File(path).let { if (it.isFile) it.length() else -1L }
    actual fun exists(path: String): Boolean = File(path).exists()
    actual fun delete(path: String) {
        File(path).delete()
    }
    actual fun rename(from: String, to: String): Boolean = File(from).renameTo(File(to))
    actual fun mkdirs(path: String) {
        File(path).mkdirs()
    }
}

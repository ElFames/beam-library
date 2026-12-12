package es.fames.beam.storage

import es.fames.beam.core.BeamStorage
import java.io.File
import java.util.Properties

class DesktopBeamStorage(
    baseDir: File = File(System.getProperty("user.home"), ".beam")
) : BeamStorage {

    private val file = File(baseDir, "storage.properties")

    override val filesDirectory: String = baseDir.absolutePath
    private val properties = Properties()

    init {
        baseDir.mkdirs()
        if (file.exists()) {
            file.inputStream().use { properties.load(it) }
        }
    }

    @Synchronized
    override fun readString(key: String): String? = properties.getProperty(key)

    @Synchronized
    override fun writeString(key: String, value: String) {
        properties.setProperty(key, value)
        file.outputStream().use { properties.store(it, null) }
    }
}

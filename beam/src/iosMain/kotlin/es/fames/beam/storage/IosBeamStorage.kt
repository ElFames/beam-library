package es.fames.beam.storage

import es.fames.beam.core.BeamStorage
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask

private fun defaultFilesDirectory(): String? =
    (NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true).firstOrNull() as? String)
        ?.let { "$it/beam" }

class IosBeamStorage(
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
    /** Por defecto `Library/Application Support/beam` de la app (privado, sin copia a iCloud). */
    override val filesDirectory: String? = defaultFilesDirectory(),
) : BeamStorage {
    companion object {
        /**
         * Para compartir la identidad de Beam con una extensión de la app (la de emitir la
         * pantalla): guarda en los `NSUserDefaults` del App Group [appGroup] en vez de en los de
         * la app. La primera vez copia lo que hubiera en los de la app, para no perder la
         * identidad ni los vinculados.
         */
        fun shared(appGroup: String): IosBeamStorage {
            val group = NSUserDefaults(suiteName = appGroup)
            if (group.stringForKey(IDENTITY_KEY) == null) {
                NSUserDefaults.standardUserDefaults.dictionaryRepresentation().forEach { (key, value) ->
                    if ((key as? String)?.startsWith("beam.") == true) group.setObject(value, forKey = key)
                }
            }
            return IosBeamStorage(group)
        }
    }

    override fun readString(key: String): String? = defaults.stringForKey(key)

    override fun writeString(key: String, value: String) {
        defaults.setObject(value, forKey = key)
    }
}


private const val IDENTITY_KEY = "beam.identity.private"

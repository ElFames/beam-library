package es.fames.beam.storage

import android.content.Context
import es.fames.beam.core.BeamStorage

class AndroidBeamStorage(context: Context) : BeamStorage {

    /** `files/beam` de la app: privado, no hace falta ningún permiso. */
    override val filesDirectory: String = java.io.File(context.applicationContext.filesDir, "beam").absolutePath

    private val prefs = context.applicationContext
        .getSharedPreferences("beam_storage", Context.MODE_PRIVATE)

    override fun readString(key: String): String? = prefs.getString(key, null)

    override fun writeString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

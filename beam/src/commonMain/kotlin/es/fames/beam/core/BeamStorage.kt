package es.fames.beam.core

/**
 * Persistencia simple clave-valor que cada plataforma implementa sobre su
 * propio almacenamiento privado (filesDir en Android, carpeta de usuario en Desktop).
 * Beam nunca decide dónde vive el fichero: eso lo aporta quien inicializa el SDK.
 */
interface BeamStorage {
    fun readString(key: String): String?
    fun writeString(key: String, value: String)

    /**
     * Carpeta privada de la app donde Beam deja lo que recibe (los archivos van a `received/`
     * dentro). null = esta app no recibe archivos: se rechazan.
     */
    val filesDirectory: String? get() = null
}

package es.fames.beam.connection

/**
 * Formato del texto en claro de cada frame cifrado (ver docs/BEAM.md §10). El primer byte dice
 * qué es, para que el receptor no tenga que decodificar ni parsear el frame entero a ciegas:
 *
 * - `C<json de ControlMessage>`: protocolo de Beam, lo gestiona la capa de conexión.
 * - `A<type>\n<json del payload>`: mensaje de aplicación; `type` es `serializer.descriptor.serialName`.
 *
 * Va dentro del cifrado (no como cabecera en claro), así que AES-GCM también autentica el tipo.
 */
internal object BeamFrame {
    private const val CONTROL = 'C'
    private const val APP = 'A'
    private const val TYPE_SEPARATOR = '\n'

    fun control(json: String): ByteArray = (CONTROL + json).encodeToByteArray()

    fun app(type: String, json: String): ByteArray {
        require(TYPE_SEPARATOR !in type) { "El type no puede contener saltos de línea: $type" }
        return buildString(1 + type.length + 1 + json.length) {
            append(APP)
            append(type)
            append(TYPE_SEPARATOR)
            append(json)
        }.encodeToByteArray()
    }

    /** Trama de aplicación con payload binario (p. ej. un trozo de archivo): sin JSON ni base64. */
    fun appBinary(type: String, data: ByteArray, offset: Int, length: Int): ByteArray {
        require(TYPE_SEPARATOR !in type) { "El type no puede contener saltos de línea: $type" }
        val header = (APP + type + TYPE_SEPARATOR).encodeToByteArray()
        val frame = ByteArray(header.size + length)
        header.copyInto(frame)
        data.copyInto(frame, header.size, offset, offset + length)
        return frame
    }

    sealed class Parsed {
        class Control(val json: String) : Parsed()
        class App(val type: String, val payloadOffset: Int) : Parsed()
    }

    /** null si el frame no sigue este formato (peer con una versión antigua del protocolo). */
    fun parse(frame: ByteArray): Parsed? {
        if (frame.isEmpty()) return null
        return when (frame[0].toInt().toChar()) {
            CONTROL -> Parsed.Control(frame.decodeToString(1, frame.size))
            APP -> {
                var separator = 1
                while (separator < frame.size && frame[separator] != TYPE_SEPARATOR.code.toByte()) separator++
                if (separator == frame.size) return null
                Parsed.App(frame.decodeToString(1, separator), payloadOffset = separator + 1)
            }
            else -> null
        }
    }
}

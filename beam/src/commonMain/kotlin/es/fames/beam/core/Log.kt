package es.fames.beam.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

object Log {
    private const val MAX_LINES = 500

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs = _logs.asStateFlow()

    fun i(message: String) {
       log(tag = "INFO", message = message)
    }

    fun e(message: String) {
        log(tag = "ERROR", message = message)
    }

    @OptIn(ExperimentalTime::class)
    private fun log(tag: String, message: String) {
        val now = Clock.System.now().toString().replace("Z", "").replace("T", " ")
        // También a stdout: en iOS es lo único que se ve desde fuera de la app (consola de Xcode o
        // `devicectl ... --console`); en Android/Desktop, logcat y la terminal.
        println("Beam [$tag] $message")
        // Acotado: la app puede estar abierta horas.
        _logs.update { (it + "[$tag] - $now - $message").takeLast(MAX_LINES) }
    }

}
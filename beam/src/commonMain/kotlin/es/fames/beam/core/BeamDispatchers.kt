package es.fames.beam.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

/**
 * Hilos para la E/S bloqueante de Beam (sockets y archivos). Cada sesión abierta ocupa uno
 * mientras espera datos (y otro su socket BULK), así que con muchos dispositivos conectados a la
 * vez `Dispatchers.IO` (64 hilos como mucho) se agotaba y las conexiones nuevas se quedaban
 * esperando para siempre. Esta vista de `Dispatchers.IO` crece aparte, sin ese tope.
 */
internal val BeamIO: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1024)

package es.fames.beam

import es.fames.beam.shutdown
import es.fames.beam.startNetwork
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class Sum(val a: Int, val b: Int)

@Serializable
private data class SumResult(val value: Int)

@Serializable
private data class Unserved(val x: Int)

class BeamRpcTest {

    @Test
    fun `peticion y respuesta en los dos sentidos`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(21000, listOf("PC"))
        val desktop = desktops.single()
        try {
            desktop.beam.serve(Sum.serializer(), SumResult.serializer()) { _, req -> SumResult(req.a + req.b) }
            mobile.beam.serve(Sum.serializer(), SumResult.serializer()) { _, req -> SumResult(req.a * req.b) }

            val fromMobile = mobile.beam.request(desktop.beam.deviceId, Sum(2, 3), Sum.serializer(), SumResult.serializer())
            val fromDesktop = desktop.beam.request(mobile.beam.deviceId, Sum(2, 3), Sum.serializer(), SumResult.serializer())

            assertEquals(BeamResult.Success(SumResult(5)), fromMobile)
            assertEquals(BeamResult.Success(SumResult(6)), fromDesktop)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `muchas peticiones a la vez no se cruzan`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(21020, listOf("PC"))
        val desktop = desktops.single()
        try {
            desktop.beam.serve(Sum.serializer(), SumResult.serializer()) { _, req ->
                delay((20 - req.a).toLong() * 5) // las primeras tardan más: llegan desordenadas
                SumResult(req.a + req.b)
            }
            val results = coroutineScope {
                (0 until 20).map { i ->
                    async { mobile.beam.request(desktop.beam.deviceId, Sum(i, 100), Sum.serializer(), SumResult.serializer()) }
                }.map { it.await() }
            }

            assertEquals((0 until 20).map { BeamResult.Success(SumResult(it + 100)) }, results)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `sin manejador o con error falla en el acto y no al timeout`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(21040, listOf("PC"))
        val desktop = desktops.single()
        try {
            desktop.beam.serve(Sum.serializer(), SumResult.serializer()) { _, _ -> error("se rompió") }

            val start = System.currentTimeMillis()
            val unserved = mobile.beam.request(desktop.beam.deviceId, Unserved(1), Unserved.serializer(), Unserved.serializer(), timeoutMs = 20_000)
            val failing = mobile.beam.request(desktop.beam.deviceId, Sum(1, 1), Sum.serializer(), SumResult.serializer(), timeoutMs = 20_000)

            assertIs<BeamResult.Failure>(unserved)
            assertTrue("no atiende" in unserved.message, unserved.message)
            assertIs<BeamResult.Failure>(failing)
            assertTrue("se rompió" in failing.message, failing.message)
            assertTrue(System.currentTimeMillis() - start < 5_000)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `timeout si el otro lado tarda demasiado`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(21060, listOf("PC"))
        val desktop = desktops.single()
        try {
            desktop.beam.serve(Sum.serializer(), SumResult.serializer()) { _, req -> delay(5_000); SumResult(req.a) }
            val result = mobile.beam.request(desktop.beam.deviceId, Sum(1, 1), Sum.serializer(), SumResult.serializer(), timeoutMs = 300)
            assertIs<BeamResult.Failure>(result)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }
}

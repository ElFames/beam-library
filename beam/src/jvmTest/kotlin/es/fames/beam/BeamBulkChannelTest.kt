package es.fames.beam

import es.fames.beam.shutdown
import es.fames.beam.startNetwork
import es.fames.beam.files.BeamFileSource
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** El segundo socket (BULK) para lo pesado: docs/BEAM.md §2.1. */
class BeamBulkChannelTest {

    @Test
    fun `los archivos van por el socket BULK, en los dos sentidos, y la sesion principal sigue sola`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(25000, listOf("PC"))
        val desktop = desktops.single()
        try {
            assertEquals(false to 0, mobile.mesh.bulkStatus(desktop.beam.deviceId), "Sin nada pesado, no se abre")

            val file = BeamFileSource.fromBytes("a.bin", "application/octet-stream", Random(3).nextBytes(400_000))
            val sent = mobile.beam.sendFile(desktop.beam.deviceId, file)
            assertIs<BeamResult.Success<String>>(sent)
            assertTrue(desktop.beam.awaitIncomingFile(sent.data, 10_000) != null)

            assertEquals(true, mobile.mesh.bulkStatus(desktop.beam.deviceId).first, "El móvil abrió su BULK")
            assertEquals(1, desktop.mesh.bulkStatus(mobile.beam.deviceId).second, "El PC lo aceptó")
            assertEquals(listOf(desktop.beam.deviceId), mobile.beam.connectedPeers.value, "Un BULK no es otra sesión")

            // Y al revés: el PC abre el suyo.
            val back = desktop.beam.sendFile(mobile.beam.deviceId, file)
            assertIs<BeamResult.Success<String>>(back)
            assertTrue(mobile.beam.awaitIncomingFile(back.data, 10_000) != null)
            assertEquals(true, desktop.mesh.bulkStatus(mobile.beam.deviceId).first)
            assertEquals(1, mobile.mesh.bulkStatus(desktop.beam.deviceId).second)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `si se cae la sesion se cierran sus sockets BULK y al volver se abren otros`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(25020, listOf("PC"))
        val desktop = desktops.single()
        try {
            val file = BeamFileSource.fromBytes("a.bin", "application/octet-stream", ByteArray(10))
            val first = mobile.beam.sendFile(desktop.beam.deviceId, file) as BeamResult.Success
            desktop.beam.awaitIncomingFile(first.data, 10_000)
            assertEquals(1, desktop.mesh.bulkStatus(mobile.beam.deviceId).second)

            // Se reconecta: la sesión nueva sustituye a la vieja y se lleva sus BULK.
            val reconnect = mobile.beam.connectTo("127.0.0.1", desktop.tcpPort)
            assertIs<BeamResult.Success<Unit>>(reconnect)
            withTimeout(5_000) { while (desktop.mesh.bulkStatus(mobile.beam.deviceId).second != 0) delay(20) }
            assertEquals(false, mobile.mesh.bulkStatus(desktop.beam.deviceId).first)

            val second = mobile.beam.sendFile(desktop.beam.deviceId, file) as BeamResult.Success
            assertTrue(desktop.beam.awaitIncomingFile(second.data, 10_000) != null)
            assertEquals(1, desktop.mesh.bulkStatus(mobile.beam.deviceId).second)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }
}

/**
 * Lo que hace la extensión de iOS al emitir la pantalla: un socket BULK abierto por otro proceso
 * del mismo dispositivo (misma identidad) cuando la sesión de la app ya se ha caído.
 */
class BeamOrphanBulkTest {

    @Test
    fun `un BULK de un dispositivo vinculado se acepta aunque su sesion se haya caido, y se puede cortar`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(25040, listOf("PC"))
        val desktop = desktops.single()
        try {
            val mobileId = mobile.beam.deviceId
            mobile.beam.disconnect(desktop.beam.deviceId)
            withTimeout(5_000) { while (desktop.beam.connectedPeers.value.isNotEmpty()) delay(20) }

            val socket = java.net.Socket("127.0.0.1", desktop.tcpPort)
            val n = mobile.mesh.negotiate(socket, isInitiator = true, purpose = es.fames.beam.sdk.models.PURPOSE_BULK)
            assertIs<es.fames.beam.connection.MeshBeamConnection.Negotiation.Ok>(n)

            val arriving = async(start = CoroutineStart.UNDISPATCHED) {
                desktop.beam.incomingRaw.first { it.type == "screen.frame|s1" }
            }
            val jpeg = byteArrayOf(1, 2, 3)
            es.fames.beam.core.BeamProtocol.sendRaw(socket.getOutputStream(), es.fames.beam.connection.BeamFrame.appBinary("screen.frame|s1", jpeg, 0, 3), n.channel)
            val message = withTimeout(5_000) { arriving.await() }
            assertEquals(mobileId, message.peerId)
            assertTrue(desktop.beam.connectedPeers.value.isEmpty(), "Un BULK suelto no es una sesión")

            // Al dejar de mirar el PC lo corta: a quien emite le falla la escritura.
            desktop.beam.closeIncomingBulk(mobileId)
            val failed = withTimeout(5_000) {
                var error: Exception? = null
                while (error == null) {
                    try {
                        es.fames.beam.core.BeamProtocol.sendRaw(socket.getOutputStream(), es.fames.beam.connection.BeamFrame.appBinary("screen.frame|s1", jpeg, 0, 3), n.channel)
                        delay(50)
                    } catch (e: Exception) { error = e }
                }
                error
            }
            assertTrue(failed != null)
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `un BULK de alguien no vinculado se rechaza`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(25060, listOf("PC"))
        val desktop = desktops.single()
        val stranger = es.fames.beam.loopbackDevice(25070, 25170)
        try {
            stranger.beam.start("Otro", es.fames.beam.core.PeerRole.HUB, "movil")
            val socket = java.net.Socket("127.0.0.1", desktop.tcpPort)
            stranger.mesh.negotiate(socket, isInitiator = true, purpose = es.fames.beam.sdk.models.PURPOSE_BULK)
            withTimeout(5_000) {
                while (true) {
                    if (socket.getInputStream().read() == -1) break // el PC lo ha cerrado
                }
            }
        } finally {
            stranger.shutdown(); mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }
}

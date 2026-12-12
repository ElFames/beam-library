package es.fames.beam

import es.fames.beam.MemoryStorage
import es.fames.beam.TestDevice
import es.fames.beam.shutdown
import es.fames.beam.startNetwork
import es.fames.beam.files.BeamFileSource
import es.fames.beam.files.ReceivedBeamFile
import es.fames.beam.sdk.models.BeamResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Ping(val n: Int)

private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Un archivo de [megabytes] MB con contenido aleatorio, escrito por bloques (sin tenerlo en memoria). */
private fun bigFile(megabytes: Int): File {
    val file = Files.createTempFile("beam-big", ".bin").toFile()
    val block = Random(42).nextBytes(1 shl 20)
    file.outputStream().use { out -> repeat(megabytes) { i -> block[0] = i.toByte(); out.write(block) } }
    return file
}

private fun receivedDir(device: TestDevice) = File(device.storage.filesDirectory!!, "received")

class BeamFileTransferTest {

    @Test
    fun `un archivo de 100 MB llega identico con 128 MB de heap`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(24000, listOf("PC"))
        val desktop = desktops.single()
        val source = bigFile(100)
        try {
            val arrived = async(start = CoroutineStart.UNDISPATCHED) { desktop.beam.incomingFiles.first() }
            var lastProgress = 0f
            val sent = withTimeout(120_000) {
                mobile.beam.sendFile(desktop.beam.deviceId, BeamFileSource.fromPath(source.path)) { lastProgress = it }
            }
            assertIs<BeamResult.Success<String>>(sent)
            val file = withTimeout(30_000) { arrived.await() }

            assertEquals(sent.data, file.transferId)
            assertEquals(source.length(), file.size)
            assertEquals(source.name, file.name)
            assertEquals(sha256(source), sha256(File(file.path)))
            assertEquals(1f, lastProgress)
            assertTrue(File(file.path).parentFile.listFiles().orEmpty().none { it.name.endsWith(".part") })
        } finally {
            source.delete()
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `mientras va un archivo grande otros mensajes no esperan a que termine`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(24020, listOf("PC"))
        val desktop = desktops.single()
        // Por loopback un archivo vuela: se lee despacio (como una red lenta) para que dure ~3 s.
        val slow = object : BeamFileSource {
            override val name = "lento.bin"
            override val mimeType = "application/octet-stream"
            override val size = 100L * 128 * 1024
            override fun openReader() = object : es.fames.beam.files.BeamFileReader {
                var chunks = 0
                override fun read(buffer: ByteArray): Int {
                    if (chunks == 100) return -1
                    Thread.sleep(30)
                    chunks++
                    return 128 * 1024
                }
                override fun close() = Unit
            }
        }
        val source = File.createTempFile("unused", ".bin")
        try {
            desktop.beam.serve(Ping.serializer(), Ping.serializer()) { _, ping -> Ping(ping.n + 1) }
            val transfer = async { mobile.beam.sendFile(desktop.beam.deviceId, slow) }
            delay(500) // que el archivo ya esté en marcha

            val started = System.currentTimeMillis()
            val reply = mobile.beam.request(desktop.beam.deviceId, Ping(1), Ping.serializer(), Ping.serializer(), timeoutMs = 30_000)
            val pingMs = System.currentTimeMillis() - started
            val stillSending = transfer.isActive

            assertEquals(BeamResult.Success(Ping(2)), reply)
            assertIs<BeamResult.Success<String>>(withTimeout(120_000) { transfer.await() })
            assertTrue(stillSending, "El archivo terminó antes de la prueba: no demuestra nada (ping ${pingMs}ms)")
            assertTrue(pingMs < 500, "El ping esperó al archivo: ${pingMs}ms")
        } finally {
            source.delete()
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `si se corta a medias no queda nada a medio escribir`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(24040, listOf("PC"))
        val desktop = desktops.single()
        val source = bigFile(80)
        try {
            val transfer = async { mobile.beam.sendFile(desktop.beam.deviceId, BeamFileSource.fromPath(source.path)) }
            val dir = receivedDir(desktop)
            withTimeout(10_000) { while (dir.listFiles().orEmpty().none { it.name.endsWith(".part") }) delay(20) }
            mobile.beam.shutdown()

            assertIs<BeamResult.Failure>(withTimeout(30_000) { transfer.await() })
            withTimeout(10_000) { while (dir.listFiles().orEmpty().isNotEmpty()) delay(50) }
        } finally {
            source.delete()
            desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `desde bytes, esperando por id, y un nombre con ruta no sale de la carpeta`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(24060, listOf("PC"))
        val desktop = desktops.single()
        try {
            val bytes = Random(1).nextBytes(300_000)
            val sent = mobile.beam.sendFile(desktop.beam.deviceId, BeamFileSource.fromBytes("../../evil.txt", "text/plain", bytes), "una prueba")
            val id = (sent as BeamResult.Success).data

            val file: ReceivedBeamFile = assertNotNull(desktop.beam.awaitIncomingFile(id, 10_000))
            assertEquals("una prueba", file.description)
            assertEquals(receivedDir(desktop).canonicalPath, File(file.path).parentFile.canonicalPath)
            assertTrue(bytes.contentEquals(file.readBytes()))
            // Ya llegado: se devuelve al momento.
            assertEquals(file, desktop.beam.awaitIncomingFile(id, 10))
            assertNull(desktop.beam.awaitIncomingFile("no-existe", 100))
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }

    @Test
    fun `dos archivos con el mismo nombre no se pisan`() = runBlocking<Unit> {
        val (mobile, desktops) = startNetwork(24080, listOf("PC"))
        val desktop = desktops.single()
        try {
            val a = (mobile.beam.sendFile(desktop.beam.deviceId, BeamFileSource.fromBytes("foto.jpg", "image/jpeg", byteArrayOf(1))) as BeamResult.Success).data
            val b = (mobile.beam.sendFile(desktop.beam.deviceId, BeamFileSource.fromBytes("foto.jpg", "image/jpeg", byteArrayOf(2))) as BeamResult.Success).data
            val first = assertNotNull(desktop.beam.awaitIncomingFile(a, 10_000))
            val second = assertNotNull(desktop.beam.awaitIncomingFile(b, 10_000))
            assertEquals(setOf("foto.jpg", "foto (1).jpg"), setOf(File(first.path).name, File(second.path).name))
        } finally {
            mobile.shutdown(); desktops.forEach { it.shutdown() }
        }
    }
}

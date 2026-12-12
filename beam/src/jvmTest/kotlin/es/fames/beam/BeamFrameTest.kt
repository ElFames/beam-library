package es.fames.beam

import es.fames.beam.connection.BeamFrame
import es.fames.beam.core.SecureChannel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class BeamFrameTest {

    @Test
    fun appFrameKeepsTypeAndPayload() {
        val frame = BeamFrame.app("es.fames.Foo", """{"text":"hola\nadiós"}""")
        val parsed = assertIs<BeamFrame.Parsed.App>(BeamFrame.parse(frame))
        assertEquals("es.fames.Foo", parsed.type)
        assertEquals("""{"text":"hola\nadiós"}""", frame.decodeToString(parsed.payloadOffset, frame.size))
    }

    @Test
    fun controlFrameKeepsJson() {
        val parsed = assertIs<BeamFrame.Parsed.Control>(BeamFrame.parse(BeamFrame.control("""{"type":"x"}""")))
        assertEquals("""{"type":"x"}""", parsed.json)
    }

    @Test
    fun unknownOrMalformedFramesAreRejected() {
        assertNull(BeamFrame.parse(ByteArray(0)))
        assertNull(BeamFrame.parse("""{"type":"legacy"}""".encodeToByteArray()))
        assertNull(BeamFrame.parse("Asin-separador".encodeToByteArray()))
    }

    @Test
    fun secureChannelRoundTripAndTamperDetection() {
        val channel = SecureChannel(Random.nextBytes(32))
        val plaintext = Random.nextBytes(3 * 1024 * 1024 + 7)
        val encrypted = channel.encrypt(plaintext)
        assertContentEquals(plaintext, channel.decrypt(encrypted))

        val tampered = encrypted.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertFailsWith<Exception> { channel.decrypt(tampered) }
    }
}

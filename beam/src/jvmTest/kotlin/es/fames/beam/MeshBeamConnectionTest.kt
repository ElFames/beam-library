package es.fames.beam

import es.fames.beam.connection.MeshBeamConnection
import es.fames.beam.core.BeamStorage
import es.fames.beam.core.PeerRole
import es.fames.beam.sdk.BeamApplication
import es.fames.beam.sdk.models.BeamResult
import es.fames.beam.sdk.models.MediaMessage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class TypeA(val value: String)

@Serializable
private data class TypeB(val value: String)

private class InMemoryStorage : BeamStorage {
    private val map = mutableMapOf<String, String>()
    override fun readString(key: String): String? = map[key]
    override fun writeString(key: String, value: String) { map[key] = value }
}

/**
 * Prueba de extremo a extremo dentro de un mismo proceso JVM: dos "dispositivos"
 * (identidad, historial y transporte totalmente independientes) se conectan por
 * loopback, pasan por el handshake con firma+ECDH, se emparejan con el flujo de
 * código de Desktop (como haría Android leyendo el código en la pantalla de
 * Desktop) y se mandan una imagen de verdad. Sirve para verificar el diseño sin
 * depender de dos dispositivos físicos ni de que el broadcast UDP funcione en
 * este entorno.
 */
class MeshBeamConnectionTest {

    @Test
    fun `dos peers se emparejan por codigo y se pasan una imagen byte a byte`() = runBlocking {
        val desktop = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18881, requestedTcpPort = 19991))
        val android = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18882, requestedTcpPort = 19992))

        try {
            desktop.start("DeviceDesktop", PeerRole.NODE, "pc")
            android.start("DeviceAndroid", PeerRole.HUB, "movil")

            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            val pairResult = android.pairWithCode("127.0.0.1", 19991, code)
            assertTrue(pairResult is BeamResult.Success, "Emparejamiento falló: $pairResult")

            withTimeout(10_000) {
                desktop.connectedPeers.first { it.isNotEmpty() }
                android.connectedPeers.first { it.isNotEmpty() }
            }
            assertEquals(listOf(android.deviceId), desktop.connectedPeers.value)
            assertEquals(listOf(desktop.deviceId), android.connectedPeers.value)

            val originalBytes = ByteArray(200_000) { (it % 256).toByte() } // simula una foto pequeña
            val sent = MediaMessage(
                id = "media-1",
                name = "valencia.jpg",
                description = "Foto de prueba",
                mimeType = "image/jpeg",
                bytes = originalBytes
            )

            // Suscrito ANTES de enviar: observeIncoming no guarda nada para quien llega tarde (BEAM.md §10).
            val arriving = async(start = CoroutineStart.UNDISPATCHED) {
                android.observeIncoming(MediaMessage.serializer()).first().second
            }
            var lastProgress = 0f
            val sendResult = desktop.send(android.deviceId, sent, MediaMessage.serializer()) { progress ->
                lastProgress = progress
            }
            assertTrue(sendResult is BeamResult.Success, "Envío falló: $sendResult")
            assertEquals(1f, lastProgress, "El progreso debería terminar en 100%")

            val received = withTimeout(10_000) { arriving.await() }

            assertEquals(sent.id, received.id)
            assertEquals(sent.name, received.name)
            assertEquals(sent.description, received.description)
            assertEquals(sent.mimeType, received.mimeType)
            assertTrue(originalBytes.contentEquals(received.bytes), "Los bytes recibidos no coinciden con los enviados")
        } finally {
            desktop.shutdown()
            android.shutdown()
            delay(200) // deja que los sockets se cierren limpiamente antes de terminar
        }
    }

    @Test
    fun `un archivo binario grande que no es imagen llega intacto`() = runBlocking {
        val desktop = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18891, requestedTcpPort = 19993))
        val android = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18892, requestedTcpPort = 19994))

        try {
            desktop.start("DeviceDesktop", PeerRole.NODE, "pc")
            android.start("DeviceAndroid", PeerRole.HUB, "movil")
            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            assertTrue(android.pairWithCode("127.0.0.1", 19993, code) is BeamResult.Success)
            withTimeout(10_000) { desktop.connectedPeers.first { it.isNotEmpty() } }

            val originalBytes = Random(42).nextBytes(8 * 1024 * 1024) // p. ej. un PDF o un APK pequeño
            val sent = MediaMessage("media-2", "informe.pdf", "", "application/pdf", originalBytes)

            // Suscrito antes de enviar: observeIncoming no guarda nada para quien llega tarde.
            val received = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(30_000) { android.observeIncoming(MediaMessage.serializer()).first().second }
            }
            assertTrue(desktop.send(android.deviceId, sent, MediaMessage.serializer()) is BeamResult.Success)

            val got = received.await()
            assertEquals("informe.pdf", got.name)
            assertEquals("application/pdf", got.mimeType)
            assertTrue(originalBytes.contentEquals(got.bytes), "Los bytes recibidos no coinciden con los enviados")
        } finally {
            desktop.shutdown()
            android.shutdown()
            delay(200)
        }
    }

    @Test
    fun `N a N - un movil vincula dos PCs, siguen los dos activos y habla con los dos`() = runBlocking {
        val desktopA = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18883, requestedTcpPort = 19993))
        val desktopB = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18884, requestedTcpPort = 19994))
        val android = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18885, requestedTcpPort = 19995))

        try {
            desktopA.start("DeviceDesktopA", PeerRole.NODE, "pc")
            desktopB.start("DeviceDesktopB", PeerRole.NODE, "pc")
            android.start("DeviceAndroid", PeerRole.HUB, "movil")

            val codeA = withTimeout(5_000) { desktopA.pairingCode.filterNotNull().first() }
            assertTrue(android.pairWithCode("127.0.0.1", 19993, codeA) is BeamResult.Success)
            val codeB = withTimeout(5_000) { desktopB.pairingCode.filterNotNull().first() }
            assertTrue(android.pairWithCode("127.0.0.1", 19994, codeB) is BeamResult.Success)

            // Vincular el segundo no desvincula el primero.
            assertEquals(setOf(desktopA.deviceId, desktopB.deviceId), android.activeDevices(PeerRole.NODE).map { it.deviceId }.toSet())
            assertEquals(android.deviceId, desktopA.activeDevice(PeerRole.HUB)?.deviceId)
            withTimeout(10_000) { android.connectedPeers.first { it.toSet() == setOf(desktopA.deviceId, desktopB.deviceId) } }

            val atA = async(start = CoroutineStart.UNDISPATCHED) { desktopA.observeIncoming(TypeA.serializer()).first() }
            val atB = async(start = CoroutineStart.UNDISPATCHED) { desktopB.observeIncoming(TypeA.serializer()).first() }
            assertTrue(android.send(desktopA.deviceId, TypeA("a A"), TypeA.serializer()) is BeamResult.Success)
            assertTrue(android.send(desktopB.deviceId, TypeA("a B"), TypeA.serializer()) is BeamResult.Success)
            assertEquals(android.deviceId to TypeA("a A"), withTimeout(5_000) { atA.await() })
            assertEquals(android.deviceId to TypeA("a B"), withTimeout(5_000) { atB.await() })
        } finally {
            desktopA.shutdown()
            desktopB.shutdown()
            android.shutdown()
            delay(200)
        }
    }

    @Test
    fun `N a N - dos PCs se vinculan entre si y dos moviles tambien`() = runBlocking {
        val pcA = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18891, requestedTcpPort = 20001))
        val pcB = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18892, requestedTcpPort = 20002))
        val phoneA = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18893, requestedTcpPort = 20003))
        val phoneB = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18894, requestedTcpPort = 20004))

        try {
            pcA.start("PC A", PeerRole.NODE, "pc")
            pcB.start("PC B", PeerRole.NODE, "pc")
            phoneA.start("Movil A", PeerRole.HUB, "movil")
            phoneB.start("Movil B", PeerRole.HUB, "movil")

            // PC ↔ PC: B enseña su código y A lo teclea.
            val pcCode = withTimeout(5_000) { pcB.pairingCode.filterNotNull().first() }
            assertTrue(pcA.pairWithCode("127.0.0.1", 20002, pcCode) is BeamResult.Success)
            // Móvil ↔ móvil: también los móviles tienen código.
            val phoneCode = withTimeout(5_000) { phoneB.pairingCode.filterNotNull().first() }
            assertTrue(phoneA.pairWithCode("127.0.0.1", 20004, phoneCode) is BeamResult.Success)

            assertEquals(pcB.deviceId, pcA.activeDevice(PeerRole.NODE)?.deviceId)
            assertEquals(pcA.deviceId, pcB.activeDevice(PeerRole.NODE)?.deviceId)
            assertEquals(phoneB.deviceId, phoneA.activeDevice(PeerRole.HUB)?.deviceId)
            assertEquals(phoneA.deviceId, phoneB.activeDevice(PeerRole.HUB)?.deviceId)

            val atPcB = async(start = CoroutineStart.UNDISPATCHED) { pcB.observeIncoming(TypeA.serializer()).first().second }
            val atPhoneA = async(start = CoroutineStart.UNDISPATCHED) { phoneA.observeIncoming(TypeA.serializer()).first().second }
            assertTrue(pcA.send(pcB.deviceId, TypeA("de PC a PC"), TypeA.serializer()) is BeamResult.Success)
            assertTrue(phoneB.send(phoneA.deviceId, TypeA("de movil a movil"), TypeA.serializer()) is BeamResult.Success)
            assertEquals("de PC a PC", withTimeout(5_000) { atPcB.await() }.value)
            assertEquals("de movil a movil", withTimeout(5_000) { atPhoneA.await() }.value)
        } finally {
            pcA.shutdown()
            pcB.shutdown()
            phoneA.shutdown()
            phoneB.shutdown()
            delay(200)
        }
    }

    @Test
    fun `un anfitrion con 20 moviles a la vez - juego de preguntas`() = runBlocking {
        val host = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 21000, requestedTcpPort = 21500))
        val players = (1..20).map { i ->
            BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 21000 + i, requestedTcpPort = 21500 + i))
        }
        try {
            host.start("Anfitrion", PeerRole.NODE, "pc")
            players.forEachIndexed { i, p -> p.start("Jugador ${i + 1}", PeerRole.HUB, "movil") }

            // Cada jugador teclea el código que enseña el anfitrión (cambia tras cada vinculación).
            players.forEach { p ->
                val code = withTimeout(5_000) { host.pairingCode.filterNotNull().first() }
                assertTrue(p.pairWithCode("127.0.0.1", 21500, code) is BeamResult.Success)
                withTimeout(5_000) { host.pairingCode.first { it != code } }
            }
            val ids = players.map { it.deviceId }.toSet()
            withTimeout(15_000) { host.connectedPeers.first { it.toSet() == ids } }

            // El anfitrión manda la pregunta a todos y cada uno contesta.
            val answers = async(start = CoroutineStart.UNDISPATCHED) {
                host.observeIncoming(TypeB.serializer()).take(20).toList()
            }
            val questions = players.map { p -> async(start = CoroutineStart.UNDISPATCHED) { p.observeIncoming(TypeA.serializer()).first() } }
            players.forEach { p -> assertTrue(host.send(p.deviceId, TypeA("¿Capital de Francia?"), TypeA.serializer()) is BeamResult.Success) }
            questions.forEach { assertEquals("¿Capital de Francia?", withTimeout(10_000) { it.await() }.second.value) }
            players.forEachIndexed { i, p -> assertTrue(p.send(host.deviceId, TypeB("París ${i + 1}"), TypeB.serializer()) is BeamResult.Success) }
            val received = withTimeout(10_000) { answers.await() }
            assertEquals(ids, received.map { it.first }.toSet())
        } finally {
            host.shutdown()
            players.forEach { it.shutdown() }
            delay(200)
        }
    }

    @Test
    fun `N a N - un codigo erroneo no deja mandar mensajes ni vincula`() = runBlocking {
        val pc = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18895, requestedTcpPort = 20005))
        val stranger = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18896, requestedTcpPort = 20006))
        try {
            pc.start("PC", PeerRole.NODE, "pc")
            stranger.start("Otro", PeerRole.NODE, "pc")
            val code = withTimeout(5_000) { pc.pairingCode.filterNotNull().first() }
            val wrong = if (code == "000000") "111111" else "000000"
            assertTrue(stranger.pairWithCode("127.0.0.1", 20005, wrong) is BeamResult.Failure)
            assertTrue(pc.activeDevices(PeerRole.NODE).isEmpty())
            assertTrue(stranger.activeDevices(PeerRole.NODE).isEmpty())
        } finally {
            pc.shutdown()
            stranger.shutdown()
            delay(200)
        }
    }

    @Test
    fun `un PC vincula dos moviles y habla con los dos`() = runBlocking {
        val desktop = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18886, requestedTcpPort = 19996))
        val mobileA = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18887, requestedTcpPort = 19997))
        val mobileB = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18888, requestedTcpPort = 19998))

        try {
            desktop.start("DeviceDesktop", PeerRole.NODE, "pc")
            mobileA.start("DeviceMobileA", PeerRole.HUB, "movil")
            mobileB.start("DeviceMobileB", PeerRole.HUB, "movil")

            val codeForA = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            assertTrue(mobileA.pairWithCode("127.0.0.1", 19996, codeForA) is BeamResult.Success)

            // El PC sigue enseñando código (otro distinto) para el siguiente móvil.
            val codeForB = desktop.pairingCode.value
            assertTrue(codeForB != null && codeForB != codeForA, "Se esperaba un código nuevo: $codeForB")

            // Un código erróneo falla y el código cambia (sin fuerza bruta).
            val wrong = if (codeForB == "000000") "111111" else "000000"
            assertTrue(mobileB.pairWithCode("127.0.0.1", 19996, wrong) is BeamResult.Failure)
            val codeAfterWrong = withTimeout(5_000) { desktop.pairingCode.first { it != codeForB } }
            assertTrue(codeAfterWrong != null)

            assertTrue(mobileB.pairWithCode("127.0.0.1", 19996, codeAfterWrong!!) is BeamResult.Success)

            // Los dos activos en el PC, y conectados a la vez.
            assertEquals(
                setOf(mobileA.deviceId, mobileB.deviceId),
                desktop.activeDevices(PeerRole.HUB).map { it.deviceId }.toSet(),
            )
            withTimeout(10_000) { desktop.connectedPeers.first { it.toSet() == setOf(mobileA.deviceId, mobileB.deviceId) } }

            // Y el PC habla con cada uno por separado.
            val toA = async(start = CoroutineStart.UNDISPATCHED) { mobileA.observeIncoming(TypeA.serializer()).first().second }
            val toB = async(start = CoroutineStart.UNDISPATCHED) { mobileB.observeIncoming(TypeA.serializer()).first().second }
            assertTrue(desktop.send(mobileA.deviceId, TypeA("hola A"), TypeA.serializer()) is BeamResult.Success)
            assertTrue(desktop.send(mobileB.deviceId, TypeA("hola B"), TypeA.serializer()) is BeamResult.Success)
            assertEquals("hola A", withTimeout(5_000) { toA.await() }.value)
            assertEquals("hola B", withTimeout(5_000) { toB.await() }.value)
        } finally {
            desktop.shutdown()
            mobileA.shutdown()
            mobileB.shutdown()
            delay(200)
        }
    }

    @Test
    fun `dos tipos de aplicacion con la misma forma JSON no se cruzan gracias al envelope`() = runBlocking {
        val desktop = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18889, requestedTcpPort = 19999))
        val android = BeamApplication(InMemoryStorage(), MeshBeamConnection(TEST_APP_ID, beaconPort = 18890, requestedTcpPort = 20000))

        try {
            desktop.start("DeviceDesktop", PeerRole.NODE, "pc")
            android.start("DeviceAndroid", PeerRole.HUB, "movil")

            val code = withTimeout(5_000) { desktop.pairingCode.filterNotNull().first() }
            assertTrue(android.pairWithCode("127.0.0.1", 19999, code) is BeamResult.Success)

            withTimeout(10_000) {
                desktop.connectedPeers.first { it.isNotEmpty() }
                android.connectedPeers.first { it.isNotEmpty() }
            }

            // TypeA y TypeB tienen la misma forma JSON ({"value":"..."}) — sin el envelope,
            // observeIncoming(TypeB.serializer()) habría decodificado igualmente un TypeA.
            val rightType = async { withTimeout(5_000) { android.observeIncoming(TypeA.serializer()).first().second } }
            val wrongType = async { withTimeoutOrNull(2_000) { android.observeIncoming(TypeB.serializer()).first() } }
            delay(200) // deja que ambas suscripciones estén activas antes de enviar

            assertTrue(desktop.send(android.deviceId, TypeA("hola"), TypeA.serializer()) is BeamResult.Success)

            assertEquals(TypeA("hola"), rightType.await())
            assertEquals(null, wrongType.await(), "TypeB no debería recibir nada: el envelope filtra por tipo, no por forma JSON")
        } finally {
            desktop.shutdown()
            android.shutdown()
            delay(200)
        }
    }
}

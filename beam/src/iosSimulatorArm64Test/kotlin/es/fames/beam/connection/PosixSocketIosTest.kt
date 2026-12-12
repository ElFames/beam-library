package es.fames.beam.connection

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Valida la capa de sockets BSD crudos antes de construir IosMeshBeamConnection encima:
 * TCP en loopback (connect/accept/write/read) y UDP en loopback (bind/sendto/recvfrom).
 *
 * No hace falta un hilo aparte para accept(): una vez `listen()` está activo (dentro de
 * TcpServer.open), el kernel completa el handshake TCP en cuanto el cliente hace connect(),
 * y accept() simplemente saca de la cola una conexión que el kernel ya dejó lista.
 */
class PosixSocketIosTest {

    @Test
    fun `TCP loopback conecta y transfiere datos en ambas direcciones`() {
        val port = 19921
        val server = TcpServer.open(port)
        try {
            val client = connectTcp("127.0.0.1", port)
            val accepted = requireNotNull(server.accept(timeoutMs = 1000))

            val toServer = "hola servidor".encodeToByteArray()
            client.write(toServer)
            assertEquals("hola servidor", accepted.readExactly(toServer.size).decodeToString())

            val toClient = "hola cliente".encodeToByteArray()
            accepted.write(toClient)
            assertEquals("hola cliente", client.readExactly(toClient.size).decodeToString())

            client.close()
            accepted.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun `UDP loopback envia y recibe un datagrama`() {
        val portA = 19931
        val portB = 19932
        val socketA = UdpSocket.open(portA)
        val socketB = UdpSocket.open(portB)
        try {
            socketA.sendTo("127.0.0.1", portB, "beacon de prueba".encodeToByteArray())
            val received = socketB.receive()
            requireNotNull(received)
            assertEquals("beacon de prueba", received.first.decodeToString())
        } finally {
            socketA.close()
            socketB.close()
        }
    }
}

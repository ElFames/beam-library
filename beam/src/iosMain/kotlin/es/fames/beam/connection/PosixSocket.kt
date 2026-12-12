@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package es.fames.beam.connection

import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.EAGAIN
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.EWOULDBLOCK
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.INADDR_ANY
import platform.posix.INADDR_BROADCAST
import platform.posix.IPPROTO_TCP
import platform.posix.O_NONBLOCK
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_DGRAM
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_BROADCAST
import platform.posix.SO_ERROR
import platform.posix.SO_KEEPALIVE
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_RCVTIMEO
import platform.posix.SO_REUSEADDR
import platform.posix.SO_REUSEPORT
import platform.posix.TCP_KEEPALIVE
import platform.posix.TCP_KEEPCNT
import platform.posix.TCP_KEEPINTVL
import platform.posix.TCP_NODELAY
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getsockopt
import platform.posix.listen
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.recvfrom
import platform.posix.send
import platform.posix.sendto
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.getsockname
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.strerror
import platform.posix.timeval
import kotlin.concurrent.AtomicInt

/**
 * Sockets BSD crudos (POSIX) para el transporte de Beam en iOS — mismo modelo mental
 * que ya usa `MeshBeamConnection.kt` (java.net.*, en jvmCommon), en vez de la API
 * asíncrona basada en callbacks de Network.framework. Kotlin/Native expone
 * `platform.posix.*` en todos sus targets Apple, así que esto es igual de portable que
 * cinterop con Network.framework, pero con una forma mucho más parecida al resto de Beam.
 *
 * `htons`/`htonl`/`inet_addr` de libc no son símbolos enlazables en Darwin (son macros/
 * builtins), así que cinterop no los expone — de ahí las versiones propias de más abajo.
 *
 * Diferencias con `java.net` que aquí hay que cubrir a mano:
 * - Escribir en un socket que el otro lado ya cerró manda SIGPIPE, que mata la app: de ahí
 *   `SO_NOSIGPIPE` en todos los TCP.
 * - En Darwin, `close()` no despierta a un hilo bloqueado en `recv`/`accept` sobre ese fd (Java
 *   sí lo hace): [TcpConnection.close] hace antes `shutdown()`, y [TcpServer.accept] espera con
 *   `poll()` y un timeout, para que `stop()` pueda soltar el puerto de verdad.
 * - `connect()` bloqueante a un host que no responde tarda ~75 s en fallar: [connectTcp] usa
 *   connect no bloqueante + `poll()` con timeout.
 */

/** Big-endian de un puerto de 16 bits (host -> network), a mano porque htons no es enlazable en Darwin. */
private fun portToNetworkOrder(port: Int): UShort {
    val p = port and 0xFFFF
    return (((p and 0xFF) shl 8) or ((p shr 8) and 0xFF)).toUShort()
}

/** Inversa de [portToNetworkOrder] (el intercambio de bytes es su propia inversa). */
private fun portFromNetworkOrder(port: UShort): Int {
    val p = port.toInt()
    return ((p and 0xFF) shl 8) or ((p shr 8) and 0xFF)
}

/** Parsea "a.b.c.d" al entero de 32 bits que espera sin_addr.s_addr (ya en orden de red). */
private fun parseIPv4(host: String): UInt {
    val parts = host.split(".").map { it.trim().toInt() and 0xFF }
    require(parts.size == 4) { "Dirección IPv4 inválida: $host" }
    return parts[0].toUInt() or (parts[1].toUInt() shl 8) or (parts[2].toUInt() shl 16) or (parts[3].toUInt() shl 24)
}

internal fun ipv4ToString(networkOrderAddr: UInt): String {
    val a = networkOrderAddr
    val b0 = (a and 0xFFu).toInt()
    val b1 = ((a shr 8) and 0xFFu).toInt()
    val b2 = ((a shr 16) and 0xFFu).toInt()
    val b3 = ((a shr 24) and 0xFFu).toInt()
    return "$b0.$b1.$b2.$b3"
}

private fun errnoText(code: Int = errno): String = "${strerror(code)?.toKString() ?: "?"} (errno $code)"

internal class PosixSocketException(message: String, val errnoCode: Int = 0) : Exception(message)

private fun setIntOption(fd: Int, level: Int, option: Int, value: Int) = memScoped {
    val opt = alloc<IntVar>()
    opt.value = value
    setsockopt(fd, level, option, opt.ptr, sizeOf<IntVar>().convert())
}

private fun setReceiveTimeout(fd: Int, timeoutMs: Int) = memScoped {
    val timeout = alloc<timeval>()
    timeout.tv_sec = (timeoutMs / 1000).convert()
    timeout.tv_usec = ((timeoutMs % 1000) * 1000).convert()
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, timeout.ptr, sizeOf<timeval>().convert())
}

private fun setNonBlocking(fd: Int, nonBlocking: Boolean) {
    val flags = fcntl(fd, F_GETFL, 0)
    fcntl(fd, F_SETFL, if (nonBlocking) flags or O_NONBLOCK else flags and O_NONBLOCK.inv())
}

/** Espera hasta [timeoutMs] a que [fd] esté listo para [events]. False si venció el timeout. */
private fun pollFd(fd: Int, events: Int, timeoutMs: Int): Boolean = memScoped {
    val pfd = alloc<pollfd>()
    pfd.fd = fd
    pfd.events = events.convert()
    var n: Int
    do {
        n = poll(pfd.ptr, 1u, timeoutMs)
    } while (n < 0 && errno == EINTR)
    if (n < 0) throw PosixSocketException("poll() falló: ${errnoText()}")
    n > 0
}

/**
 * SIGPIPE fuera, Nagle fuera (los mensajes de control son pequeños y se quieren ya) y keepalive
 * TCP corto: si el otro lado desaparece sin cerrar (se fue de la WiFi, se suspendió la app), el
 * `recv` acaba fallando en ~20 s en vez de quedarse colgado para siempre.
 */
private fun configureStream(fd: Int) {
    setIntOption(fd, SOL_SOCKET, SO_NOSIGPIPE, 1)
    setIntOption(fd, IPPROTO_TCP, TCP_NODELAY, 1)
    setIntOption(fd, SOL_SOCKET, SO_KEEPALIVE, 1)
    setIntOption(fd, IPPROTO_TCP, TCP_KEEPALIVE, 10)
    setIntOption(fd, IPPROTO_TCP, TCP_KEEPINTVL, 3)
    setIntOption(fd, IPPROTO_TCP, TCP_KEEPCNT, 3)
}

internal class TcpConnection(internal val fd: Int, val remoteAddress: String) {
    private val closed = AtomicInt(0)

    val isClosed: Boolean get() = closed.value != 0

    /** Timeout de cada `recv` (0 = sin timeout). Para el handshake: un peer que conecta y no habla no debe bloquear un hilo para siempre. */
    fun setReadTimeout(timeoutMs: Int) {
        setReceiveTimeout(fd, timeoutMs)
    }

    fun readExactly(size: Int): ByteArray {
        val buffer = ByteArray(size)
        var readTotal = 0
        while (readTotal < size) {
            if (isClosed) throw PosixSocketException("Conexión cerrada")
            val n = buffer.usePinned { pinned ->
                recv(fd, pinned.addressOf(readTotal), (size - readTotal).convert(), 0)
            }
            if (n == 0L) throw PosixSocketException("El otro lado cerró la conexión")
            if (n < 0) {
                val code = errno
                if (code == EINTR) continue
                if (code == EAGAIN || code == EWOULDBLOCK) throw PosixSocketException("Timeout leyendo", code)
                throw PosixSocketException("Error leyendo: ${errnoText(code)}", code)
            }
            readTotal += n.toInt()
        }
        return buffer
    }

    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        var written = 0
        while (written < length) {
            if (isClosed) throw PosixSocketException("Conexión cerrada")
            val n = data.usePinned { pinned ->
                send(fd, pinned.addressOf(offset + written), (length - written).convert(), 0)
            }
            if (n < 0) {
                val code = errno
                if (code == EINTR) continue
                throw PosixSocketException("Error escribiendo: ${errnoText(code)}", code)
            }
            written += n.toInt()
        }
    }

    /** Idempotente y seguro desde otro hilo: el `shutdown` despierta a quien esté bloqueado en `recv`. */
    fun close() {
        if (!closed.compareAndSet(0, 1)) return
        shutdown(fd, SHUT_RDWR)
        close(fd)
    }
}

internal class TcpServer private constructor(private val fd: Int, val port: Int) {
    private val closed = AtomicInt(0)

    /** La siguiente conexión entrante, o null si en [timeoutMs] no llegó ninguna. */
    fun accept(timeoutMs: Int): TcpConnection? {
        if (closed.value != 0) throw PosixSocketException("Servidor cerrado")
        if (!pollFd(fd, POLLIN, timeoutMs)) return null
        return memScoped {
            val addr = alloc<sockaddr_in>()
            val len = alloc<UIntVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            val clientFd = accept(fd, addr.ptr.reinterpret(), len.ptr)
            if (clientFd < 0) {
                val code = errno
                if (code == EINTR || code == EAGAIN || code == EWOULDBLOCK) return@memScoped null
                throw PosixSocketException("accept() falló: ${errnoText(code)}", code)
            }
            // El socket aceptado hereda O_NONBLOCK del de escucha: se vuelve a bloqueante.
            setNonBlocking(clientFd, false)
            configureStream(clientFd)
            TcpConnection(clientFd, ipv4ToString(addr.sin_addr.s_addr))
        }
    }

    fun close() {
        if (!closed.compareAndSet(0, 1)) return
        close(fd)
    }

    companion object {
        fun open(port: Int): TcpServer {
            val fd = socket(AF_INET, SOCK_STREAM, 0)
            if (fd < 0) throw PosixSocketException("No se pudo crear el socket TCP servidor: ${errnoText()}")
            setIntOption(fd, SOL_SOCKET, SO_REUSEADDR, 1)
            memScoped {
                val addr = alloc<sockaddr_in>()
                addr.sin_family = AF_INET.convert()
                addr.sin_port = portToNetworkOrder(port)
                addr.sin_addr.s_addr = INADDR_ANY
                if (bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) != 0) {
                    val code = errno
                    close(fd)
                    throw PosixSocketException("No se pudo hacer bind en el puerto $port: ${errnoText(code)}", code)
                }
            }
            if (listen(fd, 8) != 0) {
                val code = errno
                close(fd)
                throw PosixSocketException("No se pudo escuchar en el puerto $port: ${errnoText(code)}", code)
            }
            setNonBlocking(fd, true)
            // Con port = 0 el sistema elige uno libre: hay que preguntarle cuál.
            val bound = if (port != 0) port else memScoped {
                val addr = alloc<sockaddr_in>()
                val len = alloc<UIntVar>()
                len.value = sizeOf<sockaddr_in>().convert()
                if (getsockname(fd, addr.ptr.reinterpret(), len.ptr) != 0) {
                    val code = errno
                    close(fd)
                    throw PosixSocketException("getsockname() falló: ${errnoText(code)}", code)
                }
                portFromNetworkOrder(addr.sin_port)
            }
            return TcpServer(fd, bound)
        }
    }
}

internal fun connectTcp(host: String, port: Int, timeoutMs: Int = 5_000): TcpConnection {
    val fd = socket(AF_INET, SOCK_STREAM, 0)
    if (fd < 0) throw PosixSocketException("No se pudo crear el socket TCP saliente: ${errnoText()}")
    try {
        configureStream(fd)
        setNonBlocking(fd, true)
        memScoped {
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_port = portToNetworkOrder(port)
            addr.sin_addr.s_addr = parseIPv4(host)
            if (connect(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) != 0) {
                val code = errno
                if (code != EINPROGRESS) throw PosixSocketException("No se pudo conectar a $host:$port: ${errnoText(code)}", code)
                if (!pollFd(fd, POLLOUT, timeoutMs)) throw PosixSocketException("Timeout conectando a $host:$port")
                val soError = alloc<IntVar>()
                val len = alloc<UIntVar>()
                len.value = sizeOf<IntVar>().convert()
                getsockopt(fd, SOL_SOCKET, SO_ERROR, soError.ptr, len.ptr)
                if (soError.value != 0) {
                    throw PosixSocketException("No se pudo conectar a $host:$port: ${errnoText(soError.value)}", soError.value)
                }
            }
        }
        setNonBlocking(fd, false)
    } catch (e: Throwable) {
        close(fd)
        throw e
    }
    return TcpConnection(fd, host)
}

/** Una interfaz IPv4 activa (no loopback) con su máscara: para los broadcasts dirigidos y el barrido unicast. */
internal data class LocalIPv4(val interfaceName: String, val address: UInt, val netmask: UInt) {
    val addressText: String get() = ipv4ToString(address)

    /** Broadcast dirigido de la subred (p. ej. 192.168.1.255), en orden de red. */
    val broadcast: UInt get() = address or netmask.inv()
}

private const val IFF_UP = 0x1
private const val IFF_LOOPBACK = 0x8

/**
 * Interfaces IPv4 activas que pueden llevar tráfico de Beam: WiFi (`en*`), Hotspot personal
 * (`bridge*`, la que usan los clientes conectados al iPhone) y, en el simulador, las del Mac.
 * Se excluyen loopback, link-local (169.254/16) y los túneles (`utun*`, VPN/iCloud Private Relay).
 */
internal fun localIPv4Interfaces(): List<LocalIPv4> = memScoped {
    val head = allocPointerTo<ifaddrs>()
    if (getifaddrs(head.ptr) != 0) return@memScoped emptyList()
    val result = mutableListOf<LocalIPv4>()
    try {
        var cursor = head.value
        while (cursor != null) {
            val ifa = cursor.pointed
            val name = ifa.ifa_name?.toKString() ?: ""
            val addr = ifa.ifa_addr
            val mask = ifa.ifa_netmask
            val flags = ifa.ifa_flags.toInt()
            if (addr != null && mask != null && (flags and IFF_UP) != 0 && (flags and IFF_LOOPBACK) == 0 &&
                addr.pointed.sa_family.toInt() == AF_INET &&
                (name.startsWith("en") || name.startsWith("bridge"))
            ) {
                val ip = addr.reinterpret<sockaddr_in>().pointed.sin_addr.s_addr
                val netmask = mask.reinterpret<sockaddr_in>().pointed.sin_addr.s_addr
                val isLinkLocal = (ip and 0xFFFFu) == 0xFEA9u // 169.254.x.x en orden de red
                if (!isLinkLocal && ip != 0u) result += LocalIPv4(name, ip, netmask)
            }
            cursor = ifa.ifa_next
        }
    } finally {
        freeifaddrs(head.value)
    }
    result.distinctBy { it.address }
}

/**
 * Todas las direcciones de la subred de [iface] (sin la de red, la de broadcast ni la propia), en
 * orden de red. Si la subred es más grande que [limit] (p. ej. un /16), solo el /22 que rodea la IP
 * propia: para el barrido unicast de beacons no tiene sentido mandar decenas de miles de paquetes.
 */
internal fun subnetHosts(iface: LocalIPv4, limit: Int = 1024): List<UInt> {
    // Se itera en orden de host; el cambio de orden de bytes es su propia inversa.
    fun swap(n: UInt) = ((n and 0xFFu) shl 24) or ((n and 0xFF00u) shl 8) or ((n shr 8) and 0xFF00u) or (n shr 24)
    val ip = swap(iface.address)
    var mask = swap(iface.netmask)
    if (mask.inv() > limit.toUInt()) mask = 0xFFFFFC00u
    val network = ip and mask
    val broadcast = network or mask.inv()
    if (broadcast - network < 2u) return emptyList()
    return ((network + 1u) until broadcast).filter { it != ip }.map(::swap)
}

internal class UdpSocket private constructor(private val fd: Int) {
    private val closed = AtomicInt(0)

    fun sendBroadcast(port: Int, data: ByteArray) = sendTo(INADDR_BROADCAST, port, data)

    fun sendTo(host: String, port: Int, data: ByteArray) = sendTo(parseIPv4(host), port, data)

    fun sendTo(networkOrderAddr: UInt, port: Int, data: ByteArray) {
        memScoped {
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_port = portToNetworkOrder(port)
            addr.sin_addr.s_addr = networkOrderAddr
            val sent = data.usePinned { pinned ->
                sendto(fd, pinned.addressOf(0), data.size.convert(), 0, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert())
            }
            if (sent < 0) {
                val code = errno
                throw PosixSocketException("sendto ${ipv4ToString(networkOrderAddr)} falló: ${errnoText(code)}", code)
            }
        }
    }

    /**
     * Espera el siguiente datagrama hasta el timeout del socket (1 s). Null si venció sin que
     * llegara nada; excepción si el socket ya no sirve (p. ej. iOS lo invalidó al suspender la
     * app) — quien lo usa debe cerrarlo y abrir otro.
     */
    fun receive(maxSize: Int = 2048): Pair<ByteArray, String>? {
        memScoped {
            val buffer = ByteArray(maxSize)
            val addr = alloc<sockaddr_in>()
            val len = alloc<UIntVar>()
            len.value = sizeOf<sockaddr_in>().convert()
            val n = buffer.usePinned { pinned ->
                recvfrom(fd, pinned.addressOf(0), maxSize.convert(), 0, addr.ptr.reinterpret(), len.ptr)
            }
            if (closed.value != 0) throw PosixSocketException("Socket UDP cerrado")
            if (n < 0) {
                val code = errno
                if (code == EAGAIN || code == EWOULDBLOCK || code == EINTR) return null
                throw PosixSocketException("recvfrom falló: ${errnoText(code)}", code)
            }
            return buffer.copyOf(n.toInt()) to ipv4ToString(addr.sin_addr.s_addr)
        }
    }

    fun close() {
        if (!closed.compareAndSet(0, 1)) return
        close(fd)
    }

    companion object {
        fun open(port: Int): UdpSocket {
            val fd = socket(AF_INET, SOCK_DGRAM, 0)
            if (fd < 0) throw PosixSocketException("No se pudo crear el socket UDP: ${errnoText()}")
            setIntOption(fd, SOL_SOCKET, SO_BROADCAST, 1)
            // REUSEPORT además de REUSEADDR: en Darwin es lo que permite que dos sockets (p. ej. el
            // de antes de un stop() que aún no se ha soltado, u otra app de Beam en el mismo Mac
            // con el simulador) escuchen a la vez el mismo puerto de beacons.
            setIntOption(fd, SOL_SOCKET, SO_REUSEADDR, 1)
            setIntOption(fd, SOL_SOCKET, SO_REUSEPORT, 1)
            // Igual que soTimeout=1000 en el DatagramSocket de la JVM: recvfrom() no debe
            // bloquear para siempre, para poder revisar isActive() periódicamente en el loop.
            setReceiveTimeout(fd, 1000)
            memScoped {
                val addr = alloc<sockaddr_in>()
                addr.sin_family = AF_INET.convert()
                addr.sin_port = portToNetworkOrder(port)
                addr.sin_addr.s_addr = INADDR_ANY
                if (bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) != 0) {
                    val code = errno
                    close(fd)
                    throw PosixSocketException("No se pudo hacer bind del socket UDP en el puerto $port: ${errnoText(code)}", code)
                }
            }
            return UdpSocket(fd)
        }
    }
}

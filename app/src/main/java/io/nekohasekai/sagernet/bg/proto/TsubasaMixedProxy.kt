package io.nekohasekai.sagernet.bg.proto

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import io.nekohasekai.sagernet.ktx.Logs
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal class TsubasaMixedProxy(
    private val cm: ConnectivityManager,
    private val bind: String,
    private val port: Int
) : Closeable {
    private companion object {
        const val SETUP_MS = 30_000L
        const val IDLE_MS = 600_000L
        const val HEAD_LIMIT = 32_768
        val token = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        val decimal = Regex("[0-9]+")
        val hex = Regex("[0-9A-Fa-f]{1,16}")
        val hop = setOf(
            "host", "connection", "proxy-connection", "keep-alive",
            "proxy-authorization", "proxy-authenticate", "te", "trailer",
            "transfer-encoding", "content-length", "upgrade"
        )

        fun now() = SystemClock.elapsedRealtime()

        fun OutputStream.text(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))

        fun Closeable.quietClose() {
            try {
                close()
            } catch (_: IOException) {
            }
        }

        fun bad(): Nothing = throw IOException("Invalid proxy request")

        // Strict CRLF and bounded allocation, including chunk-size lines.
        fun line(input: DataInputStream, first: Int? = null): String {
            val bytes = ByteArrayOutputStream()
            var b = first ?: input.readUnsignedByte()
            while (b != 13) {
                if (bytes.size() >= 8192 || b == 127 || (b < 32 && b != 9)) bad()
                bytes.write(b)
                b = input.readUnsignedByte()
            }
            if (input.readUnsignedByte() != 10) bad()
            return bytes.toString("ISO-8859-1")
        }

        fun httpError(s: Socket, status: String) {
            s.getOutputStream().text(
                "HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
            )
        }

        fun socksReply(s: Socket, code: Int, bound: Socket? = null) {
            val addr = bound?.localAddress?.address ?: ByteArray(4)
            val p = bound?.localPort ?: 0
            val out = s.getOutputStream()
            out.write(byteArrayOf(5, code.toByte(), 0, if (addr.size == 16) 4 else 1))
            out.write(addr)
            out.write(p ushr 8)
            out.write(p and 255)
        }
    }

    private val lock = Any()
    private val permits = Semaphore(64)
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "tu-mixed-io") }
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tu-mixed-clock") }
    private val flows = HashSet<Flow>()
    private var listener: ServerSocket? = null
    @Volatile private var stopped = false
    private var network: Network? = null

    fun start() {
        Thread({ acceptLoop() }, "tu-mixed-accept").start()
    }

    private fun acceptLoop() {
        try {
            val server = synchronized(lock) {
                if (stopped) return
                ServerSocket().also {
                    listener = it
                    it.reuseAddress = true
                    it.bind(InetSocketAddress(bind, port), 64)
                    timer.scheduleWithFixedDelay({
                        val snapshot = synchronized(lock) { flows.toList() }
                        for (f in snapshot) f.expire()
                    }, 1, 1, TimeUnit.SECONDS)
                }
            }
            Logs.i("[tsubasa] mixed listening on $bind:$port")
            while (!stopped) {
                val client = server.accept()
                if (!permits.tryAcquire()) {
                    client.quietClose()
                    continue
                }
                val f = Flow(client)
                synchronized(lock) {
                    if (stopped) {
                        client.quietClose()
                        permits.release()
                        return
                    }
                    flows.add(f)
                }
                try {
                    workers.execute {
                        try {
                            f.serve()
                        } catch (_: Exception) {
                            // Invalid request, reset, session teardown or timeout.
                        } finally {
                            f.close()
                            synchronized(lock) { flows.remove(f) }
                            permits.release()
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    f.close()
                    permits.release()
                    throw e
                }
            }
        } catch (e: Exception) {
            if (!stopped) Logs.w("[tsubasa] mixed $bind:$port disabled: $e")
        } finally {
            close()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (stopped) return
            stopped = true
            listener?.quietClose()
            listener = null
            flows.forEach { it.close() }
            flows.clear()
            timer.shutdownNow()
            workers.shutdownNow()
        }
    }

    // Separate monitor: no DNS or ConnectivityManager IPC under the listener lock.
    @Synchronized private fun vpn(): Network {
        val n = cm.activeNetwork ?: throw NoRouteToHostException("No active network")
        if (stopped || (network != null && network != n) ||
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
        ) throw NoRouteToHostException("Session VPN unavailable")
        network = n
        return n
    }

    private inner class Flow(private val client: Socket) : Closeable {
        private var peer: Socket? = null
        @Volatile private var closed = false
        @Volatile private var streaming = false
        @Volatile private var activity = now()

        fun expire() {
            if (now() - activity >= (if (streaming) IDLE_MS else SETUP_MS)) close()
        }

        @Synchronized override fun close() {
            if (closed) return
            closed = true
            client.quietClose()
            peer?.quietClose()
            peer = null
        }

        @Synchronized private fun outbound(): Socket {
            if (closed || stopped) throw IOException("Session closed")
            return Socket(Proxy.NO_PROXY).also { peer = it }
        }

        private fun dial(host: String?, literal: InetAddress?, port: Int): Socket {
            if (port !in 1..65535) bad()
            val n = vpn()
            val addresses = if (literal != null) arrayOf(literal) else {
                if (cm.getLinkProperties(n)?.dnsServers.isNullOrEmpty())
                    throw UnknownHostException("VPN DNS unavailable")
                n.getAllByName(checkNotNull(host))
            }
            var last: IOException = UnknownHostException()
            for (a in addresses) {
                if (closed || stopped) throw IOException("Session closed")
                if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isMulticastAddress ||
                    a.isLinkLocalAddress || NetworkInterface.getByInetAddress(a) != null
                ) {
                    last = NoRouteToHostException("Not a tunnel destination")
                    continue
                }
                val s = outbound()
                try {
                    n.bindSocket(s)
                    s.connect(InetSocketAddress(a, port), 8000)
                    return s
                } catch (e: IOException) {
                    s.quietClose()
                    last = e
                }
            }
            throw last
        }

        fun serve() {
            val input = DataInputStream(client.getInputStream().buffered())
            val first = input.readUnsignedByte()
            if (first == 5) socks(input) else http(input, first)
        }

        private fun socks(input: DataInputStream) {
            val methods = ByteArray(input.readUnsignedByte())
            input.readFully(methods)
            val out = client.getOutputStream()
            if (0.toByte() !in methods) {
                out.write(byteArrayOf(5, -1))
                return
            }
            out.write(byteArrayOf(5, 0))
            if (input.readUnsignedByte() != 5) return
            val cmd = input.readUnsignedByte()
            if (input.readUnsignedByte() != 0) {
                socksReply(client, 1)
                return
            }
            val atyp = input.readUnsignedByte()
            if (cmd != 1) {
                socksReply(client, 7)
                return
            }
            var literal: InetAddress? = null
            var host: String? = null
            when (atyp) {
                1, 4 -> {
                    val raw = ByteArray(if (atyp == 1) 4 else 16)
                    input.readFully(raw)
                    literal = InetAddress.getByAddress(raw)
                }
                3 -> {
                    val raw = ByteArray(input.readUnsignedByte())
                    input.readFully(raw)
                    if (raw.isEmpty() || raw.any { (it.toInt() and 255) !in 33..126 }) {
                        socksReply(client, 4)
                        return
                    }
                    host = String(raw, Charsets.US_ASCII)
                }
                else -> {
                    socksReply(client, 8)
                    return
                }
            }
            val p = input.readUnsignedShort()
            val s = try {
                dial(host, literal, p)
            } catch (e: Exception) {
                socksReply(client, when (e) {
                    is UnknownHostException -> 4
                    is NoRouteToHostException -> 3
                    is ConnectException -> 5
                    else -> 1
                })
                return
            }
            socksReply(client, 0, s)
            relay(s, false) { copy(input, s.getOutputStream()) }
        }

        private fun copy(input: DataInputStream, out: OutputStream, length: Long = -1) {
            val buf = ByteArray(16 * 1024)
            var left = length
            while (left != 0L) {
                val limit = if (left < 0) buf.size else minOf(left, buf.size.toLong()).toInt()
                val count = input.read(buf, 0, limit)
                if (count < 0) {
                    if (left > 0) throw EOFException()
                    return
                }
                activity = now()
                out.write(buf, 0, count)
                activity = now()
                if (left > 0) left -= count
            }
        }

        private fun relay(s: Socket, singleHttp: Boolean, upload: () -> Unit) {
            activity = now()
            streaming = true
            val down = workers.submit {
                try {
                    copy(DataInputStream(s.getInputStream()), client.getOutputStream())
                    client.shutdownOutput()
                    // A complete HTTP response (including an early rejection) ends
                    // this non-persistent exchange; don't wait for more body bytes.
                    if (singleHttp) close()
                } catch (_: Exception) {
                    close()
                }
            }
            try {
                upload()
                s.shutdownOutput()
            } catch (_: Exception) {
                close()
            } finally {
                down.get()
            }
        }

        private fun http(input: DataInputStream, first: Int) {
            val req = try {
                parse(input, first)
            } catch (_: Exception) {
                httpError(client, "400 Bad Request")
                return
            }
            val s = try {
                dial(req.host, null, req.port)
            } catch (e: Exception) {
                httpError(client, if (e is SocketTimeoutException) "504 Gateway Timeout" else "502 Bad Gateway")
                return
            }
            if (req.head == null) {
                client.getOutputStream().text("HTTP/1.1 200 Connection Established\r\n\r\n")
                relay(s, false) { copy(input, s.getOutputStream()) }
            } else {
                val out = s.getOutputStream()
                out.text(req.head)
                relay(s, true) {
                    if (req.chunked) chunks(input, out) else copy(input, out, req.length)
                }
            }
        }

        private fun chunks(input: DataInputStream, out: OutputStream) {
            while (true) {
                val size = line(input).substringBefore(';')
                if (!hex.matches(size)) bad()
                val n = size.toLongOrNull(16) ?: bad()
                if (n == 0L) {
                    // Consume but do not forward unvalidated trailers.
                    var total = 0
                    while (true) {
                        val trailer = line(input)
                        if (trailer.isEmpty()) break
                        total += trailer.length + 2
                        if (total > HEAD_LIMIT) bad()
                    }
                    out.text("0\r\n\r\n")
                    return
                }
                out.text("${n.toString(16)}\r\n")
                copy(input, out, n)
                if (input.readUnsignedShort() != 0x0d0a) bad()
                out.text("\r\n")
            }
        }
    }

    private data class Request(
        val host: String, val port: Int, val head: String?,
        val length: Long = 0, val chunked: Boolean = false
    )

    private fun parse(input: DataInputStream, first: Int): Request {
        val start = line(input, first).split(' ')
        if (start.size != 3 || !token.matches(start[0]) ||
            start[2] !in setOf("HTTP/1.0", "HTTP/1.1")
        ) bad()
        val (method, target) = start
        val headers = ArrayList<Pair<String, String>>()
        var total = 0
        while (true) {
            val h = line(input)
            if (h.isEmpty()) break
            total += h.length + 2
            if (total > HEAD_LIMIT || headers.size >= 128) bad()
            val sep = h.indexOf(':')
            if (sep <= 0) bad()
            val key = h.substring(0, sep)
            if (!token.matches(key)) bad()
            headers.add(key.lowercase(Locale.ROOT) to h.substring(sep + 1).trim(' ', '\t'))
        }
        fun single(key: String): String? {
            val matches = headers.filter { it.first == key }
            if (matches.size > 1) bad()
            return matches.firstOrNull()?.second
        }

        val hostHeader = single("host")
        // Parse authorities in isolation: a Host field cannot supply path,
        // query, fragment or userinfo. URI performs no name resolution.
        fun authority(value: String): URI {
            val u = URI("http://$value")
            if (u.rawAuthority != value || u.host == null || u.rawUserInfo != null ||
                value.endsWith(':') || '%' in value
            ) bad()
            return u
        }

        val connect = method == "CONNECT"
        val endpoint: URI
        val path: String
        if (connect) {
            endpoint = authority(target)
            if (endpoint.port < 0) bad()
            path = ""
        } else if (target.startsWith("/")) {
            val u = URI(target)
            if (u.rawFragment != null || u.rawAuthority != null) bad()
            endpoint = authority(hostHeader ?: bad())
            path = target
        } else {
            val u = URI(target)
            if (!"http".equals(u.scheme, true) || u.rawFragment != null) bad()
            endpoint = authority(u.rawAuthority ?: bad())
            path = u.rawPath.ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
        }

        val p = if (endpoint.port == -1) 80 else endpoint.port
        if (p !in 1..65535) bad()
        val host = endpoint.host.removePrefix("[").removeSuffix("]")
        if (connect) return Request(host, p, null)

        val cl = single("content-length")
        val te = single("transfer-encoding")
        if (te != null && (cl != null || !te.equals("chunked", true) || start[2] != "HTTP/1.1")) bad()
        val length = if (cl == null) 0L else {
            if (!decimal.matches(cl)) bad()
            cl.toLongOrNull() ?: bad()
        }
        val skip = hop.toMutableSet()
        for ((key, value) in headers) {
            if (key == "upgrade") bad()
            if (key == "connection" || key == "proxy-connection") {
                for (item in value.split(',')) {
                    val name = item.trim().lowercase(Locale.ROOT)
                    if (!token.matches(name) || name in setOf("content-length", "transfer-encoding", "host")) bad()
                    skip.add(name)
                }
            }
        }
        val head = buildString {
            append("$method $path HTTP/1.1\r\nHost: ${endpoint.rawAuthority}\r\n")
            for ((key, value) in headers) {
                if (key !in skip) append("$key: $value\r\n")
            }
            if (cl != null) append("Content-Length: $length\r\n")
            if (te != null) append("Transfer-Encoding: chunked\r\n")
            append("Connection: close\r\n\r\n")
        }
        return Request(host, p, head, length, te != null)
    }
}

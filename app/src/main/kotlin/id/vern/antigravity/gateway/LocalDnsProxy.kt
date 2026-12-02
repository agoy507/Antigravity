package id.vern.antigravity.gateway

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors

/**
 * Proxy HTTP/HTTPS CONNECT lokal di atas loopback (`127.0.0.1`) agar runtime
 * CLI `agy` (glibc Termux dengan path resolv.conf yang tidak dapat ditulis)
 * dapat me-resolve domain eksternal melalui DNS native Android (`InetAddress` / Bionic `netd`)
 * tanpa memodifikasi binary `agy` maupun `libc.so.6`.
 *
 * Untuk HTTPS (`CONNECT`), proxy hanya bertindak sebagai tunnel TCP mentah tanpa
 * terminasi atau inspeksi TLS.
 */
object LocalDnsProxy {

    private const val TAG = "LocalDnsProxy"
    const val DEFAULT_PORT = 45162
    const val NO_PROXY_LIST = "localhost,127.0.0.1,::1"
    const val POINTER_RELATIVE_PATH = "home/.gemini/active-proxy-url"

    private const val HEADER_READ_TIMEOUT_MS = 15_000
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val MAX_HEADER_BYTES = 16_384
    private const val RELAY_BUFFER_SIZE = 16_384

    private val LOOPBACK_IPV4: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "LocalDnsProxy-worker").apply { isDaemon = true }
    }

    @Synchronized
    fun ensureStarted(filesDir: File? = null): Int {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && boundPort > 0) {
            writePointerFile(filesDir, boundPort)
            return boundPort
        }

        val ss = try {
            bindLoopbackSocket(DEFAULT_PORT)
        } catch (_: IOException) {
            try {
                bindLoopbackSocket(0)
            } catch (e: IOException) {
                Log.w(TAG, "Failed to bind loopback DNS proxy: ${e.message}")
                return -1
            }
        }

        serverSocket = ss
        boundPort = ss.localPort
        writePointerFile(filesDir, boundPort)
        Log.i(TAG, "Loopback DNS proxy listening on 127.0.0.1:$boundPort")

        Thread({ acceptLoop(ss) }, "LocalDnsProxy-accept").apply {
            isDaemon = true
        }.start()

        return boundPort
    }

    fun currentPort(): Int = boundPort

    @Synchronized
    fun stop() {
        val ss = serverSocket
        serverSocket = null
        boundPort = -1
        try {
            ss?.close()
        } catch (_: Exception) {}
    }

    private fun bindLoopbackSocket(port: Int): ServerSocket {
        return ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(LOOPBACK_IPV4, port), 64)
        }
    }

    private fun writePointerFile(filesDir: File?, port: Int) {
        if (filesDir == null || port <= 0) return
        try {
            val pointerFile = File(filesDir, POINTER_RELATIVE_PATH)
            pointerFile.parentFile?.mkdirs()
            val expected = "http://127.0.0.1:$port"
            if (!pointerFile.exists() || pointerFile.readText(Charsets.UTF_8) != expected) {
                pointerFile.writeText(expected, Charsets.UTF_8)
                pointerFile.setReadable(true, false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing proxy pointer file: ${e.message}")
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed && serverSocket === ss) {
            try {
                val client = ss.accept()
                executor.execute { handleClient(client) }
            } catch (_: IOException) {
                if (ss.isClosed || serverSocket !== ss) break
            } catch (e: Exception) {
                Log.w(TAG, "Accept loop error: ${e.message}")
            }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = HEADER_READ_TIMEOUT_MS
            client.tcpNoDelay = true
            client.keepAlive = true

            val rawHeaders = readHttpHeaderBlock(client.getInputStream()) ?: run {
                closeQuietly(client)
                return
            }

            val headerText = String(rawHeaders, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = requestLine.split(' ')
            if (parts.size < 3) {
                sendSimpleResponse(client, "400 Bad Request")
                closeQuietly(client)
                return
            }

            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2]

            if (method == "CONNECT") {
                val parsed = parseConnectTarget(target)
                if (parsed == null) {
                    sendSimpleResponse(client, "400 Bad Request")
                    closeQuietly(client)
                    return
                }
                val (host, port) = parsed
                if (isSelfTarget(host, port)) {
                    sendSimpleResponse(client, "403 Forbidden")
                    closeQuietly(client)
                    return
                }

                upstream = try {
                    connectUpstream(host, port)
                } catch (e: IOException) {
                    Log.w(TAG, "CONNECT upstream failed for $host:$port (${e.message})")
                    sendSimpleResponse(client, "502 Bad Gateway")
                    closeQuietly(client)
                    return
                }

                client.soTimeout = 0
                upstream.soTimeout = 0

                val out = client.getOutputStream()
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()

                relayBidirectional(client, upstream)
                return
            }

            if (method !in SUPPORTED_HTTP_METHODS) {
                sendSimpleResponse(client, "405 Method Not Allowed")
                closeQuietly(client)
                return
            }

            val uri = try {
                URI(target)
            } catch (_: Exception) {
                null
            }
            val rawHost = uri?.host?.trim().orEmpty()
            val host = rawHost.removePrefix("[").removeSuffix("]")
            val port = when {
                uri == null -> -1
                uri.port in 1..65535 -> uri.port
                uri.scheme.equals("https", ignoreCase = true) -> 443
                else -> 80
            }
            if (host.isEmpty() || port !in 1..65535) {
                sendSimpleResponse(client, "400 Bad Request")
                closeQuietly(client)
                return
            }
            if (isSelfTarget(host, port)) {
                sendSimpleResponse(client, "403 Forbidden")
                closeQuietly(client)
                return
            }

            val rawPath = uri?.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            val rawQuery = uri?.rawQuery?.let { "?$it" }.orEmpty()
            val relTarget = "$rawPath$rawQuery"

            val rebuiltHeaders = rebuildHttpRequestHeaders(method, relTarget, version, lines)

            upstream = try {
                connectUpstream(host, port)
            } catch (e: IOException) {
                Log.w(TAG, "HTTP upstream failed for $host:$port (${e.message})")
                sendSimpleResponse(client, "502 Bad Gateway")
                closeQuietly(client)
                return
            }

            client.soTimeout = 0
            upstream.soTimeout = 0

            val upOut = upstream.getOutputStream()
            upOut.write(rebuiltHeaders)
            upOut.flush()

            relayBidirectional(client, upstream)
        } catch (e: Exception) {
            Log.d(TAG, "Client handler ended: ${e.message}")
            closeQuietly(upstream)
            closeQuietly(client)
        }
    }

    /**
     * Membaca header HTTP byte per byte sampai `\r\n\r\n` tanpa read-ahead buffer
     * agar byte pertama payload TLS `ClientHello` setelah `CONNECT` tidak tertelan.
     */
    private fun readHttpHeaderBlock(input: InputStream): ByteArray? {
        val baos = ByteArrayOutputStream(512)
        var state = 0
        while (baos.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return baos.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun parseConnectTarget(target: String): Pair<String, Int>? {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return null
        val host: String
        val port: Int
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            host = trimmed.substring(1, closeIdx)
            val rest = trimmed.substring(closeIdx + 1)
            port = when {
                rest.isEmpty() -> 443
                rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
                else -> return null
            }
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0) {
                host = trimmed.substring(0, colonIdx)
                port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: return null
            } else {
                host = trimmed
                port = 443
            }
        }
        if (host.isBlank() || port !in 1..65535) return null
        return host to port
    }

    private fun isSelfTarget(host: String, port: Int): Boolean {
        val selfPort = boundPort
        if (selfPort <= 0 || port != selfPort) return false
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
    }

    private fun connectUpstream(host: String, port: Int): Socket {
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty()) {
            throw IOException("No addresses resolved for $host")
        }
        var lastError: IOException? = null
        for (addr in addrs) {
            val sock = Socket()
            try {
                sock.tcpNoDelay = true
                sock.keepAlive = true
                sock.connect(InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS)
                return sock
            } catch (e: IOException) {
                lastError = e
                closeQuietly(sock)
            }
        }
        throw lastError ?: IOException("Failed connecting to $host:$port")
    }

    private fun rebuildHttpRequestHeaders(
        method: String,
        relTarget: String,
        version: String,
        lines: List<String>
    ): ByteArray {
        val sb = StringBuilder(256)
        sb.append(method).append(' ').append(relTarget).append(' ').append(version).append("\r\n")
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val lower = line.lowercase()
            if (lower.startsWith("proxy-connection:") ||
                lower.startsWith("proxy-authorization:") ||
                lower.startsWith("connection:")
            ) {
                continue
            }
            sb.append(line).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    private fun relayBidirectional(client: Socket, upstream: Socket) {
        val c2u = executor.submit { copyAndHalfClose(client, upstream) }
        try {
            copyAndHalfClose(upstream, client)
            try {
                c2u.get()
            } catch (_: Exception) {}
        } finally {
            closeQuietly(upstream)
            closeQuietly(client)
        }
    }

    private fun copyAndHalfClose(src: Socket, dst: Socket) {
        try {
            val input = src.getInputStream()
            val output = dst.getOutputStream()
            val buf = ByteArray(RELAY_BUFFER_SIZE)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            try {
                dst.shutdownOutput()
            } catch (_: Exception) {}
        }
    }

    private fun sendSimpleResponse(client: Socket, status: String) {
        try {
            val msg = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            val out = client.getOutputStream()
            out.write(msg.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        } catch (_: Exception) {}
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {}
    }

    private val SUPPORTED_HTTP_METHODS = setOf(
        "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH"
    )
}

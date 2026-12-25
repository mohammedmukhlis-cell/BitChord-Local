package com.music.bitchord.data.sources

import com.music.bitchord.data.DebugLog
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback HTTP forwarder for LAN cleartext.
 *
 * Prod network policy refuses plain HTTP to every host except loopback and
 * `.local`. Android cannot whitelist `192.168.0.0/16` in a network-security
 * config, so a request to a private address is rewritten to this bridge.
 * The bridge itself talks to the LAN with a raw socket, which is not subject
 * to the cleartext check.
 *
 * Bound to 127.0.0.1 only, and every path carries a process-local token so
 * another app on the device cannot use it as an open proxy. Destinations
 * that are not this device or the local network are refused.
 */
object LanCleartextBridge {

    private const val TAG = "BitChord"
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val IO_TIMEOUT_MS = 30_000

    private val started = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool { task ->
        Thread(task, "BitChord-lan-cleartext").apply { isDaemon = true }
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = -1

    val isRunning: Boolean get() = started.get() && port > 0

    fun start() {
        if (!started.compareAndSet(false, true)) return
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            server = socket
            port = socket.localPort
            token = ByteArray(16).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
            executor.execute { acceptLoop(socket) }
        } catch (error: Exception) {
            started.set(false)
            DebugLog.w(TAG, "LAN cleartext bridge failed to start: ${error.message}")
        }
    }

    /**
     * Rewrites a local-network HTTP request onto loopback when the platform
     * would otherwise refuse it. HTTPS, public HTTP, and hosts the platform
     * already allows are left alone.
     */
    fun rewrite(request: Request): Request {
        val url = request.url
        if (url.scheme != "http") return request
        if (!needsBridge(url.host)) return request
        val bridged = wrap(url) ?: return request
        return request.newBuilder().url(bridged).build()
    }

    internal fun needsBridge(host: String): Boolean {
        if (!isRunning) return false
        if (!isLocalNetworkHost(host)) return false
        val platformAllows = runCatching {
            android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
        }.getOrDefault(true)
        return !platformAllows
    }

    internal fun wrap(url: HttpUrl): HttpUrl? {
        if (!isRunning) return null
        if (url.scheme != "http" || !isLocalNetworkHost(url.host)) return null
        return "http://127.0.0.1:$port/$token".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("u", url.toString())
            ?.build()
    }

    internal fun unwrap(url: HttpUrl): HttpUrl? {
        if (url.host != "127.0.0.1" || url.port != port) return null
        if (url.pathSegments.firstOrNull() != token) return null
        val target = url.queryParameter("u")?.toHttpUrlOrNull() ?: return null
        if (target.scheme != "http" || !isLocalNetworkHost(target.host)) return null
        return target
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            executor.execute { handle(client) }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = IO_TIMEOUT_MS
        try {
            client.use { inbound ->
                val input = BufferedInputStream(inbound.getInputStream())
                val output = BufferedOutputStream(inbound.getOutputStream())
                val request = readHead(input) ?: return
                val requestUrl = absoluteOrRelative(request.target)
                val target = requestUrl?.let(::unwrap)
                if (target == null) {
                    writeSimple(output, 403, "Forbidden")
                    return
                }
                Socket().use { remote ->
                    remote.soTimeout = IO_TIMEOUT_MS
                    remote.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
                    val remoteOut = BufferedOutputStream(remote.getOutputStream())
                    val remoteIn = BufferedInputStream(remote.getInputStream())
                    writeForwardedRequest(remoteOut, request, target)
                    copyBody(input, remoteOut, request.headers, readUntilClose = false)
                    remoteOut.flush()

                    val response = readHead(remoteIn)
                    if (response == null) return
                    writeHead(output, response)
                    output.flush()
                    val method = request.startLine.substringBefore(' ')
                    if (isUpgrade(request.headers) && response.startLine.contains(" 101 ")) {
                        tunnel(input, output, remoteIn, remoteOut)
                    } else if (!method.equals("HEAD", ignoreCase = true) &&
                        !response.startLine.contains(" 204 ") &&
                        !response.startLine.contains(" 304 ")
                    ) {
                        copyBody(remoteIn, output, response.headers, readUntilClose = true)
                        output.flush()
                    }
                }
            }
        } catch (error: Exception) {
            DebugLog.d(TAG, "LAN cleartext bridge request failed: ${error.message}")
        }
    }

    private data class HttpHead(
        val startLine: String,
        val headers: List<Pair<String, String>>,
        val target: String,
    )

    private fun absoluteOrRelative(target: String): HttpUrl? =
        target.toHttpUrlOrNull() ?: "http://127.0.0.1:$port$target".toHttpUrlOrNull()

    private fun readHead(input: InputStream): HttpHead? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf(13, 10, 13, 10)
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val next = input.read()
            if (next < 0) return null
            headerBytes.write(next)
            matched = if (next.toByte() == end[matched]) matched + 1 else if (next == 13) 1 else 0
            if (matched == 4) break
        }
        if (matched != 4) return null
        val text = headerBytes.toString(Charsets.ISO_8859_1.name())
        val lines = text.split("\r\n")
        val start = lines.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val target = start.split(' ').getOrNull(1) ?: return null
        val headers = lines.drop(1).mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val idx = line.indexOf(':')
            if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1).trim()
        }
        return HttpHead(start, headers, target)
    }

    private fun writeForwardedRequest(out: OutputStream, request: HttpHead, target: HttpUrl) {
        val method = request.startLine.substringBefore(' ')
        val path = buildString {
            append(target.encodedPath.ifBlank { "/" })
            target.encodedQuery?.let { append('?').append(it) }
        }
        val version = request.startLine.substringAfterLast(' ', "HTTP/1.1")
        out.write("$method $path $version\r\n".toByteArray(Charsets.ISO_8859_1))
        val hostHeader = if (target.port == 80) target.host else "${target.host}:${target.port}"
        out.write("Host: $hostHeader\r\n".toByteArray(Charsets.ISO_8859_1))
        var hasConnection = false
        for ((name, value) in request.headers) {
            when (name.lowercase(Locale.ROOT)) {
                "host", "proxy-connection" -> continue
                "connection" -> {
                    hasConnection = true
                    out.write("Connection: $value\r\n".toByteArray(Charsets.ISO_8859_1))
                }
                else -> out.write("$name: $value\r\n".toByteArray(Charsets.ISO_8859_1))
            }
        }
        if (!hasConnection) {
            out.write("Connection: close\r\n".toByteArray(Charsets.ISO_8859_1))
        }
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
    }

    private fun writeHead(out: OutputStream, head: HttpHead) {
        out.write("${head.startLine}\r\n".toByteArray(Charsets.ISO_8859_1))
        for ((name, value) in head.headers) {
            out.write("$name: $value\r\n".toByteArray(Charsets.ISO_8859_1))
        }
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
    }

    private fun copyBody(
        input: InputStream,
        output: OutputStream,
        headers: List<Pair<String, String>>,
        readUntilClose: Boolean,
    ) {
        val length = header(headers, "Content-Length")?.toLongOrNull()
        val chunked = header(headers, "Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true
        when {
            chunked -> copyChunked(input, output)
            length != null && length > 0 -> copyExact(input, output, length)
            length == 0L -> Unit
            readUntilClose -> pump(input, output)
            else -> Unit
        }
    }

    private fun copyExact(input: InputStream, output: OutputStream, length: Long) {
        var remaining = length
        val buffer = ByteArray(16 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun copyChunked(input: InputStream, output: OutputStream) {
        while (true) {
            val line = readLine(input) ?: break
            output.write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
            val size = line.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) {
                // Trailer headers, then the terminating blank line.
                while (true) {
                    val trailer = readLine(input) ?: break
                    output.write("$trailer\r\n".toByteArray(Charsets.ISO_8859_1))
                    if (trailer.isEmpty()) break
                }
                break
            }
            copyExact(input, output, size.toLong())
            readLine(input) // chunk's trailing CRLF
            output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        }
    }

    private fun tunnel(
        clientIn: InputStream,
        clientOut: OutputStream,
        remoteIn: InputStream,
        remoteOut: OutputStream,
    ) {
        val up = executor.submit {
            runCatching { pump(clientIn, remoteOut) }
        }
        runCatching { pump(remoteIn, clientOut) }
        up.cancel(true)
    }

    private fun pump(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0) return if (buffer.size() == 0) null else buffer.toString(Charsets.ISO_8859_1.name())
            if (next == '\n'.code) break
            if (next != '\r'.code) buffer.write(next)
        }
        return buffer.toString(Charsets.ISO_8859_1.name())
    }

    private fun header(headers: List<Pair<String, String>>, name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    private fun isUpgrade(headers: List<Pair<String, String>>): Boolean =
        header(headers, "Upgrade") != null

    private fun writeSimple(out: OutputStream, code: Int, reason: String) {
        val body = reason.toByteArray()
        out.write(
            "HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1),
        )
        out.write(body)
        out.flush()
    }
}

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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback HTTP forwarder for LAN cleartext.
 *
 * Prod network policy refuses plain HTTP except to loopback. Android cannot
 * whitelist `192.168.0.0/16` or `.local` safely in a network-security config,
 * so those requests are rewritten to this bridge. The bridge talks to the LAN
 * with a raw socket, which is not subject to the cleartext check.
 *
 * Bound to 127.0.0.1 only, and every path carries a process-local token so
 * another app on the device cannot use it as an open proxy.
 */
object LanCleartextBridge {

    private const val TAG = "BitChord"
    private const val MAX_HEADER_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val IO_TIMEOUT_MS = 30_000
    private const val MAX_WORKERS = 32

    private val started = AtomicBoolean(false)
    private val executor = ThreadPoolExecutor(
        2,
        MAX_WORKERS,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
        { task -> Thread(task, "BitChord-lan-cleartext").apply { isDaemon = true } },
        ThreadPoolExecutor.CallerRunsPolicy(),
    )

    @Volatile private var server: ServerSocket? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = -1

    /** Unit tests talk to a ServerSocket on loopback; production never does. */
    @Volatile internal var allowLoopbackTargets: Boolean = false

    val isRunning: Boolean get() = started.get() && port > 0 && token.isNotEmpty()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            server = socket
            token = ByteArray(16).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(Locale.ROOT, it) }
            port = socket.localPort
            executor.execute { acceptLoop(socket) }
        } catch (error: Exception) {
            started.set(false)
            port = -1
            token = ""
            DebugLog.w(TAG, "LAN cleartext bridge failed to start: ${error.message}")
        }
    }

    fun rewrite(request: Request): Request {
        val url = request.url
        if (url.scheme != "http") return request
        if (!needsBridge(url.host)) return request
        val bridged = wrap(url) ?: return request
        return request.newBuilder().url(bridged).build()
    }

    internal fun needsBridge(host: String): Boolean {
        if (!isRunning) return false
        if (!isBridgeableHost(host)) return false
        val platformAllows = runCatching {
            android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
        }.getOrDefault(true)
        return !platformAllows
    }

    internal fun wrap(url: HttpUrl): HttpUrl? {
        if (!isRunning) return null
        if (url.scheme != "http" || !isBridgeableHost(url.host)) return null
        if (!allowLoopbackTargets && isForbiddenTarget(url.host, url.port)) return null
        return "http://127.0.0.1:$port/$token".toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("u", url.toString())
            ?.build()
    }

    internal fun unwrap(url: HttpUrl): HttpUrl? {
        if (url.host != "127.0.0.1" || url.port != port) return null
        if (url.pathSegments.firstOrNull() != token) return null
        val target = url.queryParameter("u")?.toHttpUrlOrNull() ?: return null
        if (target.scheme != "http" || !isBridgeableHost(target.host)) return null
        if (!allowLoopbackTargets && isForbiddenTarget(target.host, target.port)) return null
        if (!resolvesToLocalNetwork(target.host)) return null
        return target
    }

    internal fun hostHeader(target: HttpUrl): String {
        val host = if (':' in target.host) "[${target.host}]" else target.host
        return if (target.port == 80) host else "$host:${target.port}"
    }

    private fun isBridgeableHost(host: String): Boolean =
        isLocalNetworkHost(host) || allowLoopbackTargets && isLoopbackName(host)

    private fun isLoopbackName(host: String): Boolean {
        val h = host.lowercase().removePrefix("[").removeSuffix("]")
        return h == "localhost" || h == "127.0.0.1" || h == "::1"
    }

    private fun isForbiddenTarget(host: String, targetPort: Int): Boolean {
        if (targetPort == port) return true
        if (isLoopbackName(host)) return true
        val literal = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return literal.isLoopbackAddress || literal.isAnyLocalAddress
    }

    private fun resolvesToLocalNetwork(host: String): Boolean {
        if (allowLoopbackTargets && isLoopbackName(host)) return true
        val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrNull()
            ?: return false
        if (addresses.isEmpty()) return false
        return addresses.all { address ->
            !address.isLoopbackAddress &&
                !address.isAnyLocalAddress &&
                !address.isLinkLocalAddress &&
                (address.isSiteLocalAddress || isUniqueLocal(address) || isCgnat(address))
        }
    }

    private fun isUniqueLocal(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
    }

    private fun isCgnat(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.size == 4 && bytes[0] == 100.toByte() && (bytes[1].toInt() and 0xc0) == 64
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (error: Exception) {
                if (socket.isClosed) break
                DebugLog.w(TAG, "LAN cleartext bridge accept failed: ${error.message}")
                continue
            }
            executor.execute { handle(client) }
        }
        if (server === socket) {
            started.set(false)
            port = -1
            token = ""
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
                    val upgrade = isUpgrade(request.headers)
                    writeForwardedRequest(remoteOut, request, target, upgrade)
                    remoteOut.flush()
                    if (!upgrade && hasExpectContinue(request.headers)) {
                        // Body follows immediately; do not wait for 100.
                    }
                    copyBody(input, remoteOut, request.headers, readUntilClose = false)
                    remoteOut.flush()

                    var response = readHead(remoteIn) ?: return
                    var code = statusCode(response.startLine)
                    while (code in 100..199 && code != 101) {
                        writeHead(output, response, close = false)
                        output.flush()
                        response = readHead(remoteIn) ?: return
                        code = statusCode(response.startLine)
                    }
                    val rewritten = rewriteRedirect(response, target)
                    writeHead(output, rewritten, close = code != 101)
                    output.flush()
                    val method = request.startLine.substringBefore(' ')
                    when {
                        upgrade && code == 101 -> {
                            inbound.soTimeout = 0
                            remote.soTimeout = 0
                            tunnel(inbound, remote, input, output, remoteIn, remoteOut)
                        }
                        method.equals("HEAD", ignoreCase = true) || code == 204 || code == 304 -> Unit
                        else -> {
                            copyBody(remoteIn, output, rewritten.headers, readUntilClose = true)
                            output.flush()
                        }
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

    private fun statusCode(startLine: String): Int =
        startLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1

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

    private fun writeForwardedRequest(
        out: OutputStream,
        request: HttpHead,
        target: HttpUrl,
        upgrade: Boolean,
    ) {
        val method = request.startLine.substringBefore(' ')
        val path = buildString {
            append(target.encodedPath.ifBlank { "/" })
            target.encodedQuery?.let { append('?').append(it) }
        }
        val version = request.startLine.substringAfterLast(' ', "HTTP/1.1")
        out.write("$method $path $version\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write("Host: ${hostHeader(target)}\r\n".toByteArray(Charsets.ISO_8859_1))
        for ((name, value) in request.headers) {
            when (name.lowercase(Locale.ROOT)) {
                "host", "proxy-connection", "connection", "keep-alive", "expect" -> continue
                else -> out.write("$name: $value\r\n".toByteArray(Charsets.ISO_8859_1))
            }
        }
        if (upgrade) {
            header(request.headers, "Connection")?.let {
                out.write("Connection: $it\r\n".toByteArray(Charsets.ISO_8859_1))
            }
            header(request.headers, "Upgrade")?.let {
                out.write("Upgrade: $it\r\n".toByteArray(Charsets.ISO_8859_1))
            }
        } else {
            out.write("Connection: close\r\n".toByteArray(Charsets.ISO_8859_1))
        }
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
    }

    private fun rewriteRedirect(response: HttpHead, target: HttpUrl): HttpHead {
        val code = statusCode(response.startLine)
        if (code !in 300..399) return response
        val location = header(response.headers, "Location") ?: return response
        val resolved = target.resolve(location) ?: return response
        val bridged = wrap(resolved) ?: return response
        val headers = response.headers.map { (name, value) ->
            if (name.equals("Location", ignoreCase = true)) name to bridged.toString() else name to value
        }
        return response.copy(headers = headers)
    }

    private fun writeHead(out: OutputStream, head: HttpHead, close: Boolean) {
        out.write("${head.startLine}\r\n".toByteArray(Charsets.ISO_8859_1))
        for ((name, value) in head.headers) {
            when (name.lowercase(Locale.ROOT)) {
                "connection", "keep-alive", "proxy-connection" -> continue
                else -> out.write("$name: $value\r\n".toByteArray(Charsets.ISO_8859_1))
            }
        }
        if (close) out.write("Connection: close\r\n".toByteArray(Charsets.ISO_8859_1))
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
                while (true) {
                    val trailer = readLine(input) ?: break
                    output.write("$trailer\r\n".toByteArray(Charsets.ISO_8859_1))
                    if (trailer.isEmpty()) break
                }
                output.flush()
                break
            }
            copyExact(input, output, size.toLong())
            readLine(input)
            output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
    }

    private fun tunnel(
        client: Socket,
        remote: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        remoteIn: InputStream,
        remoteOut: OutputStream,
    ) {
        val up = executor.submit {
            try {
                pump(clientIn, remoteOut)
            } finally {
                runCatching { remote.shutdownOutput() }
                runCatching { client.shutdownInput() }
            }
        }
        try {
            pump(remoteIn, clientOut)
        } finally {
            runCatching { client.shutdownOutput() }
            runCatching { remote.shutdownInput() }
            runCatching { up.get(1, TimeUnit.SECONDS) }
        }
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

    private fun hasExpectContinue(headers: List<Pair<String, String>>): Boolean =
        header(headers, "Expect")?.contains("100-continue", ignoreCase = true) == true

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

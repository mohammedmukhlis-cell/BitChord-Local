package com.music.bitchord

import com.music.bitchord.data.proxy.ProxyRouter
import com.music.bitchord.data.sources.LanCleartextBridge
import com.music.bitchord.data.sources.isLocalNetworkHost
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import kotlin.concurrent.thread

class LanCleartextBridgeTest {

    @Before
    fun startBridge() {
        LanCleartextBridge.allowLoopbackTargets = true
        LanCleartextBridge.start()
        assertTrue(LanCleartextBridge.isRunning)
    }

    @After
    fun resetBridgeFlags() {
        LanCleartextBridge.allowLoopbackTargets = false
    }

    @Test
    fun `wraps only local-network HTTP URLs`() {
        val local = okhttp3.HttpUrl.Builder()
            .scheme("http")
            .host("192.168.1.10")
            .port(8080)
            .addPathSegment("manifest.json")
            .build()
        val wrapped = LanCleartextBridge.wrap(local)
        assertNotNull(wrapped)
        assertEquals("127.0.0.1", wrapped!!.host)
        assertEquals(local.toString(), wrapped.queryParameter("u"))
        assertEquals(local, LanCleartextBridge.unwrap(wrapped))

        val publicHttp = local.newBuilder().host("example.com").build()
        assertNull(LanCleartextBridge.wrap(publicHttp))
        val https = local.newBuilder().scheme("https").build()
        assertNull(LanCleartextBridge.wrap(https))
        assertTrue(isLocalNetworkHost("10.0.0.5"))
        assertFalse(isLocalNetworkHost("example.com"))
    }

    @Test
    fun `rejects a missing token and a public target`() {
        LanCleartextBridge.allowLoopbackTargets = true
        val target = loopbackUrl(9, "/x")
        val wrapped = LanCleartextBridge.wrap(target)!!
        val badToken = wrapped.newBuilder().encodedPath("/not-the-token").build()
        assertNull(LanCleartextBridge.unwrap(badToken))
        val publicTarget = wrapped.newBuilder()
            .setQueryParameter("u", "http://example.com/secret")
            .build()
        assertNull(LanCleartextBridge.unwrap(publicTarget))
    }

    @Test
    fun `forwards a GET and a ranged GET`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                var range: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("Range:", ignoreCase = true)) range = line
                    if (line.isEmpty()) break
                }
                val body = if (range != null) "ab" else "bridge-ok"
                val status = if (range != null) "206 Partial Content" else "200 OK"
                val extra = if (range != null) "Content-Range: bytes 0-1/8\r\n" else ""
                val response = "HTTP/1.1 $status\r\n${extra}Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                socket.getOutputStream().write(response.toByteArray())
            }
        }
        try {
            val wrapped = LanCleartextBridge.wrap(loopbackUrl(server.localPort, "/hello"))!!
            OkHttpClient().newCall(Request.Builder().url(wrapped).build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("bridge-ok", response.body?.string())
            }
        } finally {
            server.close()
        }

        val ranged = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            ranged.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val body = "ab"
                socket.getOutputStream().write(
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-1/8\r\nContent-Length: 2\r\nConnection: close\r\n\r\n$body"
                        .toByteArray(),
                )
            }
        }
        try {
            val wrapped = LanCleartextBridge.wrap(loopbackUrl(ranged.localPort, "/song"))!!
            OkHttpClient().newCall(
                Request.Builder().url(wrapped).header("Range", "bytes=0-1").build(),
            ).execute().use { response ->
                assertEquals(206, response.code)
                assertEquals("ab", response.body?.string())
            }
        } finally {
            ranged.close()
        }
    }

    @Test
    fun `rewrites a relative redirect onto the bridge`() {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            server.accept().use { socket ->
                drain(socket)
                socket.getOutputStream().write(
                    "HTTP/1.1 302 Found\r\nLocation: /next\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                )
            }
            server.accept().use { socket ->
                drain(socket)
                val body = "redirected"
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                )
            }
        }
        try {
            val wrapped = LanCleartextBridge.wrap(loopbackUrl(server.localPort, "/start"))!!
            OkHttpClient().newCall(Request.Builder().url(wrapped).build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("redirected", response.body?.string())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `upgrades a websocket handshake and brackets IPv6 hosts`() {
        assertEquals("[fd12:3456::1]:8080", LanCleartextBridge.hostHeader(
            okhttp3.HttpUrl.Builder().scheme("http").host("fd12:3456::1").port(8080).build(),
        ))
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            server.accept().use { socket ->
                drain(socket)
                socket.getOutputStream().write(
                    "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray(),
                )
                socket.getOutputStream().flush()
                val buf = ByteArray(4)
                val n = socket.getInputStream().read(buf)
                if (n > 0) socket.getOutputStream().write(buf, 0, n)
            }
        }
        try {
            val wrapped = LanCleartextBridge.wrap(loopbackUrl(server.localPort, "/ws"))!!
            java.net.Socket("127.0.0.1", wrapped.port).use { client ->
                val out = client.getOutputStream()
                out.write(
                    "GET ${wrapped.encodedPath}?${wrapped.encodedQuery} HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
                        .toByteArray(),
                )
                out.flush()
                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                val status = reader.readLine()
                assertTrue(status.contains("101"))
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `loopback requests bypass a configured proxy`() {
        assertEquals(Proxy.NO_PROXY, ProxyRouter.proxyFor(URI("http://127.0.0.1:9/bridge")))
        assertEquals(Proxy.NO_PROXY, ProxyRouter.proxyFor(URI("http://localhost:9/bridge")))
    }

    private fun loopbackUrl(port: Int, path: String) = okhttp3.HttpUrl.Builder()
        .scheme("http")
        .host("127.0.0.1")
        .port(port)
        .encodedPath(path)
        .build()

    private fun drain(socket: java.net.Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
    }
}

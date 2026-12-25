package com.music.bitchord

import com.music.bitchord.data.sources.LanCleartextBridge
import com.music.bitchord.data.sources.isLocalNetworkHost
import okhttp3.OkHttpClient
import okhttp3.Request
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
import java.net.ServerSocket
import kotlin.concurrent.thread

class LanCleartextBridgeTest {

    @Before
    fun startBridge() {
        LanCleartextBridge.start()
        assertTrue(LanCleartextBridge.isRunning)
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
    fun `forwards a GET to a local HTTP server`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val body = "bridge-ok"
        thread(isDaemon = true) {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                socket.getOutputStream().write(response.toByteArray())
            }
        }
        try {
            val target = okhttp3.HttpUrl.Builder()
                .scheme("http")
                .host("127.0.0.1")
                .port(server.localPort)
                .addPathSegment("hello")
                .build()
            val wrapped = LanCleartextBridge.wrap(target)
            assertNotNull(wrapped)
            OkHttpClient().newCall(Request.Builder().url(wrapped!!).build()).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals(body, response.body?.string())
            }
        } finally {
            server.close()
        }
    }
}

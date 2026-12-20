package com.music.bitchord.ui.tv.auth

import android.content.Context
import android.util.Log
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

data class TvRemoteStatus(
    val isPlaying: Boolean,
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val currentPositionMs: Long,
    val durationMs: Long,
)

object TvAuthServer {

    private const val TAG = "TvAuthServer"
    private const val DEFAULT_PORT = 8765
    private const val MAX_REQUEST_BODY_BYTES = 64 * 1024
    private const val MAX_REQUEST_LINE_BYTES = 8 * 1024
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val SOCKET_TIMEOUT_MS = 10_000

    private var serverSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)
    @Volatile private var pairingToken = ""

    // Remote callbacks
    var statusProvider: (() -> TvRemoteStatus)? = null
    var onPlayPauseAction: (() -> Unit)? = null
    var onNextAction: (() -> Unit)? = null
    var onPreviousAction: (() -> Unit)? = null
    var onSeekAction: ((Long) -> Unit)? = null
    var onPlaySongAction: ((Song) -> Unit)? = null
    var onKeyAction: ((String) -> Unit)? = null

    fun getLocalIpAddress(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallbackIp: String? = null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) {
                            return host
                        }
                        if (fallbackIp == null) fallbackIp = host
                    }
                }
            }
            return fallbackIp
        } catch (e: Exception) {
            Log.w(TAG, "Failed to resolve local IP", e)
        }
        return null
    }

    suspend fun start(
        onCookieReceived: ((String) -> Unit)? = null,
    ): Pair<Int, String>? = withContext(Dispatchers.IO) {
        stop()

        val ip = getLocalIpAddress() ?: return@withContext null
        try {
            pairingToken = ByteArray(32).also { SecureRandom().nextBytes(it) }
                .joinToString("") { byte -> "%02x".format(byte) }
            val socket = try {
                ServerSocket(DEFAULT_PORT)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = socket
            isRunning.set(true)
            val port = socket.localPort

            Thread {
                while (isRunning.get() && !socket.isClosed) {
                    try {
                        val client = socket.accept()
                        handleClient(client, onCookieReceived)
                    } catch (e: Exception) {
                        if (!isRunning.get()) break
                    }
                }
            }.start()

            Pair(port, ip)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start TV server", e)
            null
        }
    }

    fun stop() {
        isRunning.set(false)
        pairingToken = ""
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(client: Socket, onCookieReceived: ((String) -> Unit)?) {
        Thread {
            try {
                client.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8), true)

                val requestLine = readHttpLine(input, MAX_REQUEST_LINE_BYTES)
                    ?: return@Thread
                val parts = requestLine.split(" ")
                if (parts.size < 2) {
                    sendErrorResponse(writer, 400, "Bad Request")
                    return@Thread
                }
                val method = parts[0]
                val rawPath = parts[1]
                val path = rawPath.substringBefore("?")
                val query = if (rawPath.contains("?")) rawPath.substringAfter("?") else ""

                var contentLength = 0
                var hasContentLength = false
                var headerPairingToken: String? = null
                var headerBytes = 0
                var line = readHttpLine(input, MAX_REQUEST_LINE_BYTES)
                while (line != null && line.isNotEmpty()) {
                    headerBytes += line.toByteArray(Charsets.UTF_8).size + 2
                    if (headerBytes > MAX_HEADER_BYTES) {
                        sendErrorResponse(writer, 431, "Request Header Fields Too Large")
                        return@Thread
                    }
                    val separator = line.indexOf(':')
                    if (separator <= 0) {
                        sendErrorResponse(writer, 400, "Bad Request")
                        return@Thread
                    }
                    val name = line.substring(0, separator).trim()
                    val value = line.substring(separator + 1).trim()
                    if (name.equals("Content-Length", ignoreCase = true)) {
                        if (hasContentLength) {
                            sendErrorResponse(writer, 400, "Bad Request")
                            return@Thread
                        }
                        val parsed = value.toIntOrNull()
                        if (parsed == null || parsed < 0 || parsed > MAX_REQUEST_BODY_BYTES) {
                            sendErrorResponse(writer, if (parsed != null && parsed > MAX_REQUEST_BODY_BYTES) 413 else 400,
                                if (parsed != null && parsed > MAX_REQUEST_BODY_BYTES) "Payload Too Large" else "Bad Request")
                            return@Thread
                        }
                        contentLength = parsed
                        hasContentLength = true
                    } else if (name.equals("X-Pairing-Token", ignoreCase = true)) {
                        if (headerPairingToken != null) {
                            sendErrorResponse(writer, 400, "Bad Request")
                            return@Thread
                        }
                        headerPairingToken = value
                    } else if (name.equals("Transfer-Encoding", ignoreCase = true)) {
                        sendErrorResponse(writer, 400, "Bad Request")
                        return@Thread
                    }
                    line = readHttpLine(input, MAX_REQUEST_LINE_BYTES)
                }

                if (line == null) {
                    sendErrorResponse(writer, 400, "Bad Request")
                    return@Thread
                }
                val bodyBytes = ByteArray(contentLength)
                if (contentLength > 0) {
                    var read = 0
                    while (read < contentLength) {
                        val count = input.read(bodyBytes, read, contentLength - read)
                        if (count <= 0) {
                            sendErrorResponse(writer, 400, "Bad Request")
                            return@Thread
                        }
                        read += count
                    }
                }
                val requestBody = bodyBytes.toString(Charsets.UTF_8)

                val stateChanging = (path == "/api/action" || path == "/api/play" || path == "/submit")
                if (stateChanging && method != "POST") {
                    sendErrorResponse(writer, 405, "Method Not Allowed")
                    return@Thread
                }
                if (stateChanging) {
                    val formToken = parseFormParam(requestBody, "pairingToken")
                    if (!isValidPairingToken(headerPairingToken ?: formToken)) {
                        sendErrorResponse(writer, 403, "Forbidden")
                        return@Thread
                    }
                }

                when {
                    // 1. API: Get Current Status
                    path == "/api/status" -> {
                        val status = statusProvider?.invoke() ?: TvRemoteStatus(false, "No Song Playing", "BitChord TV", null, 0, 0)
                        val json = JSONObject().apply {
                            put("isPlaying", status.isPlaying)
                            put("title", status.title)
                            put("artist", status.artist)
                            put("artworkUrl", status.artworkUrl ?: "")
                            put("currentPositionMs", status.currentPositionMs)
                            put("durationMs", status.durationMs)
                        }
                        sendJsonResponse(writer, json.toString())
                    }

                    // 2. API: Control Playback Actions
                    path == "/api/action" -> {
                        val action = if (method == "POST") {
                            parseFormParam(requestBody, "action") ?: parseQueryParam(query, "action")
                        } else {
                            parseQueryParam(query, "action")
                        }

                        when (action) {
                            "play", "pause", "play_pause" -> onPlayPauseAction?.invoke()
                            "next" -> onNextAction?.invoke()
                            "prev", "previous" -> onPreviousAction?.invoke()
                            "seek" -> {
                                val ms = (parseFormParam(requestBody, "ms") ?: parseQueryParam(query, "ms"))?.toLongOrNull() ?: 0L
                                onSeekAction?.invoke(ms)
                            }
                            "key_up", "key_down", "key_left", "key_right", "key_select", "key_back" -> {
                                onKeyAction?.invoke(action)
                            }
                        }
                        sendJsonResponse(writer, """{"success":true}""")
                    }

                    // 3. API: Search Music from Phone
                    path == "/api/search" -> {
                        val q = parseQueryParam(query, "q") ?: ""
                        if (q.isBlank()) {
                            sendJsonResponse(writer, "[]")
                        } else {
                            val results = runBlocking(Dispatchers.IO) {
                                YtMusicRepository.search(q, SearchFilter.SONGS).getOrDefault(emptyList())
                            }
                            val arr = JSONArray()
                            results.take(15).forEach { item ->
                                val song = (item as? SearchResult.Track)?.song
                                if (song != null) {
                                    val itemObj = JSONObject().apply {
                                        put("videoId", song.videoId)
                                        put("title", song.title)
                                        put("subtitle", song.artist)
                                        put("thumbnailUrl", song.thumbnailUrl ?: "")
                                    }
                                    arr.put(itemObj)
                                }
                            }
                            sendJsonResponse(writer, arr.toString())
                        }
                    }

                    // 4. API: Play Song from Phone Search
                    path == "/api/play" -> {
                        val videoId = parseFormParam(requestBody, "videoId") ?: parseQueryParam(query, "videoId")
                        val title = parseFormParam(requestBody, "title") ?: parseQueryParam(query, "title") ?: "Track"
                        val artist = parseFormParam(requestBody, "artist") ?: parseQueryParam(query, "artist") ?: ""
                        val thumb = parseFormParam(requestBody, "thumbnailUrl") ?: parseQueryParam(query, "thumbnailUrl")

                        if (!videoId.isNullOrBlank()) {
                            val song = Song(videoId = videoId, title = title, artist = artist, thumbnailUrl = thumb)
                            onPlaySongAction?.invoke(song)
                        }
                        sendJsonResponse(writer, """{"success":true}""")
                    }

                    // 5. Auth Cookie Submission
                    path == "/submit" && method == "POST" -> {
                        val cookieValue = parseCookieFromBody(requestBody)
                        if (!cookieValue.isNullOrBlank()) {
                            onCookieReceived?.invoke(cookieValue)
                            sendHtmlResponse(writer, getSuccessHtml())
                        } else {
                            sendHtmlResponse(writer, getAuthHtml(error = "No cookie detected. Please follow the instructions."))
                        }
                    }

                    // 6. Mobile Web Remote Control Page (/remote)
                    path == "/remote" -> {
                        sendHtmlResponse(writer, getRemoteControlHtml(pairingToken))
                    }

                    // 7. Default Landing & Auth Page (/)
                    else -> {
                        sendHtmlResponse(writer, getAuthHtml(pairingToken = pairingToken))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Client error in TvAuthServer", e)
            } finally {
                try { client.close() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun sendJsonResponse(writer: PrintWriter, json: String) {
        writer.print("HTTP/1.1 200 OK\r\n")
        writer.print("Content-Type: application/json; charset=utf-8\r\n")
        writer.print("Cache-Control: no-store\r\n")
        writer.print("Content-Length: ${json.toByteArray(Charsets.UTF_8).size}\r\n")
        writer.print("\r\n")
        writer.print(json)
        writer.flush()
    }

    private fun sendHtmlResponse(writer: PrintWriter, html: String) {
        writer.print("HTTP/1.1 200 OK\r\n")
        writer.print("Content-Type: text/html; charset=utf-8\r\n")
        writer.print("Cache-Control: no-store\r\n")
        writer.print("Content-Length: ${html.toByteArray(Charsets.UTF_8).size}\r\n")
        writer.print("\r\n")
        writer.print(html)
        writer.flush()
    }

    private fun sendErrorResponse(writer: PrintWriter, status: Int, reason: String) {
        val body = reason.toByteArray(Charsets.UTF_8)
        writer.print("HTTP/1.1 $status $reason\r\n")
        writer.print("Content-Type: text/plain; charset=utf-8\r\n")
        writer.print("Connection: close\r\n")
        writer.print("Content-Length: ${body.size}\r\n\r\n")
        writer.print(reason)
        writer.flush()
    }

    private fun readHttpLine(input: BufferedInputStream, maxBytes: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= maxBytes) {
            val next = input.read()
            if (next < 0) return if (bytes.size() == 0) null else throw IllegalArgumentException("Incomplete HTTP line")
            if (next == '\n'.code) {
                val line = bytes.toByteArray()
                val length = if (line.isNotEmpty() && line.last() == '\r'.code.toByte()) line.size - 1 else line.size
                return line.copyOf(length).toString(Charsets.UTF_8)
            }
            bytes.write(next)
        }
        throw IllegalArgumentException("HTTP line too long")
    }

    private fun isValidPairingToken(candidate: String?): Boolean {
        val expected = pairingToken
        if (expected.isEmpty() || candidate.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8),
        )
    }

    private fun parseFormParam(body: String, param: String): String? {
        val pairs = body.split("&")
        for (pair in pairs) {
            val idx = pair.indexOf("=")
            if (idx > 0) {
                val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                if (key == param) {
                    return URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }
            }
        }
        return null
    }

    private fun parseQueryParam(query: String, param: String): String? {
        return parseFormParam(query, param)
    }

    private fun parseCookieFromBody(body: String): String? {
        if (body.startsWith("cookie=")) {
            val raw = body.substring("cookie=".length)
            return try {
                URLDecoder.decode(raw, "UTF-8").trim()
            } catch (_: Exception) {
                raw.trim()
            }
        }
        val pairs = body.split("&")
        for (pair in pairs) {
            val idx = pair.indexOf("=")
            if (idx > 0) {
                val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8").trim()
                if (key == "cookie" && value.isNotBlank()) {
                    return value
                }
            }
        }
        return null
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HTML Templates: Apple TV Mobile Remote & Google Sign-In Pages
    // ─────────────────────────────────────────────────────────────────────────

    private fun getRemoteControlHtml(pairingToken: String): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
<title>BitChord TV • Mobile Remote</title>
<style>
* { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
body { background: #08080B; color: #FFF; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", sans-serif; min-height: 100vh; padding: 18px; display: flex; flex-direction: column; align-items: center; }
.header { display: flex; align-items: center; gap: 10px; width: 100%; max-width: 400px; padding: 10px 0 16px; }
.logo-badge { width: 34px; height: 34px; border-radius: 50%; background: #FA2D48; display: flex; align-items: center; justify-content: center; font-size: 18px; }
.header h1 { font-size: 20px; font-weight: 800; letter-spacing: -0.4px; }
.card { width: 100%; max-width: 400px; background: rgba(255,255,255,0.08); border: 1px solid rgba(255,255,255,0.12); border-radius: 24px; padding: 20px; margin-bottom: 16px; backdrop-filter: blur(20px); }
.now-playing { display: flex; gap: 14px; align-items: center; margin-bottom: 14px; }
.art { width: 68px; height: 68px; border-radius: 14px; background: #222; object-fit: cover; box-shadow: 0 8px 20px rgba(0,0,0,0.5); }
.info { flex: 1; min-width: 0; }
.title { font-size: 16px; font-weight: 700; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.artist { font-size: 13px; color: #A0A0AB; margin-top: 3px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.progress-bar { width: 100%; height: 6px; background: rgba(255,255,255,0.2); border-radius: 3px; position: relative; margin: 12px 0 6px; cursor: pointer; }
.progress-fill { height: 100%; background: #FA2D48; border-radius: 3px; width: 0%; transition: width 0.3s linear; }
.time-row { display: flex; justify-content: space-between; font-size: 11px; color: #888; }
.transport-row { display: flex; justify-content: center; align-items: center; gap: 20px; margin-top: 14px; }
.btn { border: none; outline: none; background: rgba(255,255,255,0.15); color: #FFF; border-radius: 50%; width: 50px; height: 50px; display: flex; align-items: center; justify-content: center; font-size: 20px; cursor: pointer; active { transform: scale(0.92); } }
.btn-play { width: 64px; height: 64px; background: #FA2D48; font-size: 26px; box-shadow: 0 4px 18px rgba(250,45,72,0.4); }
.dpad-card { width: 100%; max-width: 400px; display: flex; flex-direction: column; align-items: center; gap: 8px; margin-bottom: 16px; }
.dpad-row { display: flex; gap: 8px; }
.dpad-btn { width: 72px; height: 54px; border-radius: 14px; background: rgba(255,255,255,0.1); border: 1px solid rgba(255,255,255,0.15); color: #FFF; font-size: 16px; font-weight: bold; cursor: pointer; }
.dpad-ok { background: #FA2D48; border-color: #FA2D48; }
.search-card { width: 100%; max-width: 400px; }
.search-input { width: 100%; height: 44px; border-radius: 14px; background: rgba(255,255,255,0.12); border: 1px solid rgba(255,255,255,0.18); color: #FFF; padding: 0 14px; font-size: 15px; outline: none; }
.search-results { margin-top: 10px; max-height: 220px; overflow-y: auto; }
.result-item { display: flex; align-items: center; gap: 10px; padding: 8px; border-radius: 10px; cursor: pointer; margin-bottom: 4px; }
.result-item:hover { background: rgba(255,255,255,0.1); }
.result-thumb { width: 40px; height: 40px; border-radius: 8px; object-fit: cover; }
.result-text { flex: 1; min-width: 0; }
.result-title { font-size: 13px; font-weight: bold; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.result-sub { font-size: 11px; color: #888; }
</style>
</head>
<body>
<div class="header">
  <div class="logo-badge">♪</div>
  <h1>BitChord TV Remote</h1>
</div>

<div class="card">
  <div class="now-playing">
    <img id="trackArt" class="art" src="" style="display:none;" />
    <div class="info">
      <div id="trackTitle" class="title">Loading TV...</div>
      <div id="trackArtist" class="artist">Connecting to BitChord TV</div>
    </div>
  </div>
  <div class="progress-bar" id="pBar" onclick="handleSeek(event)">
    <div class="progress-fill" id="pFill"></div>
  </div>
  <div class="time-row">
    <span id="tElapsed">0:00</span>
    <span id="tRemain">-0:00</span>
  </div>
  <div class="transport-row">
    <button class="btn" onclick="sendAction('prev')">⏮</button>
    <button class="btn btn-play" id="playBtn" onclick="sendAction('play_pause')">▶</button>
    <button class="btn" onclick="sendAction('next')">⏭</button>
  </div>
</div>

<div class="card dpad-card">
  <div class="dpad-row"><button class="dpad-btn" onclick="sendAction('key_up')">▲</button></div>
  <div class="dpad-row">
    <button class="dpad-btn" onclick="sendAction('key_left')">◀</button>
    <button class="dpad-btn dpad-ok" onclick="sendAction('key_select')">OK</button>
    <button class="dpad-btn" onclick="sendAction('key_right')">▶</button>
  </div>
  <div class="dpad-row"><button class="dpad-btn" onclick="sendAction('key_down')">▼</button></div>
  <div class="dpad-row" style="margin-top: 6px;">
    <button class="dpad-btn" style="width: 110px;" onclick="sendAction('key_back')">Back</button>
  </div>
</div>

<div class="card search-card">
  <input type="text" class="search-input" id="sQuery" placeholder="Search song to play on TV..." onkeydown="if(event.key==='Enter')searchMusic()" />
  <div class="search-results" id="sResults"></div>
</div>

<script>
const pairingToken = '$pairingToken';
let dur = 0;
function fmtTime(ms) {
  if (ms <= 0) return "0:00";
  let s = Math.floor(ms / 1000), m = Math.floor(s / 60), r = s % 60;
  return m + ":" + (r < 10 ? "0" : "") + r;
}
function updateStatus() {
  fetch('/api/status').then(r => r.json()).then(data => {
    document.getElementById('trackTitle').innerText = data.title || "No Song Playing";
    document.getElementById('trackArtist').innerText = data.artist || "BitChord TV";
    let art = document.getElementById('trackArt');
    if (data.artworkUrl) { art.src = data.artworkUrl; art.style.display = 'block'; } else { art.style.display = 'none'; }
    document.getElementById('playBtn').innerText = data.isPlaying ? '❚❚' : '▶';
    dur = data.durationMs || 1;
    let pos = data.currentPositionMs || 0;
    let pct = Math.min(100, Math.max(0, (pos / dur) * 100));
    document.getElementById('pFill').style.width = pct + '%';
    document.getElementById('tElapsed').innerText = fmtTime(pos);
    document.getElementById('tRemain').innerText = '-' + fmtTime(Math.max(0, dur - pos));
  }).catch(() => {});
}
function sendAction(act, extra = '') {
  fetch('/api/action?action=' + act + extra, { method: 'POST', headers: { 'X-Pairing-Token': pairingToken } });
  setTimeout(updateStatus, 150);
}
function handleSeek(e) {
  let rect = document.getElementById('pBar').getBoundingClientRect();
  let pct = (e.clientX - rect.left) / rect.width;
  let targetMs = Math.floor(pct * dur);
  sendAction('seek', '&ms=' + targetMs);
}
function searchMusic() {
  let q = document.getElementById('sQuery').value;
  if (!q) return;
  fetch('/api/search?q=' + encodeURIComponent(q)).then(r => r.json()).then(items => {
    let container = document.getElementById('sResults');
    while (container.firstChild) container.removeChild(container.firstChild);
    items.forEach(item => {
      let div = document.createElement('div');
      div.className = 'result-item';
      let image = document.createElement('img');
      image.className = 'result-thumb';
      if (item.thumbnailUrl) {
        try {
          let thumbnail = new URL(item.thumbnailUrl, window.location.href);
          if (thumbnail.protocol === 'http:' || thumbnail.protocol === 'https:') image.src = thumbnail.href;
        } catch (_) {}
      }
      let text = document.createElement('div');
      text.className = 'result-text';
      let title = document.createElement('div');
      title.className = 'result-title';
      title.textContent = item.title || '';
      let subtitle = document.createElement('div');
      subtitle.className = 'result-sub';
      subtitle.textContent = item.subtitle || '';
      text.appendChild(title);
      text.appendChild(subtitle);
      div.appendChild(image);
      div.appendChild(text);
      div.onclick = () => {
        fetch('/api/play?videoId=' + encodeURIComponent(item.videoId) + '&title=' + encodeURIComponent(item.title) + '&artist=' + encodeURIComponent(item.subtitle) + '&thumbnailUrl=' + encodeURIComponent(item.thumbnailUrl), { method: 'POST', headers: { 'X-Pairing-Token': pairingToken } });
        let message = document.createElement('div');
        message.style.cssText = 'padding:10px;text-align:center;color:#00E5FF;';
        message.textContent = 'Playing ' + (item.title || '') + ' on TV!';
        while (container.firstChild) container.removeChild(container.firstChild);
        container.appendChild(message);
      };
      container.appendChild(div);
    });
  });
}
setInterval(updateStatus, 1200);
updateStatus();
</script>
</body>
</html>
""".trimIndent()

    private fun getAuthHtml(error: String? = null, pairingToken: String = this.pairingToken): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>BitChord TV • 1-Tap Sign In</title>
<style>
* { box-sizing: border-box; margin: 0; padding: 0; }
body { background: #08080B; color: #FFF; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", sans-serif; padding: 24px 16px; display: flex; flex-direction: column; align-items: center; }
.card { width: 100%; max-width: 460px; background: rgba(255,255,255,0.08); border: 1px solid rgba(255,255,255,0.14); border-radius: 24px; padding: 24px; margin-bottom: 20px; backdrop-filter: blur(24px); }
.btn-google { width: 100%; height: 52px; background: #FFFFFF; color: #000; border: none; border-radius: 16px; font-size: 16px; font-weight: 700; cursor: pointer; text-decoration: none; display: flex; align-items: center; justify-content: center; gap: 10px; margin-top: 14px; box-shadow: 0 4px 16px rgba(255,255,255,0.15); }
.btn-primary { width: 100%; height: 50px; background: #FA2D48; color: #FFF; border: none; border-radius: 14px; font-size: 16px; font-weight: bold; cursor: pointer; text-decoration: none; display: flex; align-items: center; justify-content: center; margin-top: 12px; }
.btn-secondary { width: 100%; height: 48px; background: rgba(255,255,255,0.14); color: #FFF; border: none; border-radius: 14px; font-size: 15px; font-weight: 600; cursor: pointer; text-decoration: none; display: flex; align-items: center; justify-content: center; margin-top: 12px; }
textarea { width: 100%; height: 90px; background: rgba(0,0,0,0.5); border: 1px solid rgba(255,255,255,0.2); border-radius: 14px; color: #FFF; padding: 12px; font-size: 13px; font-family: monospace; margin-top: 10px; outline: none; }
.step-box { background: rgba(255,255,255,0.05); border-radius: 14px; padding: 14px; margin-top: 14px; font-size: 13px; line-height: 1.5; color: #DDD; }
</style>
</head>
<body>
<div class="card" style="text-align: center;">
  <div style="width: 52px; height: 52px; border-radius: 50%; background: #FA2D48; margin: 0 auto 12px; display: flex; align-items: center; justify-content: center; font-size: 24px;">♪</div>
  <h1 style="font-size: 22px; font-weight: 800; margin-bottom: 6px;">Sign In to BitChord TV</h1>
  <p style="font-size: 14px; color: #A0A0AB;">Fast & easy login from your mobile phone</p>

  <div class="step-box" style="text-align: left; margin-top: 18px;">
    <strong>Option 1 (Fastest):</strong>
    <ol style="margin-left: 18px; margin-top: 6px;">
      <li>Tap the button below to open YouTube Music in your browser.</li>
      <li>Sign in with your Google Account if not already logged in.</li>
      <li>Return here and paste your cookie, or use the 1-click script to log in automatically!</li>
    </ol>
  </div>

  <a href="https://music.youtube.com" target="_blank" class="btn-google">
    <svg width="20" height="20" viewBox="0 0 24 24"><path fill="#4285F4" d="M23.745 12.27c0-.7-.06-1.4-.19-2.07H12v4.51h6.6c-.29 1.52-1.14 2.82-2.4 3.68v3.05h3.88c2.27-2.09 3.66-5.17 3.66-9.17z"/><path fill="#34A853" d="M12 24c3.24 0 5.95-1.08 7.93-2.91l-3.88-3.05c-1.08.72-2.45 1.16-4.05 1.16-3.12 0-5.77-2.1-6.72-4.93H1.25v3.15C3.26 21.36 7.34 24 12 24z"/><path fill="#FBBC05" d="M5.28 14.27c-.25-.72-.38-1.49-.38-2.27s.13-1.55.38-2.27V6.58H1.25C.45 8.18 0 9.99 0 12s.45 3.82 1.25 5.42l4.03-3.15z"/><path fill="#EA4335" d="M12 4.75c1.77 0 3.35.61 4.6 1.8l3.42-3.42C17.95 1.19 15.24 0 12 0 7.34 0 3.26 2.64 1.25 6.58l4.03 3.15c.95-2.83 3.6-4.98 6.72-4.98z"/></svg>
    Open YouTube Music on Phone
  </a>
</div>

<div class="card">
  <h2 style="font-size: 17px; font-weight: bold; margin-bottom: 8px;">Direct Session Submission</h2>
  <p style="font-size: 13px; color: #AAA; line-height: 1.4;">Paste your YouTube Music session cookie / headers to immediately log in on TV:</p>
  ${if (error != null) "<div style='color:#FF375F;font-size:13px;margin-top:8px;'>$error</div>" else ""}
  <form action="/submit" method="POST">
    <input type="hidden" name="pairingToken" value="$pairingToken" />
    <textarea name="cookie" placeholder="Paste SAPISID / Session Cookie here..."></textarea>
    <button type="submit" class="btn-primary">Connect Account to TV</button>
  </form>
</div>
</body>
</html>
""".trimIndent()

    private fun getSuccessHtml(): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>BitChord TV • Connected</title>
<style>
body { background: #08080B; color: #FFF; font-family: -apple-system, sans-serif; display: flex; flex-direction: column; align-items: center; justify-content: center; min-height: 100vh; padding: 20px; text-align: center; }
.card { background: rgba(255,255,255,0.08); border: 1px solid rgba(255,255,255,0.15); border-radius: 24px; padding: 32px; max-width: 380px; }
.btn { display: inline-block; background: #FA2D48; color: #FFF; padding: 12px 24px; border-radius: 14px; text-decoration: none; font-weight: bold; margin-top: 18px; }
</style>
</head>
<body>
<div class="card">
  <div style="font-size: 48px; margin-bottom: 12px;">✅</div>
  <h1 style="font-size: 22px; font-weight: bold; margin-bottom: 8px;">Paired Successfully!</h1>
  <p style="font-size: 14px; color: #AAA;">Your BitChord TV is now connected. You can now use the mobile remote to control playback.</p>
  <a href="/remote" class="btn">📱 Open TV Remote</a>
</div>
</body>
</html>
""".trimIndent()
}

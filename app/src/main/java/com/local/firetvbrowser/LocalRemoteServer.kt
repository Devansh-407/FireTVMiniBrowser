package com.local.firetvbrowser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class LocalRemoteServer(
    private val port: Int = 8080,
    private val udpMousePort: Int = 8081,
    private val castPort: Int = 8082,
    private val audioCastPort: Int = 8083,
    private val listener: RemoteActionListener
) {

    interface RemoteActionListener {
        fun getStateJson(): JSONObject
        fun onNavigate(urlOrQuery: String, openNewTab: Boolean)
        fun onKeyAction(action: String)
        fun onAddShortcut(label: String, url: String)
        fun onRemoveShortcut(index: Int)
        fun onVoiceText(text: String)
        fun onTypeText(text: String, submit: Boolean)
        fun onMouseEvent(dx: Float, dy: Float, click: Boolean, scrollY: Int)
        fun onCastFrame(bitmap: Bitmap)
        fun onCastStopped()
    }

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var castServerSocket: ServerSocket? = null
    private var audioCastServerSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private val executor = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        running = true
        // Reliable HTTP server for buttons, tabs, links, voice, shortcuts, and state
        executor.execute {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    executor.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on stop()
            }
        }
        // Ultra-low-latency UDP channel for 60fps real-time phone mousepad movement
        executor.execute {
            try {
                val sock = DatagramSocket(udpMousePort)
                udpSocket = sock
                val buf = ByteArray(128)
                while (running) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    if (msg.startsWith("M:")) {
                        val parts = msg.substring(2).split(",")
                        if (parts.size >= 2) {
                            val dx = parts[0].toFloatOrNull() ?: 0f
                            val dy = parts[1].toFloatOrNull() ?: 0f
                            if (dx != 0f || dy != 0f) {
                                listener.onMouseEvent(dx, dy, click = false, scrollY = 0)
                            }
                        }
                    } else if (msg == "C") {
                        listener.onMouseEvent(0f, 0f, click = true, scrollY = 0)
                    } else if (msg.startsWith("S:")) {
                        val sy = msg.substring(2).toIntOrNull() ?: 0
                        if (sy != 0) {
                            listener.onMouseEvent(0f, 0f, click = false, scrollY = sy)
                        }
                    }
                }
            } catch (_: Exception) {
                // Socket closed on stop()
            }
        }
        // Dedicated TCP stream receiver for Phone-to-FireTV Screen Cast (port 8082)
        executor.execute {
            try {
                val cs = ServerSocket(castPort)
                castServerSocket = cs
                while (running) {
                    val client = cs.accept()
                    executor.execute { handleCastClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on stop()
            }
        }
        // Dedicated TCP PCM audio receiver for Phone-to-FireTV Cast Audio (port 8083)
        executor.execute {
            try {
                val acs = ServerSocket(audioCastPort)
                audioCastServerSocket = acs
                while (running) {
                    val client = acs.accept()
                    executor.execute { handleAudioCastClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on stop()
            }
        }
    }

    private fun handleAudioCastClient(socket: Socket) {
        var track: AudioTrack? = null
        try {
            socket.use { s ->
                s.tcpNoDelay = true
                s.soTimeout = 0
                val sampleRate = 44100
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                track?.play()
                val input = s.getInputStream()
                val buf = ByteArray(4096)
                while (running) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    track?.write(buf, 0, n)
                }
            }
        } catch (_: Exception) {
            // Audio stream ended
        } finally {
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }

    private fun handleCastClient(socket: Socket) {
        try {
            socket.use { s ->
                s.tcpNoDelay = true
                // No read timeout: static phone screens don't emit new frames every second,
                // so a 10s timeout would wrongly disconnect the cast while reading/paused!
                s.soTimeout = 0
                val dis = DataInputStream(s.getInputStream())
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                while (running) {
                    val frameLen = dis.readInt()
                    if (frameLen <= 0 || frameLen > 4_000_000) break
                    val frameBytes = ByteArray(frameLen)
                    dis.readFully(frameBytes)
                    val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, frameLen, opts)
                    if (bmp != null) {
                        listener.onCastFrame(bmp)
                    }
                }
            }
        } catch (_: Exception) {
            // Phone stopped casting or disconnected
        } finally {
            listener.onCastStopped()
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        try {
            castServerSocket?.close()
        } catch (_: Exception) {
        }
        try {
            audioCastServerSocket?.close()
        } catch (_: Exception) {
        }
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        castServerSocket = null
        audioCastServerSocket = null
        udpSocket = null
    }

    fun getLocalUrl(): String {
        val ip = getLocalIpAddress() ?: "FIRE_TV_IP"
        return "http://$ip:$port"
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val out = s.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullPath = parts[1]

            // Read headers
            var contentLength = 0
            var line: String?
            while (reader.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                if (line!!.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line!!.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            // Read optional body
            val body = if (contentLength > 0 && contentLength < 65536) {
                val buf = CharArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = reader.read(buf, readTotal, contentLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                String(buf, 0, readTotal)
            } else {
                ""
            }

            val path = fullPath.substringBefore("?")
            val query = fullPath.substringAfter("?", "")

            when {
                method == "GET" && path == "/" -> {
                    writeResponse(out, 200, "text/html; charset=utf-8", MOBILE_HTML)
                }
                method == "GET" && path == "/manifest.json" -> {
                    writeResponse(out, 200, "application/json", MANIFEST_JSON)
                }
                method == "GET" && path == "/api/state" -> {
                    writeResponse(out, 200, "application/json", listener.getStateJson().toString())
                }
                method == "POST" && path == "/api/key" -> {
                    val action = extractJsonOrParam(body, query, "action")
                    if (action.isNotBlank()) listener.onKeyAction(action)
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                method == "POST" && path == "/api/open" -> {
                    val url = extractJsonOrParam(body, query, "url")
                    val newTab = extractJsonOrParam(body, query, "newTab") == "true"
                    if (url.isNotBlank()) listener.onNavigate(url, newTab)
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                method == "POST" && path == "/api/voice" -> {
                    val text = extractJsonOrParam(body, query, "text")
                    if (text.isNotBlank()) listener.onVoiceText(text)
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                method == "POST" && path == "/api/type" -> {
                    val text = extractJsonOrParam(body, query, "text")
                    val submit = extractJsonOrParam(body, query, "submit") == "true"
                    if (text.isNotBlank()) listener.onTypeText(text, submit)
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                method == "POST" && path == "/api/shortcut/add" -> {
                    val label = extractJsonOrParam(body, query, "label")
                    val url = extractJsonOrParam(body, query, "url")
                    if (label.isNotBlank() && url.isNotBlank()) {
                        listener.onAddShortcut(label, url)
                    }
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                method == "POST" && path == "/api/shortcut/delete" -> {
                    val idx = extractJsonOrParam(body, query, "index").toIntOrNull()
                    if (idx != null) listener.onRemoveShortcut(idx)
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                method == "POST" && path == "/api/mouse" -> {
                    val dx = extractJsonOrParam(body, query, "dx").toFloatOrNull() ?: 0f
                    val dy = extractJsonOrParam(body, query, "dy").toFloatOrNull() ?: 0f
                    val click = extractJsonOrParam(body, query, "click") == "true"
                    val scrollY = extractJsonOrParam(body, query, "scrollY").toIntOrNull() ?: 0
                    listener.onMouseEvent(dx, dy, click, scrollY)
                    writeResponse(out, 200, "application/json", """{"ok":true}""")
                }
                else -> {
                    writeResponse(out, 404, "text/plain", "Not Found")
                }
            }
            }
        } catch (_: Exception) {
            // Ignore dropped/malformed client requests so the TV app never crashes
        }
    }

    private fun extractJsonOrParam(body: String, query: String, key: String): String {
        if (body.trimStart().startsWith("{")) {
            return try {
                val obj = JSONObject(body)
                if (obj.has(key)) obj.opt(key)?.toString().orEmpty() else ""
            } catch (_: Exception) {
                ""
            }
        }
        val combined = listOf(body, query).filter { it.isNotBlank() }.joinToString("&")
        for (pair in combined.split("&")) {
            val k = pair.substringBefore("=")
            if (k == key) {
                return try {
                    URLDecoder.decode(pair.substringAfter("=", ""), "UTF-8")
                } catch (_: Exception) {
                    ""
                }
            }
        }
        return ""
    }

    private fun writeResponse(out: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val status = if (code == 200) "OK" else "Not Found"
        val header = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val MANIFEST_JSON = JSONObject()
            .put("name", "Fire TV Remote")
            .put("short_name", "TV Remote")
            .put("display", "standalone")
            .put("background_color", "#0f172a")
            .put("theme_color", "#1d4ed8")
            .put("start_url", "/")
            .toString()

        private val MOBILE_HTML = """
<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
  <meta name="theme-color" content="#1d4ed8" />
  <meta name="apple-mobile-web-app-capable" content="yes" />
  <link rel="manifest" href="/manifest.json" />
  <title>Fire TV Remote</title>
  <style>
    * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
    body { margin: 0; font-family: system-ui, -apple-system, sans-serif; background: #0f172a; color: #f8fafc; padding: 12px; }
    h1 { font-size: 18px; margin: 0 0 4px; }
    .sub { font-size: 12px; color: #94a3b8; margin-bottom: 12px; word-break: break-all; }
    .card { background: #1e293b; border-radius: 12px; padding: 12px; margin-bottom: 12px; }
    .row { display: flex; gap: 8px; margin-bottom: 8px; }
    .row:last-child { margin-bottom: 0; }
    input { width: 100%; background: #0f172a; color: #fff; border: 1px solid #334155; border-radius: 8px; padding: 10px; font-size: 14px; }
    button { flex: 1; background: #334155; color: #fff; border: none; border-radius: 10px; padding: 12px 8px; font-size: 14px; font-weight: 600; cursor: pointer; }
    button:active { transform: scale(0.97); opacity: 0.9; }
    .primary { background: #2563eb; }
    .danger { background: #dc2626; }
    .dpad { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; max-width: 260px; margin: 0 auto; }
    .dpad button { height: 54px; font-size: 18px; }
    .shortcut-item { display: flex; gap: 6px; margin-bottom: 6px; align-items: center; }
    .shortcut-item button.open { flex: 1; text-align: left; background: #0f172a; border: 1px solid #334155; }
    .shortcut-item button.del { flex: 0 0 42px; background: #7f1d1d; }
    .small { font-size: 12px; color: #94a3b8; margin-bottom: 6px; }
    .tabs-info { font-size: 12px; color: #60a5fa; margin-bottom: 8px; }
  </style>
</head>
<body>
  <h1>Fire TV Mini Browser Remote</h1>
  <div class="sub" id="status">Connecting...</div>

  <div class="card">
    <div class="small">Open Link or Search on Fire TV</div>
    <div class="row"><input id="urlInput" type="text" placeholder="Paste https://... or type search" /></div>
    <div class="row">
      <button class="primary" onclick="openUrl(false)">Go Here</button>
      <button class="primary" onclick="openUrl(true)">+ New Tab</button>
    </div>
    <div class="row">
      <button onclick="sendVoice()">Send Text / Voice to Search</button>
    </div>
  </div>

  <div class="card">
    <div class="tabs-info" id="tabsInfo">Tabs: -</div>
    <div class="row">
      <button onclick="key('prev_tab')">◀ Prev Tab</button>
      <button onclick="key('next_tab')">Next Tab ▶</button>
    </div>
    <div class="row">
      <button onclick="key('new_tab')">+ New Tab</button>
      <button class="danger" onclick="key('close_tab')">Close Tab ×</button>
    </div>
  </div>

  <div class="card">
    <div class="dpad">
      <div></div>
      <button onclick="key('up')">▲</button>
      <div></div>
      <button onclick="key('left')">◀</button>
      <button class="primary" onclick="key('ok')">OK</button>
      <button onclick="key('right')">▶</button>
      <div></div>
      <button onclick="key('down')">▼</button>
      <div></div>
    </div>
    <div class="row" style="margin-top:10px;">
      <button onclick="key('back')">Back</button>
      <button onclick="key('reload')">Reload</button>
      <button onclick="key('home')">Home</button>
    </div>
    <div class="row">
      <button onclick="key('cursor')">Cursor</button>
      <button onclick="key('voice')">TV Mic</button>
      <button onclick="key('overlay')">Overlay</button>
    </div>
  </div>

  <div class="card">
    <div class="small">Shortcuts (tap to open on TV)</div>
    <div id="shortcuts"></div>
    <div class="row" style="margin-top:8px;">
      <input id="scLabel" type="text" placeholder="Name" />
      <input id="scUrl" type="text" placeholder="https://..." />
    </div>
    <div class="row">
      <button class="primary" onclick="addShortcut()">+ Add Shortcut</button>
    </div>
  </div>

  <script>
    async function post(path, data) {
      await fetch(path, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(data || {})
      });
      setTimeout(refresh, 350);
    }
    function key(action) { post('/api/key', { action }); }
    function openUrl(newTab) {
      const url = document.getElementById('urlInput').value.trim();
      if (!url) return;
      post('/api/open', { url, newTab });
      document.getElementById('urlInput').value = '';
    }
    function sendVoice() {
      const text = document.getElementById('urlInput').value.trim();
      if (!text) { key('voice'); return; }
      post('/api/voice', { text });
      document.getElementById('urlInput').value = '';
    }
    function addShortcut() {
      const label = document.getElementById('scLabel').value.trim();
      const url = document.getElementById('scUrl').value.trim();
      if (!label || !url) return;
      post('/api/shortcut/add', { label, url });
      document.getElementById('scLabel').value = '';
      document.getElementById('scUrl').value = '';
    }
    async function refresh() {
      try {
        const res = await fetch('/api/state');
        const st = await res.json();
        document.getElementById('status').textContent = (st.title || 'Ready') + ' — ' + (st.url || '');
        document.getElementById('tabsInfo').textContent =
          'Tab ' + (st.activeTab + 1) + ' of ' + st.tabCount + (st.cursor ? '  •  Cursor ON' : '');
        const box = document.getElementById('shortcuts');
        box.innerHTML = '';
        (st.shortcuts || []).forEach((s, i) => {
          const row = document.createElement('div');
          row.className = 'shortcut-item';
          const openBtn = document.createElement('button');
          openBtn.className = 'open';
          openBtn.textContent = s.label;
          openBtn.onclick = () => post('/api/open', { url: s.url, newTab: false });
          const delBtn = document.createElement('button');
          delBtn.className = 'del';
          delBtn.textContent = '×';
          delBtn.onclick = () => post('/api/shortcut/delete', { index: i });
          row.appendChild(openBtn);
          row.appendChild(delBtn);
          box.appendChild(row);
        });
      } catch (e) {
        document.getElementById('status').textContent = 'Disconnected — keep Mini Browser open on Fire TV';
      }
    }
    refresh();
    setInterval(refresh, 3000);
  </script>
</body>
</html>
        """.trimIndent()
    }
}

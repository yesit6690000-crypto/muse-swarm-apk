package com.museswarm.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

object LocalIntercomServer {
    const val PORT = 8765
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (serverSocket != null) return
        scope.launch {
            try {
                serverSocket = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
                FileBridge.log("LocalIntercomServer listening on http://127.0.0.1:$PORT")
                while (isActive) {
                    val client = serverSocket?.accept() ?: break
                    launch { handleClient(client) }
                }
            } catch (e: Exception) {
                FileBridge.log("Intercom error: ${e.message}")
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val headerBytes = ByteArrayOutputStream()
            var prev = -1
            var b: Int
            var lineEndCount = 0
            while (input.read().also { b = it } != -1) {
                headerBytes.write(b)
                if (prev == '\r'.code && b == '\n'.code) {
                    lineEndCount++
                    if (lineEndCount == 2) break
                } else if (b != '\r'.code) {
                    lineEndCount = 0
                }
                prev = b
            }

            val headers = headerBytes.toString("UTF-8")
            val firstLine = headers.lineSequence().firstOrNull() ?: return
            val parts = firstLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val fullPath = parts[1]
            val path = fullPath.substringBefore("?")
            val query = fullPath.substringAfter("?", "")

            val contentLength = headers.lineSequence()
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0

            val bodyBytes = if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val r = input.read(buf, readTotal, contentLength - readTotal)
                    if (r == -1) break
                    readTotal += r
                }
                buf
            } else ByteArray(0)

            val out = s.getOutputStream()
            when {
                method == "GET" && path == "/" -> {
                    sendResponse(out, 200, "text/html; charset=utf-8", dashboardHtml().toByteArray())
                }
                method == "GET" && path == "/api/status" -> {
                    val json = JSONObject().apply {
                        put("readyProfiles", JSONArray(MuseWebViewPool.readyProfiles.toList()))
                        put("logs", JSONArray(FileBridge.logs.take(30)))
                    }
                    sendResponse(out, 200, "application/json", json.toString().toByteArray())
                }
                method == "GET" && path == "/api/files" -> {
                    val arr = JSONArray()
                    FileBridge.listFiles().forEach { f ->
                        arr.put(JSONObject().apply {
                            put("name", f.name)
                            put("size", f.length())
                            put("modified", f.lastModified())
                        })
                    }
                    sendResponse(out, 200, "application/json", arr.toString().toByteArray())
                }
                method == "GET" && path == "/api/files/download" -> {
                    val name = queryParam(query, "name")
                    val file = name?.let { FileBridge.getFile(it) }
                    if (file != null) {
                        sendResponse(out, 200, "application/octet-stream", file.readBytes())
                    } else {
                        sendResponse(out, 404, "text/plain", "Not Found".toByteArray())
                    }
                }
                method == "POST" && path == "/api/files/upload" -> {
                    val name = queryParam(query, "name") ?: "termux_upload_${System.currentTimeMillis()}.md"
                    val file = FileBridge.saveTextFile(name, bodyBytes.toString(Charsets.UTF_8))
                    FileBridge.queueFilesForMainUpload(listOf(file))
                    sendResponse(out, 200, "application/json", """{"ok":true,"file":"${file.name}"}""".toByteArray())
                }
                else -> sendResponse(out, 404, "text/plain", "404".toByteArray())
            }
        }
    }

    private fun queryParam(query: String, key: String): String? =
        query.split("&").mapNotNull {
            val kv = it.split("=", limit = 2)
            if (kv.size == 2 && kv[0] == key) URLDecoder.decode(kv[1], "UTF-8") else null
        }.firstOrNull()

    private fun sendResponse(out: java.io.OutputStream, code: Int, mime: String, body: ByteArray) {
        val header = "HTTP/1.1 $code OK\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun dashboardHtml(): String = """
        <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>MuseSwarm v16 Intercom</title>
        <style>body{font-family:system-ui;background:#0f172a;color:#e2e8f0;padding:16px}
        .card{background:#1e293b;padding:14px;border-radius:10px;margin-bottom:12px}
        a{color:#38bdf8}pre{white-space:pre-wrap;font-size:12px}</style></head>
        <body><h2>MuseSwarm v16 Intercom Control Plane</h2>
        <div class="card"><h3>Exchange Files</h3><div id="files">Loading...</div></div>
        <div class="card"><h3>Live Logs</h3><pre id="logs">Loading...</pre></div>
        <script>
        async function refresh(){
          const st=await (await fetch('/api/status')).json();
          document.getElementById('logs').textContent=st.logs.join('\n');
          const fl=await (await fetch('/api/files')).json();
          document.getElementById('files').innerHTML=fl.map(f=>
            `<div><a href="/api/files/download?name=${'$'}{encodeURIComponent(f.name)}">${'$'}{f.name}</a> (${'$'}{f.size} B)</div>`
          ).join('') || 'No files yet';
        }
        refresh(); setInterval(refresh, 3000);
        </script></body></html>
    """.trimIndent()
}

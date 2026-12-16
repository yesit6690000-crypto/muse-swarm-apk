package com.museswarm.app

import android.content.Context
import android.os.Handler
import android.os.Looper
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
    private lateinit var appContext: Context

    fun start(context: Context) {
        appContext = context.applicationContext
        if (serverSocket != null) return
        scope.launch {
            try {
                serverSocket = ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))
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

            if (method == "OPTIONS") {
                sendResponse(s.getOutputStream(), 204, "text/plain", ByteArray(0))
                return
            }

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
                    val statesJson = JSONObject()
                    FileBridge.workerStates.forEach { (k, v) -> statesJson.put(k, v) }
                    val json = JSONObject().apply {
                        put("phase", SwarmOrchestrator.phase.value)
                        put("runId", SwarmOrchestrator.activeRunId.value)
                        put("readyProfiles", JSONArray(MuseWebViewPool.readyProfiles.toList()))
                        put("workerStates", statesJson)
                        put("logs", JSONArray(FileBridge.logs.take(40)))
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
                method == "GET" && path == "/api/files/zip" -> {
                    val zipBytes = FileBridge.buildZipBundle()
                    sendResponse(out, 200, "application/zip", zipBytes)
                }
                method == "POST" && path == "/api/files/upload" -> {
                    val name = queryParam(query, "name") ?: "termux_upload_${System.currentTimeMillis()}.md"
                    val file = FileBridge.saveTextFile(name, bodyBytes.toString(Charsets.UTF_8))
                    FileBridge.queueFilesForMainUpload(listOf(file))
                    sendResponse(out, 200, "application/json", """{"ok":true,"file":"${file.name}"}""".toByteArray())
                }
                method == "POST" && path == "/api/orchestrate" -> {
                    val obj = JSONObject(bodyBytes.toString(Charsets.UTF_8))
                    val goal = obj.optString("goal", "")
                    val count = obj.optInt("workers", 5).coerceIn(1, 30)
                    val ids = (1..count).map { "W%02d".format(it) }
                    SwarmOrchestrator.startSwarm(appContext, goal, ids)
                    sendResponse(out, 200, "application/json", """{"ok":true,"dispatched":$count}""".toByteArray())
                }
                method == "POST" && path == "/api/worker/inject" -> {
                    val obj = JSONObject(bodyBytes.toString(Charsets.UTF_8))
                    val id = obj.optString("id", "MAIN_30B")
                    val prompt = obj.optString("prompt", "")
                    Handler(Looper.getMainLooper()).post {
                        val wv = MuseWebViewPool.getOrCreate(id, appContext)
                        WebViewConfigurator.injectPrompt(wv, prompt)
                    }
                    sendResponse(out, 200, "application/json", """{"ok":true,"target":"$id"}""".toByteArray())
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
        val header = "HTTP/1.1 $code OK\r\n" +
            "Content-Type: $mime\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun dashboardHtml(): String = """
        <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>MuseSwarm v17 Control Plane</title>
        <style>
          body{font-family:system-ui;background:#0b1120;color:#e2e8f0;padding:16px;margin:0}
          .card{background:#1e293b;padding:14px;border-radius:12px;margin-bottom:12px;border:1px solid #334155}
          .row{display:flex;gap:8px;flex-wrap:wrap}
          input,button{padding:10px;border-radius:8px;border:1px solid #475569;background:#0f172a;color:#fff}
          button{background:#0284c7;border:none;font-weight:600;cursor:pointer}
          .pill{display:inline-block;padding:4px 8px;border-radius:6px;font-size:12px;background:#334155;margin:2px}
          .READY,.AUDITED{background:#065f46}.RUNNING{background:#92400e}.CAPTURED{background:#1d4ed8}
          a{color:#38bdf8;text-decoration:none}pre{white-space:pre-wrap;font-size:12px;max-height:220px;overflow:auto}
        </style></head>
        <body>
          <h2>MuseSwarm v17 • <span id="phase">IDLE</span></h2>
          <div class="card">
            <div class="row">
              <input id="goal" placeholder="Master Goal..." style="flex:1">
              <input id="cnt" type="number" value="5" min="1" max="30" style="width:64px">
              <button onclick="launch()">Launch Swarm</button>
            </div>
          </div>
          <div class="card"><h3>31-Agent Matrix</h3><div id="matrix"></div></div>
          <div class="card">
            <div class="row" style="justify-content:space-between;align-items:center">
              <h3 style="margin:0">Exchange Files</h3>
              <a href="/api/files/zip"><button>Download All (.zip)</button></a>
            </div>
            <div id="files" style="margin-top:8px">Loading...</div>
          </div>
          <div class="card"><h3>Live Telemetry</h3><pre id="logs">Loading...</pre></div>
          <script>
            async function launch(){
              const goal=document.getElementById('goal').value;
              const workers=parseInt(document.getElementById('cnt').value||'5');
              await fetch('/api/orchestrate',{method:'POST',body:JSON.stringify({goal,workers})});
              refresh();
            }
            async function refresh(){
              const st=await (await fetch('/api/status')).json();
              document.getElementById('phase').textContent=st.phase+' ('+(st.runId||'-')+')';
              document.getElementById('logs').textContent=st.logs.join('\n');
              const m=st.workerStates||{};
              document.getElementById('matrix').innerHTML=Object.keys(m).sort().map(k=>
                '<span class="pill '+m[k]+'">'+k+': '+m[k]+'</span>'
              ).join('') || 'Open profiles in app to warm up';
              const fl=await (await fetch('/api/files')).json();
              document.getElementById('files').innerHTML=fl.map(f=>
                '<div><a href="/api/files/download?name='+encodeURIComponent(f.name)+'">'+f.name+'</a> ('+f.size+' B)</div>'
              ).join('') || 'No files yet';
            }
            refresh(); setInterval(refresh, 2500);
          </script>
        </body></html>
    """.trimIndent()
}

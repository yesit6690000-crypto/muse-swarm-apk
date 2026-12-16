package com.museswarm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

class SwarmForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            activeJob?.cancel()
            SwarmState.setRunning(false)
            SwarmState.banner("Swarm stopped by user.")
            SwarmState.addLog("SYSTEM", "STOPPED", "Execution halted by user.")
            stopSelf()
            return START_NOT_STICKY
        }

        val prompt = intent?.getStringExtra(EXTRA_PROMPT) ?: "Run your task"
        val targetIds = intent?.getStringArrayListExtra(EXTRA_IDS) ?: arrayListOf()
        val targetUrl = intent?.getStringExtra(EXTRA_URL) ?: "https://muse.ai"
        val relayUrl = SwarmState.hybridRelayUrl.value

        startForeground(NOTIF_ID, buildNotification("Starting ${targetIds.size} Muse agents..."))
        acquireWakeLock()

        activeJob?.cancel()
        activeJob = scope.launch {
            if (relayUrl.isNotBlank()) {
                runHybridCloudRelay(relayUrl, prompt, targetIds)
            } else {
                runSequentialLocalPool(prompt, targetIds, targetUrl)
            }
            releaseWakeLock()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun runHybridCloudRelay(relayUrl: String, prompt: String, targetIds: List<String>) {
        SwarmState.setRunning(true)
        SwarmState.resetBatch(targetIds)
        SwarmState.addLog("CLOUD", "HYBRID", "Dispatching ${targetIds.size} agents via Cloud Relay: $relayUrl")

        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(relayUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 15000
                    readTimeout = 60000
                    doOutput = true
                }
                val payload = JSONObject().apply {
                    put("command", prompt)
                    put("agents", JSONArray(targetIds))
                }.toString()
                conn.outputStream.use { it.write(payload.toByteArray()) }
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText() ?: ""
                if (code in 200..299) {
                    targetIds.forEach { SwarmState.updateStatus(it, AgentStatus.RUNNING_IN_CLOUD, body.take(240)) }
                    SwarmState.addLog("CLOUD", "OK", "Relay accepted batch ($code): ${body.take(180)}")
                    SwarmState.banner("Hybrid Cloud Relay dispatched ${targetIds.size} agents!")
                } else {
                    SwarmState.addLog("CLOUD", "ERR $code", body.take(200), isError = true)
                    SwarmState.banner("Cloud Relay error $code. Check Live Pipeline tab.")
                }
            } catch (e: Exception) {
                SwarmState.addLog("CLOUD", "EXCEPTION", e.message ?: "Network error", isError = true)
                SwarmState.banner("Cloud Relay failed: ${e.message}")
            }
        }
        SwarmState.setRunning(false)
    }

    private suspend fun runSequentialLocalPool(prompt: String, targetIds: List<String>, targetUrl: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            SwarmState.banner("Update Android System WebView to enable MULTI_PROFILE.")
            SwarmState.addLog("SYSTEM", "ERROR", "MULTI_PROFILE unsupported on this WebView.", isError = true)
            SwarmState.setRunning(false)
            return
        }

        val encodedAttachments = encodeAttachmentsForJs()
        SwarmState.setRunning(true)
        SwarmState.resetBatch(targetIds)

        for ((idx, profileId) in targetIds.withIndex()) {
            SwarmState.banner("[${idx + 1}/${targetIds.size}] Dispatching $profileId...")
            updateNotif("Dispatching $profileId (${idx + 1}/${targetIds.size})")
            dispatchSingleProfile(profileId, prompt, targetUrl, encodedAttachments)
            delay(2500L)
        }

        SwarmState.setRunning(false)
        SwarmState.banner("Completed dispatch for ${targetIds.size} agents. Check Live Pipeline tab.")
    }

    private suspend fun encodeAttachmentsForJs(): String = withContext(Dispatchers.IO) {
        val items = SwarmState.attachments.value
        if (items.isEmpty()) return@withContext "[]"
        val arr = JSONArray()
        for (item in items) {
            try {
                val bytes = contentResolver.openInputStream(item.uri)?.use { it.readBytes() } ?: continue
                if (bytes.size > 4 * 1024 * 1024) {
                    SwarmState.addLog("FILE", "SKIP", "${item.displayName} > 4MB skipped", isError = true)
                    continue
                }
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                arr.put(JSONObject().apply {
                    put("name", item.displayName)
                    put("mime", item.mimeType)
                    put("b64", b64)
                })
            } catch (e: Exception) {
                SwarmState.addLog("FILE", "ERR", "${item.displayName}: ${e.message}", isError = true)
            }
        }
        arr.toString()
    }

    private suspend fun dispatchSingleProfile(
        profileId: String,
        prompt: String,
        targetUrl: String,
        encodedAttachmentsJson: String
    ) {
        SwarmState.updateStatus(profileId, AgentStatus.LOADING)
        SwarmState.addLog(profileId, "LOAD", "Opening isolated ProfileStore ($targetUrl)...")
        val webView = WebView(applicationContext)
        try {
            WebViewConfigurator.configureForMuse(webView, profileId)
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                    val msg = cm?.message() ?: ""
                    val isNoise = msg.contains("Content Security Policy", true) ||
                        msg.contains("pagead", true) ||
                        msg.contains("adsctp", true) ||
                        msg.contains("doubleclick", true)
                    if (cm?.messageLevel() == ConsoleMessage.MessageLevel.ERROR && !isNoise) {
                        SwarmState.addLog(profileId, "JS_ERR", msg, isError = true)
                    }
                    return true
                }
            }

            val loaded = loadUrlAndWait(webView, targetUrl)
            if (!loaded) {
                SwarmState.updateStatus(profileId, AgentStatus.ERROR, "Page load timeout")
                SwarmState.addLog(profileId, "TIMEOUT", "$targetUrl timed out after 25s", isError = true)
                return
            }

            delay(4500L)
            SwarmState.updateStatus(profileId, AgentStatus.DISPATCHING)

            val jsonPrompt = JSONObject.quote(prompt)
            val injectScript = """
                (function() {
                    const files = $encodedAttachmentsJson;
                    if (files.length > 0) {
                        const fileInput = document.querySelector('input[type="file"]');
                        if (fileInput) {
                            const dt = new DataTransfer();
                            for (const f of files) {
                                const bin = atob(f.b64);
                                const arr = new Uint8Array(bin.length);
                                for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
                                dt.items.add(new File([arr], f.name, { type: f.mime }));
                            }
                            fileInput.files = dt.files;
                            fileInput.dispatchEvent(new Event('change', { bubbles: true }));
                        }
                    }
                    const box = document.querySelector('textarea, [contenteditable="true"], input[type="text"]');
                    if (!box) return 'NO_COMPOSER::' + document.title;
                    const text = $jsonPrompt;
                    box.focus();
                    if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                        const proto = box.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
                        const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
                        if (setter) setter.call(box, text); else box.value = text;
                        box.dispatchEvent(new Event('input', { bubbles: true }));
                    } else {
                        box.innerText = text;
                        box.dispatchEvent(new InputEvent('input', { bubbles: true }));
                    }
                    setTimeout(() => {
                        const btn = document.querySelector('button[type="submit"], button[aria-label*="Send"], button[aria-label*="send"]');
                        if (btn) btn.click();
                        else box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                    }, files.length > 0 ? 1200 : 400);
                    return 'SENT';
                })();
            """.trimIndent()

            val jsResult = evalJs(webView, injectScript)

            if (jsResult.contains("NO_COMPOSER")) {
                SwarmState.updateStatus(profileId, AgentStatus.NEEDS_LOGIN, "Not logged in / Landing page")
                SwarmState.addLog(profileId, "LOGIN_REQ", "Composer missing ($jsResult). Tap tile to sign in.", isError = true)
            } else {
                delay(6500L)
                val preview = evalJs(
                    webView,
                    "(function(){ const m = document.body ? document.body.innerText : ''; return m.slice(-260); })();"
                )
                CookieManager.getInstance().flush()
                SwarmState.updateStatus(profileId, AgentStatus.RUNNING_IN_CLOUD, preview)
                SwarmState.addLog(profileId, "DISPATCHED", "Prompt + attachments sent. Cloud agent active.")
            }
        } catch (e: Exception) {
            SwarmState.updateStatus(profileId, AgentStatus.ERROR, e.message ?: "Error")
            SwarmState.addLog(profileId, "ERROR", e.message ?: "Unknown exception", isError = true)
        } finally {
            withContext(Dispatchers.Main) {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private suspend fun loadUrlAndWait(webView: WebView, url: String): Boolean =
        suspendCancellableCoroutine { cont ->
            var finished = false
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    if (!finished) {
                        finished = true
                        cont.resume(true)
                    }
                }
            }
            webView.loadUrl(url)
            scope.launch {
                delay(25000L)
                if (!finished) {
                    finished = true
                    cont.resume(false)
                }
            }
        }

    private suspend fun evalJs(webView: WebView, script: String): String =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                cont.resume(value ?: "")
            }
        }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MuseSwarm::DispatcherWakeLock")
        wakeLock?.acquire(30 * 60 * 1000L)
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val chan = NotificationChannel(CHANNEL_ID, "MuseSwarm Runner", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(chan)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("MuseSwarm v3 Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .build()
    }

    private fun updateNotif(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "muse_swarm_channel"
        const val NOTIF_ID = 101
        const val ACTION_STOP = "STOP_SWARM"
        const val EXTRA_PROMPT = "EXTRA_PROMPT"
        const val EXTRA_IDS = "EXTRA_IDS"
        const val EXTRA_URL = "EXTRA_URL"
    }
}

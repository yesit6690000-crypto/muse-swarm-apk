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
import kotlinx.coroutines.CancellationException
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
        val action = intent?.action
        if (action == ACTION_STOP) {
            activeJob?.cancel()
            SwarmState.setRunning(false)
            SwarmState.banner("Swarm stopped by user.")
            SwarmState.addLog("SYSTEM", "STOPPED", "Execution halted cleanly.")
            stopSelf()
            return START_NOT_STICKY
        }

        val prompt = intent?.getStringExtra(EXTRA_PROMPT) ?: "Run your task"
        val targetIds = intent?.getStringArrayListExtra(EXTRA_IDS) ?: arrayListOf()
        val relayUrl = SwarmState.hybridRelayUrl.value

        startForeground(NOTIF_ID, buildNotification("MuseSwarm v5 running..."))
        acquireWakeLock()

        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                when (action) {
                    ACTION_COLLECT_TO_MAIN -> runCollectToMain(targetIds, prompt)
                    else -> {
                        if (relayUrl.isNotBlank()) {
                            runHybridCloudRelay(relayUrl, prompt, targetIds)
                        } else {
                            runOrchestratedSwarm(prompt, targetIds)
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Clean user cancellation
            } finally {
                SwarmState.setRunning(false)
                releaseWakeLock()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runOrchestratedSwarm(userGoal: String, readyWorkerIds: List<String>) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            SwarmState.banner("Update Android System WebView to enable MULTI_PROFILE.")
            return
        }
        if (readyWorkerIds.isEmpty()) {
            SwarmState.banner("No logged-in workers! Tap W01, W02... to sign in first.")
            SwarmState.addLog("SYSTEM", "NO_WORKERS", "0 logged-in workers found. Sign in to at least 1 worker.", isError = true)
            return
        }

        SwarmState.setRunning(true)
        SwarmState.resetBatch(readyWorkerIds)

        // PHASE 1: MAIN_30B splits the command into N distinct sub-tasks
        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 15, shortNotice = "Loading Muse...")
        SwarmState.banner("Phase 1: MAIN_30B splitting task for ${readyWorkerIds.size} workers...")
        updateNotif("MAIN_30B splitting task...")

        val workerListStr = readyWorkerIds.joinToString(", ")
        val plannerPrompt = """
            You are MAIN_30B, the Supreme Orchestrator.
            Split this user goal into ${readyWorkerIds.size} distinct, non-overlapping sub-tasks—one for each worker ($workerListStr).
            Output ONLY lines in this exact format:
            TASK_ID: <specific instruction for that worker>
            Example:
            ${readyWorkerIds.first()}: <instruction>
            User Goal: $userGoal
        """.trimIndent()

        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 40, shortNotice = "Splitting tasks...")
        val planResponse = sendAndWaitForReply("MAIN_30B", plannerPrompt, "[]", waitReplyMs = 22000L)
        if (planResponse == null) {
            SwarmState.updateStatus("MAIN_30B", AgentStatus.NEEDS_LOGIN, "Sign in to MAIN_30B first", progress = 0, shortNotice = "Sign in")
            SwarmState.banner("Sign in to MAIN_30B first, then retry.")
            return
        }
        SwarmState.updateStatus("MAIN_30B", AgentStatus.RUNNING_IN_CLOUD, planResponse, progress = 65, shortNotice = "Plan ready ✓")
        SwarmState.addLog("MAIN_30B", "PLAN_READY", "Split plan received (${planResponse.length} chars).")

        val taskMap = parseSplitPlan(planResponse, readyWorkerIds, userGoal)
        val encodedAttachments = encodeAttachmentsForJs()

        // PHASE 2: Dispatch each worker's UNIQUE sub-task
        val activeWorkers = mutableListOf<String>()
        for ((idx, workerId) in readyWorkerIds.withIndex()) {
            val subTask = taskMap[workerId] ?: "Execute part ${idx + 1}/${readyWorkerIds.size} of: $userGoal"
            SwarmState.banner("Phase 2 [${idx + 1}/${readyWorkerIds.size}]: Sending unique task to $workerId...")
            updateNotif("Dispatching $workerId (${idx + 1}/${readyWorkerIds.size})")
            val ok = dispatchWorkerTask(workerId, subTask, encodedAttachments)
            if (ok) activeWorkers.add(workerId)
            delay(2000L)
        }

        if (activeWorkers.isEmpty()) {
            SwarmState.banner("No active workers succeeded. Check login tiles.")
            return
        }

        // PHASE 2.5: Live Cloud Progress Monitor (updates % + short notice + ✓ automatically)
        monitorWorkersProgress(activeWorkers)

        // PHASE 3: Auto-collect all finished worker outputs back into MAIN_30B
        runCollectToMain(activeWorkers, userGoal)
    }

    private suspend fun monitorWorkersProgress(workerIds: List<String>) {
        val pending = workerIds.toMutableSet()
        val progressMap = workerIds.associateWith { 65 }.toMutableMap()
        val maxRounds = 10

        for (round in 1..maxRounds) {
            if (pending.isEmpty()) break
            SwarmState.banner("Monitoring ${pending.size} active workers (round $round/$maxRounds)...")
            updateNotif("Monitoring ${pending.size} workers...")
            delay(10000L)

            val snapshotList = pending.toList()
            for (workerId in snapshotList) {
                val status = checkWorkerCloudStatus(workerId)
                if (status.isDone) {
                    pending.remove(workerId)
                    SwarmState.updateStatus(
                        workerId,
                        AgentStatus.DONE,
                        outputPreview = status.preview,
                        progress = 100,
                        shortNotice = "Done ✓"
                    )
                    SwarmState.addLog(workerId, "DONE 100%", status.notice)
                } else {
                    val nextPct = ((progressMap[workerId] ?: 65) + 4).coerceAtMost(94)
                    progressMap[workerId] = nextPct
                    SwarmState.updateStatus(
                        workerId,
                        AgentStatus.RUNNING_IN_CLOUD,
                        outputPreview = status.preview,
                        progress = nextPct,
                        shortNotice = status.notice
                    )
                }
                delay(800L)
            }
        }
    }

    private data class CloudPollResult(
        val isDone: Boolean,
        val notice: String,
        val preview: String
    )

    private suspend fun checkWorkerCloudStatus(profileId: String): CloudPollResult {
        val webView = WebView(applicationContext)
        return try {
            WebViewConfigurator.configureForMuse(webView, profileId)
            val loaded = loadUrlAndWait(webView, "https://muse.ai")
            if (!loaded) return CloudPollResult(false, "Reconnecting...", "")
            delay(3500L)

            val raw = evalJs(
                webView,
                """
                (function() {
                    const text = document.body ? document.body.innerText : '';
                    const lower = text.toLowerCase();
                    const stopBtn = !!document.querySelector('button[aria-label*="Stop"], button[aria-label*="stop"]');
                    const workingWords = ['working', 'creating', 'collecting', 'generating', 'thinking', 'searching', 'building'];
                    let activeHint = '';
                    for (const line of text.split('\n')) {
                        const l = line.trim();
                        if (l.length >= 4 && l.length <= 42) {
                            const ll = l.toLowerCase();
                            if (workingWords.some(w => ll.includes(w))) {
                                activeHint = l;
                            }
                        }
                    }
                    const links = Array.from(document.querySelectorAll('a[href]'))
                        .map(a => a.href)
                        .filter(h => h.includes('download') || h.includes('blob') || h.includes('asset') || h.includes('file'));
                    const isWorking = stopBtn || (activeHint !== '' && links.length === 0 && !lower.includes('ready') && !lower.includes('here is'));
                    const tail = text.slice(-1000) + (links.length ? '\nLinks: ' + links.slice(-3).join(', ') : '');
                    return JSON.stringify({
                        working: isWorking,
                        hint: activeHint || (links.length ? 'File ready ✓' : 'Processing...'),
                        preview: tail
                    });
                })();
                """.trimIndent()
            )
            val clean = unquoteJsString(raw)
            val obj = JSONObject(clean)
            val working = obj.optBoolean("working", true)
            val hint = obj.optString("hint", "Working...")
            val preview = obj.optString("preview", "")
            val hasSubstantialOutput = preview.length > 180
            val done = !working && hasSubstantialOutput
            CloudPollResult(
                isDone = done,
                notice = if (done) "Done ✓" else hint.take(28),
                preview = preview
            )
        } catch (_: Exception) {
            CloudPollResult(false, "Cloud active...", "")
        } finally {
            withContext(Dispatchers.Main) {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private fun parseSplitPlan(planText: String, workerIds: List<String>, fallbackGoal: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val lines = planText.lines().map { it.trim() }.filter { it.isNotBlank() }
        for (id in workerIds) {
            val match = lines.firstOrNull {
                it.startsWith("$id:", ignoreCase = true) || it.startsWith("TASK_$id:", ignoreCase = true)
            }
            if (match != null) {
                result[id] = match.substringAfter(":").trim()
            }
        }
        if (result.size < workerIds.size) {
            workerIds.forEachIndexed { idx, id ->
                if (!result.containsKey(id)) {
                    result[id] = "Focus ONLY on section ${idx + 1} of ${workerIds.size} for: $fallbackGoal. Return a complete, concise result."
                }
            }
        }
        return result
    }

    private suspend fun runCollectToMain(workerIds: List<String>, originalGoal: String) {
        if (workerIds.isEmpty()) {
            SwarmState.banner("No active workers to collect from.")
            return
        }
        SwarmState.setRunning(true)
        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 75, shortNotice = "Collecting...")
        val collected = StringBuilder()
        collected.append("All workers finished. Synthesize these outputs and deliverables into the final master result for: $originalGoal\n\n")

        for ((idx, workerId) in workerIds.withIndex()) {
            SwarmState.banner("Collecting [${idx + 1}/${workerIds.size}] from $workerId -> MAIN_30B...")
            updateNotif("Collecting $workerId...")
            SwarmState.updateStatus(workerId, AgentStatus.RUNNING_IN_CLOUD, progress = 96, shortNotice = "Sending...")
            val output = scrapeLatestOutput(workerId)
            if (output.isNotBlank()) {
                SwarmState.updateStatus(workerId, AgentStatus.COLLECTED, output, progress = 100, shortNotice = "Collected ✓")
                SwarmState.addLog(workerId, "COLLECTED ✓", output.take(180))
                collected.append("=== $workerId ===\n$output\n\n")
            } else {
                SwarmState.updateStatus(workerId, AgentStatus.DONE, progress = 100, shortNotice = "Done ✓")
            }
            delay(1000L)
        }

        SwarmState.banner("MAIN_30B synthesizing all worker files & outputs...")
        updateNotif("MAIN_30B merging outputs...")
        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 90, shortNotice = "Merging...")
        val finalResp = sendAndWaitForReply("MAIN_30B", collected.toString(), "[]", waitReplyMs = 15000L)
        if (finalResp != null) {
            SwarmState.updateStatus("MAIN_30B", AgentStatus.COLLECTED, finalResp, progress = 100, shortNotice = "Merged ✓")
            SwarmState.addLog("MAIN_30B", "FINAL_MERGE ✓", "All worker outputs sent to MAIN_30B cleanly.")
            SwarmState.banner("100% Complete ✓ Open MAIN_30B tile for your final result!")
        }
    }

    private suspend fun dispatchWorkerTask(workerId: String, subTask: String, encodedAttachmentsJson: String): Boolean {
        SwarmState.updateStatus(workerId, AgentStatus.LOADING, assignedTask = subTask, progress = 20, shortNotice = "Loading...")
        SwarmState.addLog(workerId, "ASSIGNED", subTask.take(160))
        SwarmState.updateStatus(workerId, AgentStatus.DISPATCHING, progress = 45, shortNotice = "Sending task...")
        val resp = sendAndWaitForReply(workerId, subTask, encodedAttachmentsJson, waitReplyMs = 7000L)
        return if (resp == null) {
            SwarmState.markLoggedIn(applicationContext, workerId, false)
            SwarmState.updateStatus(workerId, AgentStatus.NEEDS_LOGIN, "Session expired", progress = 0, shortNotice = "Sign in")
            SwarmState.addLog(workerId, "LOGIN_REQ", "Session not logged in. Marked unready.", isError = true)
            false
        } else {
            SwarmState.updateStatus(workerId, AgentStatus.RUNNING_IN_CLOUD, resp, assignedTask = subTask, progress = 65, shortNotice = "Cloud working...")
            SwarmState.addLog(workerId, "ACTIVE 65%", "Running unique sub-task in cloud.")
            true
        }
    }

    private suspend fun sendAndWaitForReply(
        profileId: String,
        prompt: String,
        encodedAttachmentsJson: String,
        waitReplyMs: Long
    ): String? {
        val webView = WebView(applicationContext)
        try {
            WebViewConfigurator.configureForMuse(webView, profileId)
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                    val msg = cm?.message() ?: ""
                    if (cm?.messageLevel() == ConsoleMessage.MessageLevel.ERROR && !isHarmlessNoise(msg)) {
                        SwarmState.addLog(profileId, "JS_ERR", msg, isError = true)
                    }
                    return true
                }
            }

            val loaded = loadUrlAndWait(webView, "https://muse.ai")
            if (!loaded) return null
            delay(4000L)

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
                    if (!box) return 'NO_COMPOSER';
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

            val res = evalJs(webView, injectScript)
            if (res.contains("NO_COMPOSER")) return null

            delay(waitReplyMs)
            val scraped = evalJs(
                webView,
                "(function(){ const t = document.body ? document.body.innerText : ''; return t.slice(-1600); })();"
            )
            CookieManager.getInstance().flush()
            return unquoteJsString(scraped)
        } finally {
            withContext(Dispatchers.Main) {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private suspend fun scrapeLatestOutput(profileId: String): String {
        val webView = WebView(applicationContext)
        try {
            WebViewConfigurator.configureForMuse(webView, profileId)
            val loaded = loadUrlAndWait(webView, "https://muse.ai")
            if (!loaded) return ""
            delay(3800L)
            val scraped = evalJs(
                webView,
                """
                (function() {
                    const links = Array.from(document.querySelectorAll('a[href]'))
                        .map(a => a.href)
                        .filter(h => h.includes('download') || h.includes('blob') || h.includes('asset') || h.includes('file'))
                        .slice(-5);
                    const text = document.body ? document.body.innerText.slice(-1200) : '';
                    return text + (links.length ? '\nLinks: ' + links.join(', ') : '');
                })();
                """.trimIndent()
            )
            return unquoteJsString(scraped)
        } finally {
            withContext(Dispatchers.Main) {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private fun unquoteJsString(raw: String): String {
        return try {
            JSONObject("{\"v\":$raw}").getString("v")
        } catch (_: Exception) {
            raw.trim('"')
        }
    }

    private fun isHarmlessNoise(msg: String): Boolean {
        return msg.contains("Content Security Policy", true) ||
            msg.contains("Permissions policy", true) ||
            msg.contains("accelerometer", true) ||
            msg.contains("Minified React error", true) ||
            msg.contains("pagead", true) ||
            msg.contains("adsctp", true) ||
            msg.contains("doubleclick", true)
    }

    private suspend fun encodeAttachmentsForJs(): String = withContext(Dispatchers.IO) {
        val items = SwarmState.attachments.value
        if (items.isEmpty()) return@withContext "[]"
        val arr = JSONArray()
        for (item in items) {
            try {
                val bytes = contentResolver.openInputStream(item.uri)?.use { it.readBytes() } ?: continue
                if (bytes.size > 4 * 1024 * 1024) continue
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                arr.put(JSONObject().apply {
                    put("name", item.displayName)
                    put("mime", item.mimeType)
                    put("b64", b64)
                })
            } catch (_: Exception) {}
        }
        arr.toString()
    }

    private suspend fun runHybridCloudRelay(relayUrl: String, prompt: String, targetIds: List<String>) {
        SwarmState.setRunning(true)
        SwarmState.resetBatch(targetIds)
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
                    targetIds.forEach {
                        SwarmState.updateStatus(it, AgentStatus.DONE, body.take(240), progress = 100, shortNotice = "Done ✓")
                    }
                    SwarmState.addLog("CLOUD", "OK", "Relay dispatched ${targetIds.size} agents.")
                } else {
                    SwarmState.addLog("CLOUD", "ERR $code", body.take(200), isError = true)
                }
            } catch (e: Exception) {
                SwarmState.addLog("CLOUD", "EXCEPTION", e.message ?: "Error", isError = true)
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
            .setContentTitle("MuseSwarm v5 Orchestrator")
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
        const val ACTION_COLLECT_TO_MAIN = "COLLECT_TO_MAIN"
        const val EXTRA_PROMPT = "EXTRA_PROMPT"
        const val EXTRA_IDS = "EXTRA_IDS"
    }
}

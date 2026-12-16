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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

class SwarmForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val pendingDownloads = ConcurrentHashMap<String, MutableList<String>>()
    @Volatile private var lastRunId: String = "MS00000"

    data class CollectedWorkerFile(
        val name: String,
        val mime: String,
        val b64: String
    )

    data class WorkerBundle(
        val text: String,
        val files: List<CollectedWorkerFile>
    )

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

        startForeground(NOTIF_ID, buildNotification("MuseSwarm v13 RunNonce active..."))
        acquireWakeLock()

        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                when (action) {
                    ACTION_COLLECT_TO_MAIN -> runCollectToMain(targetIds, prompt, lastRunId)
                    else -> {
                        if (relayUrl.isNotBlank()) {
                            val relayOk = runHybridCloudRelay(relayUrl, prompt, targetIds)
                            if (!relayOk) {
                                SwarmState.addLog("HYBRID", "FALLBACK", "Cloud relay unreachable; switching to On-Device WarmPool.")
                                runOrchestratedSwarm(prompt, targetIds)
                            }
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

    /**
     * Persistent Warm WebView Pool:
     * Keeps each profile's WebView alive across Dispatch -> Monitor -> File Bridge
     * so Muse never cold-restarts into "is warming up" repeatedly.
     */
    private suspend fun getOrWarmWebView(profileId: String, forceFreshThread: Boolean = false): WebView? {
        val existing = MuseWebViewPool.getExisting(profileId)
        if (existing != null) {
            withContext(Dispatchers.Main) {
                MuseWebViewPool.detachFromParent(existing)
                attachDownloadListener(existing, profileId)
            }
            val currentUrl = withContext(Dispatchers.Main) { existing.url.orEmpty() }
            if (currentUrl.isBlank() || !currentUrl.contains("muse.ai")) {
                val loaded = loadUrlAndWait(existing, "https://muse.ai/")
                if (!loaded) return null
                val ready = waitForComposerReady(existing, maxWaitMs = 15000L)
                if (!ready) return null
            } else {
                val ready = waitForComposerReady(existing, maxWaitMs = 8000L)
                if (!ready) {
                    val loaded = loadUrlAndWait(existing, "https://muse.ai/")
                    if (!loaded || !waitForComposerReady(existing, maxWaitMs = 15000L)) return null
                }
            }
            if (forceFreshThread && SwarmState.freshThreadMode.value) {
                evalJs(existing, "(function(){ const b = document.querySelector('button[aria-label*=\"New\"], a[aria-label*=\"New\"]'); if (b) b.click(); })();")
                delay(500L)
            }
            installSwarmBlobSpy(existing)
            return existing
        }

        val webView = withContext(Dispatchers.Main) {
            MuseWebViewPool.getOrCreate(applicationContext, profileId).apply {
                MuseWebViewPool.detachFromParent(this)
                attachDownloadListener(this, profileId)
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                        val msg = cm?.message() ?: ""
                        if (cm?.messageLevel() == ConsoleMessage.MessageLevel.ERROR && !isHarmlessNoise(msg)) {
                            SwarmState.addLog(profileId, "JS_ERR", msg, isError = true)
                        }
                        return true
                    }
                }
            }
        }

        val loaded = loadUrlAndWait(webView, "https://muse.ai/")
        if (!loaded) {
            withContext(Dispatchers.Main) { MuseWebViewPool.clearProfile(profileId) }
            return null
        }

        val composerReady = waitForComposerReady(webView, maxWaitMs = 16000L)
        if (!composerReady) {
            withContext(Dispatchers.Main) { MuseWebViewPool.clearProfile(profileId) }
            return null
        }
        installSwarmBlobSpy(webView)
        return webView
    }


    private suspend fun installSwarmBlobSpy(webView: WebView) {
        evalJs(
            webView,
            """
            (function() {
                if (window.__swarmSpyInstalled) return 'OK';
                window.__swarmSpyInstalled = true;
                window.__swarmBlobs = [];
                const origCreate = URL.createObjectURL.bind(URL);
                URL.createObjectURL = function(obj) {
                    const url = origCreate(obj);
                    try {
                        if (obj && obj.size && obj.size <= 3 * 1024 * 1024) {
                            const reader = new FileReader();
                            reader.onloadend = function() {
                                const res = String(reader.result || '');
                                const comma = res.indexOf(',');
                                if (comma > 0) {
                                    window.__swarmBlobs.push({
                                        url: url,
                                        mime: obj.type || 'application/octet-stream',
                                        b64: res.slice(comma + 1),
                                        name: obj.name || ''
                                    });
                                }
                            };
                            reader.readAsDataURL(obj);
                        }
                    } catch (e) {}
                    return url;
                };
                return 'INSTALLED';
            })();
            """.trimIndent()
        )
    }

    private fun attachDownloadListener(webView: WebView, profileId: String) {
        webView.setDownloadListener { url, _, _, _, _ ->
            if (!url.isNullOrBlank()) {
                val list = pendingDownloads.getOrPut(profileId) { mutableListOf() }
                synchronized(list) {
                    if (!list.contains(url)) list.add(url)
                }
                SwarmState.addDeliverableLinks(profileId, listOf(url))
            }
        }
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

        val runId = "MS" + (System.currentTimeMillis() % 100000).toString().padStart(5, '0')
        lastRunId = runId
        pendingDownloads.clear()

        SwarmState.setRunning(true)
        SwarmState.resetBatch(readyWorkerIds)
        SwarmState.addLog("SYSTEM", "RUN_ID", "Started RunNonce $runId for ${readyWorkerIds.size} workers.")

        // PHASE 1: MAIN_30B Orchestrator Plan (10% -> 45%)
        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 10, shortNotice = "Warming up...")
        SwarmState.banner("Phase 1 [$runId]: MAIN_30B splitting task for ${readyWorkerIds.size} Senior SWEs...")
        updateNotif("MAIN_30B planning [$runId]...")

        val attachmentNames = SwarmState.attachments.value.map { it.displayName }
        val plannerPrompt = SwarmBus.buildPlannerPrompt(userGoal, readyWorkerIds, attachmentNames, runId)

        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 25, shortNotice = "Splitting...")
        val planReply = sendAndWaitForDelta(
            profileId = "MAIN_30B",
            prompt = plannerPrompt,
            encodedAttachmentsJson = "[]",
            maxWaitMs = 55000L,
            waitUntilComplete = true,
            forceFreshThread = true,
            runId = runId
        )

        if (planReply == null) {
            SwarmState.updateStatus("MAIN_30B", AgentStatus.NEEDS_LOGIN, "Sign in to MAIN_30B first", progress = 0, shortNotice = "Sign in")
            SwarmState.banner("Sign in to MAIN_30B first, then retry.")
            return
        }

        SwarmState.updateStatus("MAIN_30B", AgentStatus.RUNNING_IN_CLOUD, planReply, progress = 45, shortNotice = "Plan ready ✓")
        SwarmState.addLog("MAIN_30B", "PLAN_READY", "SwarmBus parsed plan (${planReply.length} chars).")

        val taskMap = SwarmBus.parseStrictPlan(planReply, readyWorkerIds, userGoal)
        val encodedAttachments = encodeAttachmentsForJs()
        val roleMap = SwarmState.profiles.value.associate { it.id to it.role }

        // PHASE 2: Concurrent Batched Dispatch (3 Senior SWEs at a time)
        val activeWorkers = mutableListOf<String>()
        val batches = readyWorkerIds.chunked(3)
        for ((bIdx, batch) in batches.withIndex()) {
            SwarmState.banner("Phase 2 [Batch ${bIdx + 1}/${batches.size}]: Dispatching ${batch.joinToString(", ")}...")
            updateNotif("Dispatching ${batch.joinToString(", ")}")
            val results = coroutineScope {
                batch.map { workerId ->
                    async {
                        val subTask = taskMap[workerId] ?: "Execute independent part for: $userGoal"
                        val envelope = SwarmBus.buildWorkerEnvelope(
                            workerId = workerId,
                            workerRole = roleMap[workerId] ?: "Senior SWE",
                            masterGoal = userGoal,
                            assignedSubTask = subTask,
                            totalWorkers = readyWorkerIds.size,
                            runId = runId
                        )
                        val ok = dispatchWorkerTask(workerId, subTask, envelope, encodedAttachments, runId)
                        workerId to ok
                    }
                }.awaitAll()
            }
            results.filter { it.second }.forEach { activeWorkers.add(it.first) }
        }

        if (activeWorkers.isEmpty()) {
            SwarmState.banner("No active workers succeeded. Check login tiles.")
            return
        }

        // PHASE 2.5: Live WarmPool Monitor (zero cold-reloads!)
        monitorWorkersProgress(activeWorkers, runId)

        // PHASE 3: Real File Bridge -> MAIN_30B
        runCollectToMain(activeWorkers, userGoal, runId)
    }

    private suspend fun monitorWorkersProgress(workerIds: List<String>, runId: String) {
        val pending = workerIds.toMutableSet()
        val progressMap = workerIds.associateWith { 50 }.toMutableMap()
        val autoResolvedOnce = mutableSetOf<String>()
        val maxRounds = 24

        for (round in 1..maxRounds) {
            if (pending.isEmpty()) break
            SwarmState.banner("Monitoring [$runId] ${pending.size} Senior SWEs (round $round/$maxRounds)...")
            updateNotif("Monitoring ${pending.size} workers [$runId]...")
            delay(6000L)

            val batches = pending.toList().chunked(3)
            for (batch in batches) {
                val polled = coroutineScope {
                    batch.map { workerId ->
                        async { workerId to checkWorkerCloudStatus(workerId, runId, allowAutoClick = workerId !in autoResolvedOnce) }
                    }.awaitAll()
                }
                for ((workerId, status) in polled) {
                    if (status.autoClicked) {
                        autoResolvedOnce.add(workerId)
                        SwarmState.updateStatus(workerId, AgentStatus.RUNNING_IN_CLOUD, progress = 60, shortNotice = "Auto-confirmed...")
                        SwarmState.addLog(workerId, "AUTO_CONFIRM", "Auto-selected Muse option card.")
                    } else if (status.isDone && SwarmBus.isValidWorkerOutput(status.preview)) {
                        pending.remove(workerId)
                        SwarmState.updateStatus(
                            workerId,
                            AgentStatus.DONE,
                            outputPreview = status.preview,
                            progress = 85,
                            shortNotice = "Ready ✓"
                        )
                        SwarmState.addLog(workerId, "READY_85%", status.notice)
                    } else {
                        val floor = if (status.isWarming) 52 else 62
                        val nextPct = maxOf(floor, ((progressMap[workerId] ?: 50) + 2)).coerceAtMost(82)
                        progressMap[workerId] = nextPct
                        SwarmState.updateStatus(
                            workerId,
                            AgentStatus.RUNNING_IN_CLOUD,
                            outputPreview = status.preview,
                            progress = nextPct,
                            shortNotice = status.notice
                        )
                    }
                }
            }
        }

        for (stuckId in pending) {
            SwarmState.updateStatus(stuckId, AgentStatus.ERROR, progress = 0, shortNotice = "No new reply")
            SwarmState.addLog(stuckId, "TIMEOUT", "No verified output for RunID $runId.", isError = true)
        }
    }

    private data class CloudPollResult(
        val isDone: Boolean,
        val notice: String,
        val preview: String,
        val isWarming: Boolean = false,
        val autoClicked: Boolean = false
    )

    private suspend fun checkWorkerCloudStatus(profileId: String, runId: String, allowAutoClick: Boolean): CloudPollResult {
        val webView = getOrWarmWebView(profileId, forceFreshThread = false)
            ?: return CloudPollResult(false, "Reconnecting...", "", isWarming = true)
        val runMarker = JSONObject.quote("RUN_ID:$runId")
        val doneMarker = JSONObject.quote("[DONE_${profileId}_$runId]")
        return try {
            val raw = evalJs(
                webView,
                """
                (function() {
                    const text = document.body ? document.body.innerText : '';
                    const runMarker = $runMarker;
                    const doneMarker = $doneMarker;
                    const rIdx = text.lastIndexOf(runMarker);
                    if (rIdx < 0) {
                        return JSON.stringify({ working: true, warming: true, hint: 'Waiting dispatch...', preview: '', links: [] });
                    }
                    let afterRun = text.slice(rIdx);
                    const doneInstrIdx = afterRun.indexOf(doneMarker);
                    let reply = doneInstrIdx >= 0 ? afterRun.slice(doneInstrIdx + doneMarker.length) : '';
                    const stillSending = afterRun.includes('Still sending');
                    const stopBtn = !!document.querySelector('button[aria-label*="Stop" i], button[aria-label*="Cancel" i], button svg rect, [data-testid*="stop" i]');
                    const workingWords = ['still sending', 'warming', 'initializing', 'starting', 'reconnecting', 'working', 'creating', 'collecting', 'generating', 'thinking', 'searching', 'building', 'testing', 'preparing', 'checking'];
                    let activeHint = '';
                    for (const line of afterRun.split('\n')) {
                        const l = line.trim();
                        if (l.length >= 4 && l.length <= 42) {
                            const ll = l.toLowerCase();
                            if (workingWords.some(w => ll.includes(w))) activeHint = l;
                        }
                    }
                    const isWarming = stillSending || activeHint.toLowerCase().includes('warming') || activeHint.toLowerCase().includes('initializing');
                    const hasDoneTag = reply.includes(doneMarker);
                    const links = Array.from(document.querySelectorAll('a[href]'))
                        .map(a => a.href)
                        .filter(h => h.includes('download') || h.includes('blob') || h.includes('asset') || h.includes('file') || h.includes('.epub') || h.includes('.pdf') || h.includes('.md') || h.includes('.json'));
                    const isWorking = stillSending || stopBtn || (!hasDoneTag && activeHint !== '');
                    const cleanReply = reply.replace(doneMarker, '').trim();
                    const tail = cleanReply.slice(-1400) + (links.length ? '\nDownload Links: ' + links.slice(-3).join(', ') : '');
                    return JSON.stringify({
                        working: isWorking,
                        warming: isWarming,
                        hint: stillSending ? 'Still sending...' : (activeHint || (hasDoneTag ? 'Completed ✓' : 'Working...')),
                        preview: tail,
                        links: links.slice(-5)
                    });
                })();
                """.trimIndent()
            )
            val obj = JSONObject(unquoteJsString(raw))
            val working = obj.optBoolean("working", true)
            val warming = obj.optBoolean("warming", false)
            val hint = obj.optString("hint", "Working...")
            val preview = obj.optString("preview", "")
            val linksArr = obj.optJSONArray("links")
            if (linksArr != null) {
                val urls = (0 until linksArr.length()).mapNotNull { linksArr.optString(it).takeIf { u -> u.isNotBlank() } }
                SwarmState.addDeliverableLinks(profileId, urls)
            }

            if (allowAutoClick && SwarmBus.isClarificationQuestion(preview)) {
                val clicked = evalJs(
                    webView,
                    """
                    (function() {
                        const btns = Array.from(document.querySelectorAll('button'))
                            .filter(b => {
                                const t = (b.innerText || '').trim();
                                return t.length > 15 && t.length < 160 && !t.includes('Done') && !t.includes('Desktop');
                            });
                        if (btns.length > 0) {
                            btns[btns.length - 1].click();
                            return 'CLICKED_CARD';
                        }
                        return 'NO_CARD';
                    })();
                    """.trimIndent()
                )
                if (clicked.contains("CLICKED_CARD")) {
                    delay(1500L)
                    CookieManager.getInstance().flush()
                    return CloudPollResult(false, "Auto-selected ✓", preview, autoClicked = true)
                }
            }

            val done = !working && !warming && SwarmBus.isValidWorkerOutput(preview)
            CloudPollResult(
                isDone = done,
                notice = if (done) "Ready ✓" else if (warming) "Warming up..." else hint.take(28),
                preview = preview,
                isWarming = warming
            )
        } catch (_: Exception) {
            CloudPollResult(false, "Cloud active...", "")
        }
    }

    private suspend fun runCollectToMain(workerIds: List<String>, originalGoal: String, runId: String) {
        if (workerIds.isEmpty()) {
            SwarmState.banner("No active workers to collect from.")
            return
        }
        SwarmState.setRunning(true)
        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 65, shortNotice = "Collecting files...")
        val verifiedOutputs = linkedMapOf<String, String>()
        val allCollectedFiles = mutableListOf<CollectedWorkerFile>()

        val batches = workerIds.chunked(3)
        for (batch in batches) {
            SwarmState.banner("File Bridge collecting ${batch.joinToString(", ")} -> MAIN_30B...")
            updateNotif("Collecting files from ${batch.joinToString(", ")}...")
            val bundles = coroutineScope {
                batch.map { workerId ->
                    async {
                        SwarmState.updateStatus(workerId, AgentStatus.RUNNING_IN_CLOUD, progress = 94, shortNotice = "Packaging file...")
                        workerId to scrapeWorkerOutputAndFiles(workerId, runId)
                    }
                }.awaitAll()
            }
            for ((workerId, bundle) in bundles) {
                if (SwarmBus.isValidWorkerOutput(bundle.text)) {
                    verifiedOutputs[workerId] = bundle.text
                    allCollectedFiles.addAll(bundle.files)
                    SwarmState.updateStatus(workerId, AgentStatus.COLLECTED, bundle.text, progress = 100, shortNotice = "File Sent ✓")
                    SwarmState.addLog(workerId, "FILE_BRIDGE ✓", "Captured ${bundle.files.size} file(s) + ${bundle.text.length} chars.")
                } else {
                    SwarmState.updateStatus(workerId, AgentStatus.RUNNING_IN_CLOUD, bundle.text, progress = 85, shortNotice = "Pending output")
                }
            }
        }

        if (verifiedOutputs.isEmpty()) {
            SwarmState.banner("No verified worker output for $runId yet. Check worker tiles.")
            SwarmState.updateStatus("MAIN_30B", AgentStatus.ERROR, progress = 0, shortNotice = "0 worker files")
            return
        }

        val attachedNames = allCollectedFiles.map { it.name }
        val filesJson = JSONArray().apply {
            allCollectedFiles.forEach { f ->
                put(JSONObject().apply {
                    put("name", f.name)
                    put("mime", f.mime)
                    put("b64", f.b64)
                })
            }
        }.toString()

        SwarmState.banner("Uploading ${allCollectedFiles.size} real worker files to MAIN_30B...")
        updateNotif("Uploading ${allCollectedFiles.size} files to MAIN_30B...")
        SwarmState.updateStatus("MAIN_30B", AgentStatus.PLANNING, progress = 82, shortNotice = "Synthesizing files...")
        SwarmState.addLog("MAIN_30B", "ATTACH_FILES", "Attaching ${allCollectedFiles.size} worker files: ${attachedNames.joinToString(", ")}")

        val masterPayload = SwarmBus.buildMasterSynthesisPayload(originalGoal, verifiedOutputs, attachedNames, runId)
        val finalResp = sendAndWaitForDelta(
            profileId = "MAIN_30B",
            prompt = masterPayload,
            encodedAttachmentsJson = filesJson,
            maxWaitMs = 45000L,
            waitUntilComplete = true,
            forceFreshThread = false,
            runId = runId
        )
        if (finalResp != null) {
            SwarmState.updateStatus("MAIN_30B", AgentStatus.COLLECTED, finalResp, progress = 100, shortNotice = "Merged ✓")
            SwarmState.addLog("MAIN_30B", "FINAL_MERGE ✓", "Synthesized ${allCollectedFiles.size} real worker files in MAIN_30B.")
            SwarmState.banner("100% Complete ✓ ${allCollectedFiles.size} worker files merged in MAIN_30B!")
        }
    }

    private suspend fun dispatchWorkerTask(
        workerId: String,
        subTaskDisplay: String,
        envelopePrompt: String,
        encodedAttachmentsJson: String,
        runId: String
    ): Boolean {
        SwarmState.updateStatus(workerId, AgentStatus.LOADING, assignedTask = subTaskDisplay, progress = 20, shortNotice = "Connecting...")
        SwarmState.addLog(workerId, "ASSIGNED", subTaskDisplay.take(160))
        SwarmState.updateStatus(workerId, AgentStatus.DISPATCHING, progress = 38, shortNotice = "Sending [$runId]...")
        var resp: String? = null
        for (attempt in 1..2) {
            resp = sendAndWaitForDelta(
                profileId = workerId,
                prompt = envelopePrompt,
                encodedAttachmentsJson = encodedAttachmentsJson,
                maxWaitMs = 12000L,
                waitUntilComplete = false,
                forceFreshThread = true,
                runId = runId
            )
            if (resp != null) break
            if (attempt == 1) {
                SwarmState.updateStatus(workerId, AgentStatus.LOADING, progress = 25, shortNotice = "Retrying...")
                delay(1200L)
            }
        }
        return if (resp == null) {
            SwarmState.markLoggedIn(applicationContext, workerId, false)
            SwarmState.updateStatus(workerId, AgentStatus.NEEDS_LOGIN, "Session expired", progress = 0, shortNotice = "Sign in")
            SwarmState.addLog(workerId, "LOGIN_REQ", "Session not logged in. Marked unready.", isError = true)
            false
        } else {
            SwarmState.updateStatus(workerId, AgentStatus.RUNNING_IN_CLOUD, resp, assignedTask = subTaskDisplay, progress = 50, shortNotice = "Warming / Active...")
            SwarmState.addLog(workerId, "ACTIVE 50%", "SwarmBus envelope delivered.")
            true
        }
    }

    private suspend fun waitForComposerReady(webView: WebView, maxWaitMs: Long = 16000L): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < maxWaitMs) {
            val ready = evalJs(
                webView,
                "(function(){ return !!document.querySelector('textarea, [contenteditable=\"true\"], input[type=\"text\"]'); })();"
            )
            if (ready.contains("true")) {
                delay(500L)
                return true
            }
            delay(400L)
        }
        return false
    }

    private suspend fun sendAndWaitForDelta(
        profileId: String,
        prompt: String,
        encodedAttachmentsJson: String,
        maxWaitMs: Long,
        waitUntilComplete: Boolean,
        forceFreshThread: Boolean,
        runId: String
    ): String? {
        val webView = getOrWarmWebView(profileId, forceFreshThread = forceFreshThread) ?: return null

        val preLenStr = evalJs(webView, "(function(){ return (document.body ? document.body.innerText.length : 0); })();")
        val preLen = preLenStr.trim().toIntOrNull() ?: 0
        val runMarkerQuoted = JSONObject.quote("RUN_ID:$runId")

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
                    if (setter) setter.call(box, ''); else box.value = '';
                    const inserted = document.execCommand ? document.execCommand('insertText', false, text) : false;
                    if (!inserted || (box.value || '').trim().length < 5) {
                        if (setter) setter.call(box, text); else box.value = text;
                    }
                    box.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
                    box.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                    box.innerText = text;
                    box.dispatchEvent(new InputEvent('input', { bubbles: true }));
                }
                setTimeout(() => {
                    const btn = document.querySelector('button[type="submit"], button[aria-label*="Send"], button[aria-label*="send"]');
                    if (btn && !btn.disabled) btn.click();
                    else box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                }, files.length > 0 ? 1500 : 550);
                return 'SENT';
            })();
        """.trimIndent()

        val res = evalJs(webView, injectScript)
        if (res.contains("NO_COMPOSER")) return null

        // Verify composer actually cleared/submitted (prevents W01 stuck on "Still sending")
        delay(1200L)
        repeat(3) {
            val stillInBox = evalJs(
                webView,
                """
                (function() {
                    const box = document.querySelector('textarea, [contenteditable="true"], input[type="text"]');
                    if (!box) return '0';
                    const val = (box.value !== undefined ? box.value : box.innerText) || '';
                    if (val.trim().length > 0) {
                        const btn = document.querySelector('button[type="submit"], button[aria-label*="Send"], button[aria-label*="send"]');
                        if (btn && !btn.disabled) btn.click();
                        else box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                        return String(val.trim().length);
                    }
                    return '0';
                })();
                """.trimIndent()
            )
            if (stillInBox.trim('"').toIntOrNull() == 0) return@repeat
            delay(700L)
        }
        delay(900L)
        val promptSignature = prompt.lines().lastOrNull { it.isNotBlank() }?.take(60) ?: ""
        val sigQuoted = JSONObject.quote(promptSignature)

        var latestDelta = ""
        var previousDelta = ""
        var stableHits = 0
        val startTime = System.currentTimeMillis()

        while (System.currentTimeMillis() - startTime < maxWaitMs) {
            delay(2200L)
            val pollRaw = evalJs(
                webView,
                """
                (function() {
                    const full = document.body ? document.body.innerText : '';
                    let delta = full.slice($preLen);
                    const sig = $sigQuoted;
                    if (sig) {
                        const sigIdx = delta.lastIndexOf(sig);
                        if (sigIdx >= 0) delta = delta.slice(sigIdx + sig.length);
                    }
                    const stopBtn = !!document.querySelector('button[aria-label*="Stop"], button[aria-label*="stop"], button svg rect');
                    const links = Array.from(document.querySelectorAll('a[href]'))
                        .map(a => a.href)
                        .filter(h => h.includes('download') || h.includes('blob') || h.includes('asset') || h.includes('file') || h.includes('.epub') || h.includes('.pdf'));
                    return JSON.stringify({ stop: stopBtn, delta: delta.trim(), links: links.slice(-5) });
                })();
                """.trimIndent()
            )
            try {
                val obj = JSONObject(unquoteJsString(pollRaw))
                latestDelta = obj.optString("delta", "")
                val isStopping = obj.optBoolean("stop", false)
                val linksArr = obj.optJSONArray("links")
                if (linksArr != null) {
                    val urls = (0 until linksArr.length()).mapNotNull { linksArr.optString(it).takeIf { u -> u.isNotBlank() } }
                    SwarmState.addDeliverableLinks(profileId, urls)
                }
                val hasRunInDom = evalJs(webView, "(function(){ return (document.body && document.body.innerText.includes(" + runMarkerQuoted + ")) ? '1' : '0'; })();").contains("1")
                if (!waitUntilComplete && hasRunInDom && latestDelta.isNotBlank() && !latestDelta.lowercase().endsWith("still sending") && latestDelta.lowercase() != "message") break
                if (waitUntilComplete && !isStopping && latestDelta.length > 40) {
                    if (latestDelta == previousDelta) {
                        stableHits++
                        if (stableHits >= 1) break
                    } else {
                        stableHits = 0
                    }
                }
                previousDelta = latestDelta
            } catch (_: Exception) {}
        }

        CookieManager.getInstance().flush()
        return latestDelta.ifBlank { "Dispatched to Muse cloud." }
    }

    private suspend fun scrapeWorkerOutputAndFiles(profileId: String, runId: String): WorkerBundle {
        val webView = getOrWarmWebView(profileId, forceFreshThread = false) ?: return WorkerBundle("", emptyList())
        val collectedFiles = mutableListOf<CollectedWorkerFile>()
        val runMarker = JSONObject.quote("RUN_ID:$runId")
        val doneMarker = JSONObject.quote("[DONE_${profileId}_$runId]")
        return try {
            // Pull any BlobSpy-captured files directly from memory + slice ONLY after RUN_ID:$runId
            val scraped = evalJs(
                webView,
                """
                (function() {
                    const blobs = (window.__swarmBlobs || []).slice(-3);
                    const links = Array.from(document.querySelectorAll('a[href]'))
                        .map(a => ({ href: a.href, name: (a.download || a.innerText || '').trim() }))
                        .filter(x => x.href.includes('download') || x.href.includes('blob') || x.href.includes('asset') || x.href.includes('file') || x.href.includes('.epub') || x.href.includes('.pdf') || x.href.includes('.md') || x.href.includes('.json'))
                        .slice(-3);
                    const full = document.body ? document.body.innerText : '';
                    const rIdx = full.lastIndexOf($runMarker);
                    if (rIdx < 0) return JSON.stringify({ text: '', links: [], blobs: [] });
                    const afterRun = full.slice(rIdx);
                    const dIdx = afterRun.indexOf($doneMarker);
                    if (dIdx < 0) return JSON.stringify({ text: '', links: [], blobs: [] });
                    let reply = afterRun.slice(dIdx + $doneMarker.length);
                    reply = reply.split($doneMarker).join('').replace(/\[DONE_W\d+[^\]]*\]/g, '').trim();
                    return JSON.stringify({
                        text: reply.slice(-3500),
                        links: links,
                        blobs: blobs
                    });
                })();
                """.trimIndent()
            )
            val obj = JSONObject(unquoteJsString(scraped))
            val text = obj.optString("text", "")
            val linksArr = obj.optJSONArray("links")
            val blobsArr = obj.optJSONArray("blobs")

            if (blobsArr != null) {
                for (i in 0 until blobsArr.length()) {
                    val b = blobsArr.optJSONObject(i) ?: continue
                    val b64 = b.optString("b64", "")
                    if (b64.isNotBlank()) {
                        val mime = b.optString("mime", "application/octet-stream")
                        val rawName = b.optString("name", "").ifBlank { "${profileId}_${runId}_blob_$i" }
                        collectedFiles.add(CollectedWorkerFile(rawName, mime, b64))
                    }
                }
            }

            val candidateUrls = mutableListOf<Pair<String, String>>()
            if (linksArr != null) {
                for (i in 0 until linksArr.length()) {
                    val linkObj = linksArr.optJSONObject(i) ?: continue
                    val href = linkObj.optString("href")
                    if (href.isNotBlank()) {
                        val rawName = linkObj.optString("name").replace(Regex("[^a-zA-Z0-9._-]"), "_").take(32)
                        candidateUrls.add(href to "${profileId}_${rawName.ifBlank { "file_$i" }}")
                    }
                }
            }
            pendingDownloads[profileId]?.let { dlList ->
                synchronized(dlList) {
                    dlList.forEachIndexed { idx, u ->
                        if (candidateUrls.none { it.first == u }) {
                            candidateUrls.add(u to "${profileId}_download_$idx")
                        }
                    }
                }
            }

            if (candidateUrls.isNotEmpty()) {
                SwarmState.addDeliverableLinks(profileId, candidateUrls.map { it.first })
                for ((href, name) in candidateUrls.takeLast(3)) {
                    val fetched = fetchFileInWebView(webView, href, name)
                    if (fetched != null) {
                        collectedFiles.add(fetched)
                    }
                }
            }

            if (collectedFiles.isEmpty() && SwarmBus.isValidWorkerOutput(text)) {
                val mdBytes = text.toByteArray(Charsets.UTF_8)
                val mdB64 = Base64.encodeToString(mdBytes, Base64.NO_WRAP)
                collectedFiles.add(CollectedWorkerFile("${profileId}_deliverable.md", "text/markdown", mdB64))
            }

            WorkerBundle(text, collectedFiles)
        } catch (_: Exception) {
            WorkerBundle("", emptyList())
        }
    }

    private suspend fun fetchFileInWebView(webView: WebView, url: String, fallbackName: String): CollectedWorkerFile? {
        return try {
            val urlQuoted = JSONObject.quote(url)
            evalJs(
                webView,
                """
                (function() {
                    window.__swarmFetched = null;
                    fetch($urlQuoted, { credentials: 'include' })
                        .then(async r => {
                            const mime = r.headers.get('content-type') || 'application/octet-stream';
                            const buf = await r.arrayBuffer();
                            if (buf.byteLength > 3 * 1024 * 1024) {
                                window.__swarmFetched = JSON.stringify({ error: 'too_large' });
                                return;
                            }
                            const bytes = new Uint8Array(buf);
                            let bin = '';
                            for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
                            window.__swarmFetched = JSON.stringify({ b64: btoa(bin), mime: mime });
                        })
                        .catch(e => { window.__swarmFetched = JSON.stringify({ error: String(e) }); });
                    return 'STARTED';
                })();
                """.trimIndent()
            )
            repeat(12) {
                delay(400L)
                val res = evalJs(webView, "(function(){ return window.__swarmFetched || ''; })();")
                val clean = unquoteJsString(res)
                if (clean.startsWith("{")) {
                    val o = JSONObject(clean)
                    val b64 = o.optString("b64", "")
                    if (b64.isNotBlank()) {
                        val mime = o.optString("mime", "application/octet-stream")
                        val ext = when {
                            mime.contains("epub") -> ".epub"
                            mime.contains("pdf") -> ".pdf"
                            mime.contains("json") -> ".json"
                            mime.contains("markdown") -> ".md"
                            else -> ""
                        }
                        val finalName = if (fallbackName.contains(".")) fallbackName else "$fallbackName$ext"
                        return CollectedWorkerFile(finalName, mime, b64)
                    }
                    return null
                }
            }
            null
        } catch (_: Exception) {
            null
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
            msg.contains("useLandingImages", true) ||
            msg.contains("useLandingVideo", true) ||
            msg.contains("landing artwork", true) ||
            msg.contains("landing video", true) ||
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

    private suspend fun runHybridCloudRelay(relayUrl: String, prompt: String, targetIds: List<String>): Boolean {
        SwarmState.setRunning(true)
        SwarmState.resetBatch(targetIds)
        return withContext(Dispatchers.IO) {
            try {
                val conn = (URL(relayUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 8000
                    readTimeout = 45000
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
                        SwarmState.updateStatus(it, AgentStatus.DONE, body.take(240), progress = 100, shortNotice = "Cloud Relay ✓")
                    }
                    SwarmState.updateStatus("MAIN_30B", AgentStatus.COLLECTED, body.take(400), progress = 100, shortNotice = "Relay Merged ✓")
                    SwarmState.addLog("HYBRID", "OK", "Cloud Relay completed ${targetIds.size} agents.")
                    true
                } else {
                    SwarmState.addLog("HYBRID", "ERR $code", body.take(200), isError = true)
                    false
                }
            } catch (e: Exception) {
                SwarmState.addLog("HYBRID", "FALLBACK", e.message ?: "Relay offline", isError = true)
                false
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
            .setContentTitle("MuseSwarm v13 RunNonce")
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

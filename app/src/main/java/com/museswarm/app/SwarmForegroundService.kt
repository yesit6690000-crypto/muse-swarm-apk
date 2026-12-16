package com.museswarm.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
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
import org.json.JSONObject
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
            SwarmState.log("Swarm stopped by user.")
            stopSelf()
            return START_NOT_STICKY
        }

        val prompt = intent?.getStringExtra(EXTRA_PROMPT) ?: "Run your task"
        val targetIds = intent?.getStringArrayListExtra(EXTRA_IDS) ?: arrayListOf()

        startForeground(NOTIF_ID, buildNotification("Initializing ${targetIds.size} Muse agents..."))
        acquireWakeLock()

        activeJob?.cancel()
        activeJob = scope.launch {
            runSequentialPool(prompt, targetIds)
            releaseWakeLock()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun runSequentialPool(prompt: String, targetIds: List<String>) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            SwarmState.log("ERROR: Device WebView does not support MULTI_PROFILE. Update Android System WebView.")
            SwarmState.setRunning(false)
            return
        }

        SwarmState.setRunning(true)
        SwarmState.resetBatch(targetIds)

        for ((idx, profileId) in targetIds.withIndex()) {
            SwarmState.log("[${idx + 1}/${targetIds.size}] Loading $profileId...")
            updateNotif("Dispatching $profileId (${idx + 1}/${targetIds.size})")
            dispatchSingleProfile(profileId, prompt)
            delay(2500L)
        }

        SwarmState.setRunning(false)
        SwarmState.log("All ${targetIds.size} profiles triggered! Muse agents continue running in cloud.")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun dispatchSingleProfile(profileId: String, prompt: String) {
        SwarmState.updateStatus(profileId, AgentStatus.LOADING)
        val webView = WebView(applicationContext)
        try {
            ProfileStore.getInstance().getOrCreateProfile(profileId)
            WebViewCompat.setProfile(webView, profileId)

            webView.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
            }

            val loaded = loadUrlAndWait(webView, "https://muse.ai")
            if (!loaded) {
                SwarmState.updateStatus(profileId, AgentStatus.ERROR, "Timeout")
                return
            }

            delay(3500L)

            SwarmState.updateStatus(profileId, AgentStatus.DISPATCHING)
            val jsonPrompt = JSONObject.quote(prompt)

            val script = """
                (function() {
                    const box = document.querySelector('textarea, [contenteditable="true"]');
                    if (!box) return 'NO_COMPOSER';
                    const text = $jsonPrompt;
                    box.focus();
                    if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                        const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')?.set;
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
                    }, 350);
                    return 'SENT';
                })();
            """.trimIndent()

            val jsResult = evalJs(webView, script)

            if (jsResult.contains("NO_COMPOSER")) {
                SwarmState.updateStatus(profileId, AgentStatus.NEEDS_LOGIN, "Sign in needed")
            } else {
                delay(5000L)
                SwarmState.updateStatus(profileId, AgentStatus.RUNNING_IN_CLOUD, "Dispatched")
            }
        } catch (e: Exception) {
            SwarmState.updateStatus(profileId, AgentStatus.ERROR, e.message ?: "Error")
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
                delay(20000L)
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
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(chan)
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
            .setContentTitle("MuseSwarm 1+30 Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .build()
    }

    private fun updateNotif(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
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
    }
}

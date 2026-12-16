package com.museswarm.app

import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.LinkedHashMap

object MuseWebViewPool {
    private const val MAX_ACTIVE_WEBVIEWS = 5
    private const val TARGET_URL = "https://muse.ai"
    private val mainHandler = Handler(Looper.getMainLooper())

    private val lruPool = object : LinkedHashMap<String, WebView>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WebView>?): Boolean {
            if (size > MAX_ACTIVE_WEBVIEWS && eldest != null && eldest.key != "MAIN_30B") {
                val wv = eldest.value
                mainHandler.post {
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
                wrappers.remove(eldest.key)
                FileBridge.log("LRU evicted ${eldest.key} from RAM (ProfileStore kept)")
                return true
            }
            return false
        }
    }

    private val wrappers = HashMap<String, MutableContextWrapper>()
    val readyProfiles = HashSet<String>()

    var onFileChooserCallback: ((android.webkit.ValueCallback<Array<android.net.Uri>>?) -> Boolean)? = null

    fun getOrCreate(
        profileId: String,
        context: Context,
        desktopMode: Boolean = false
    ): WebView {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "MuseWebViewPool.getOrCreate MUST be called on Main Thread"
        }

        val existing = lruPool[profileId]
        if (existing != null) {
            wrappers[profileId]?.baseContext = context
            existing.onResume()
            return existing
        }

        val wrapper = MutableContextWrapper(context)
        val wv = WebView(wrapper).apply {
            layoutParams = ViewGroup.LayoutParams(1080, 1920)
            measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1080, 1920)
        }

        WebViewConfigurator.configure(wv, profileId, desktopMode)

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null) {
                    WebViewConfigurator.injectUltraBridge(view)
                    readyProfiles.add(profileId)
                    if (FileBridge.workerStates[profileId] == null) {
                        FileBridge.workerStates[profileId] = "READY"
                    }
                }
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                val msg = consoleMessage?.message() ?: return true
                if (msg.contains("pagead") || msg.contains("adsctp") || msg.contains("Content Security Policy")) {
                    return true
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: android.webkit.ValueCallback<Array<android.net.Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (FileBridge.pendingMainUploads.isNotEmpty() && profileId == "MAIN_30B") {
                    val uris = FileBridge.pendingMainUploads.toTypedArray()
                    FileBridge.pendingMainUploads.clear()
                    filePathCallback?.onReceiveValue(uris)
                    FileBridge.log("Auto-attached ${uris.size} files to MAIN_30B!")
                    return true
                }
                return onFileChooserCallback?.invoke(filePathCallback) ?: false
            }
        }

        wv.loadUrl(TARGET_URL)
        wrappers[profileId] = wrapper
        lruPool[profileId] = wv
        return wv
    }

    fun detachFromParent(profileId: String) {
        val wv = lruPool[profileId] ?: return
        (wv.parent as? ViewGroup)?.removeView(wv)
    }
}

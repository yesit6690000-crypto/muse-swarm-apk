package com.museswarm.app

import android.content.Context
import android.view.ViewGroup
import android.webkit.WebView
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared application-scoped WebView pool.
 * Both SwarmForegroundService and ProfileBrowserScreen reuse the exact same live WebView
 * per profileId—eliminating repeated "Hydrating..." and "is warming up" cold-starts.
 */
object MuseWebViewPool {
    private val pool = ConcurrentHashMap<String, WebView>()

    fun getExisting(profileId: String): WebView? = pool[profileId]

    fun getOrCreate(appContext: Context, profileId: String): WebView {
        return pool.getOrPut(profileId) {
            WebView(appContext.applicationContext).apply {
                WebViewConfigurator.configureForMuse(this, profileId)
            }
        }
    }

    fun detachFromParent(webView: WebView) {
        (webView.parent as? ViewGroup)?.removeView(webView)
    }

    fun clearProfile(profileId: String) {
        pool.remove(profileId)?.let { wv ->
            try {
                detachFromParent(wv)
                wv.stopLoading()
                wv.destroy()
            } catch (_: Exception) {}
        }
    }
}

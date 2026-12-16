package com.museswarm.app

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

object WebViewConfigurator {
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, desktopMode: Boolean = false) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = desktopMode
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = if (desktopMode) DESKTOP_UA else MOBILE_UA
        }
    }

    fun injectUltraBridge(webView: WebView) {
        val js = """
            (function() {
              if (window.__ultraBridgeInstalled) return;
              window.__ultraBridgeInstalled = true;
              window.__capturedPayloads = [];
              const origFetch = window.fetch;
              window.fetch = async function(...args) {
                const res = await origFetch.apply(this, args);
                try {
                  const clone = res.clone();
                  const ct = (clone.headers.get('content-type') || '').toLowerCase();
                  if (ct.includes('json') || ct.includes('text') || ct.includes('markdown') || ct.includes('epub')) {
                    const bodyText = await clone.text();
                    if (bodyText && bodyText.length > 200) {
                      window.__capturedPayloads.push({
                        url: String(args[0] || ''),
                        type: ct,
                        text: bodyText.slice(0, 120000),
                        ts: Date.now()
                      });
                      if (window.__capturedPayloads.length > 10) window.__capturedPayloads.shift();
                    }
                  }
                } catch (e) {}
                return res;
              };
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }
}

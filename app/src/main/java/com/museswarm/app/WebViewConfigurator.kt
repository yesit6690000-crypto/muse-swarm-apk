package com.museswarm.app

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

object WebViewConfigurator {
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    class SwarmJsBridge(private val profileId: String) {
        @JavascriptInterface
        fun onPayloadCaptured(url: String, contentType: String, text: String) {
            if (text.length > 80) {
                FileBridge.workerPayloads[profileId] = text
                FileBridge.workerStates[profileId] = "CAPTURED"
                FileBridge.log("$profileId captured ${text.length} chars ($contentType) from ${url.take(40)}")
            }
        }

        @JavascriptInterface
        fun onBlobCaptured(fileName: String, mimeType: String, base64Data: String) {
            if (mimeType.startsWith("image/") || mimeType.startsWith("video/")) return
            val targetName = if (fileName.isBlank()) "${profileId}_blob.dat" else "${profileId}_$fileName"
            FileBridge.saveBinaryBase64(targetName, base64Data)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, profileId: String, desktopMode: Boolean = false) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(webView, profileId)
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileId)
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(webView, true)
        } else {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
        }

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

        webView.addJavascriptInterface(SwarmJsBridge(profileId), "SwarmBridge")
    }

    fun injectUltraBridge(webView: WebView) {
        val js = """
            (function() {
              if (window.__ultraBridgeV17) return;
              window.__ultraBridgeV17 = true;

              function cleanSSE(raw) {
                if (!raw.includes('data:')) return raw;
                let out = [];
                for (const line of raw.split('\n')) {
                  if (!line.startsWith('data:')) continue;
                  const payload = line.slice(5).trim();
                  if (!payload || payload === '[DONE]') continue;
                  try {
                    const j = JSON.parse(payload);
                    const chunk = j.delta || j.text || j.content || j?.choices?.[0]?.delta?.content || j?.candidates?.[0]?.content?.parts?.[0]?.text;
                    if (typeof chunk === 'string') out.push(chunk);
                  } catch { out.push(payload); }
                }
                return out.length ? out.join('') : raw;
              }

              const origFetch = window.fetch;
              window.fetch = async function(...args) {
                const res = await origFetch.apply(this, args);
                try {
                  const clone = res.clone();
                  const ct = (clone.headers.get('content-type') || '').toLowerCase();
                  if (ct.includes('json') || ct.includes('text') || ct.includes('event-stream') || ct.includes('markdown')) {
                    const rawText = await clone.text();
                    const cleaned = ct.includes('event-stream') ? cleanSSE(rawText) : rawText;
                    if (cleaned && cleaned.length > 100 && window.SwarmBridge) {
                      window.SwarmBridge.onPayloadCaptured(String(args[0] || ''), ct, cleaned.slice(0, 300000));
                    }
                  }
                } catch (e) {}
                return res;
              };

              const origOpen = XMLHttpRequest.prototype.open;
              XMLHttpRequest.prototype.open = function(method, url) {
                this._swarmUrl = url;
                return origOpen.apply(this, arguments);
              };
              const origSend = XMLHttpRequest.prototype.send;
              XMLHttpRequest.prototype.send = function() {
                this.addEventListener('load', function() {
                  try {
                    if (typeof this.responseText === 'string' && this.responseText.length > 120 && window.SwarmBridge) {
                      window.SwarmBridge.onPayloadCaptured(String(this._swarmUrl || ''), 'xhr', this.responseText.slice(0, 300000));
                    }
                  } catch (e) {}
                });
                return origSend.apply(this, arguments);
              };

              const origCreateObjectURL = URL.createObjectURL;
              URL.createObjectURL = function(obj) {
                try {
                  if (obj instanceof Blob && obj.type && !obj.type.startsWith('image/') && !obj.type.startsWith('video/')) {
                    const reader = new FileReader();
                    reader.onloadend = function() {
                      if (window.SwarmBridge && reader.result) {
                        window.SwarmBridge.onBlobCaptured('export_' + Date.now() + '.bin', obj.type, reader.result);
                      }
                    };
                    reader.readAsDataURL(obj);
                  }
                } catch (e) {}
                return origCreateObjectURL.apply(this, arguments);
              };
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    fun injectPrompt(webView: WebView, promptText: String) {
        val escaped = org.json.JSONObject.quote(promptText)
        val js = """
            (function() {
              const text = $escaped;
              const el = document.querySelector('textarea, [contenteditable="true"], div[role="textbox"]');
              if (!el) return 'NO_INPUT';
              el.focus();
              if (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') {
                const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')?.set;
                if (setter) setter.call(el, text); else el.value = text;
                el.dispatchEvent(new Event('input', { bubbles: true }));
              } else {
                document.execCommand('selectAll', false, null);
                document.execCommand('insertText', false, text);
                el.dispatchEvent(new InputEvent('input', { bubbles: true, data: text }));
              }
              setTimeout(() => {
                const btn = document.querySelector('button[type="submit"], button[aria-label*="Send" i], button[data-testid*="send" i]');
                if (btn && !btn.disabled) btn.click();
              }, 350);
              return 'DISPATCHED';
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }
}

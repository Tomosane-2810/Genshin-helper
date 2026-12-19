package com.genshinhelper.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

class WebMapController(private val context: Context) {

    private var webView: WebView? = null
    private var attached = false
    @Volatile private var currentUrl: String = ""

    private val desktopUserAgent =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private inner class GhJsBridge {
        @JavascriptInterface
        fun request(method: String, path: String, bodyJson: String): String {
            if (!isSupportedMapUrl(currentUrl)) {
                return """{"ok":false,"status":403,"data":null,"error":"Forbidden origin"}"""
            }
            return EngineHolder.handleWebRequest(context, method, path, bodyJson)
        }
    }

    // shortcut: HoYoLAB only until AppSample/Kongying calibration is wired on mobile.
    private fun isSupportedMapUrl(url: String): Boolean {
        val uri = try { Uri.parse(url) } catch (_: Throwable) { return false }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path ?: ""
        return (host == "hoyolab.com" || host.endsWith(".hoyolab.com")) && path.contains("/interactive-map/")
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun createOrGetWebView(lang: String = "vi"): WebView {
        webView?.let { return it }
        val wv = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.userAgentString = desktopUserAgent
            addJavascriptInterface(GhJsBridge(), "GHMobileBridge")
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    currentUrl = url ?: ""
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    currentUrl = url ?: ""
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    currentUrl = url ?: ""
                    if (view != null && url != null && isSupportedMapUrl(url)) {
                        injectExtensionScripts(view)
                    }
                }
            }
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)
        webView = wv
        loadHoyolab(lang)
        return wv
    }

    private fun readAssetText(path: String): String {
        return context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun injectExtensionScripts(wv: WebView) {
        val scripts = listOf(
            "mobile_bridge_shim.js",
            "web/i18n.js",
            "web/coord_transform.js",
            "web/providers_registry.js",
            "web/page_main.js"
        )
        for (asset in scripts) {
            try {
                val js = readAssetText(asset)
                wv.evaluateJavascript(js, null)
            } catch (_: Throwable) {
                // Keep loading remaining scripts if an optional file is absent.
            }
        }
        wv.evaluateJavascript("if(window.__ghMobileNotifyReady){window.__ghMobileNotifyReady();}", null)
        notifyVisibility(attached)
    }

    fun loadHoyolab(lang: String = "vi") {
        val wv = webView ?: return
        val hyLang = when (lang) {
            "vi" -> "vi-vn"
            "ja" -> "ja-jp"
            "ru" -> "ru-ru"
            else -> "en-us"
        }
        wv.loadUrl("https://act.hoyolab.com/ys/app/interactive-map/index.html?lang=$hyLang#/map/2")
    }

    fun reload() {
        webView?.reload()
    }

    fun notifyVisibility(visible: Boolean) {
        attached = visible
        EngineHolder.handleWebRequest(
            context,
            "POST",
            "/tab_visibility",
            JSONObject().put("visible", visible).toString()
        )
    }

    fun pushEvents(eventsJson: String) {
        val wv = webView ?: return
        if (eventsJson.isBlank() || eventsJson == "[]") return
        val quoted = JSONObject.quote(eventsJson)
        wv.post {
            wv.evaluateJavascript("if(window.__ghMobilePushEvents){window.__ghMobilePushEvents($quoted);}", null)
        }
    }

    fun destroy() {
        webView?.destroy()
        webView = null
        attached = false
    }
}

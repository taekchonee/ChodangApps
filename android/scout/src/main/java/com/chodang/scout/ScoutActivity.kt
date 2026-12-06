package com.chodang.scout

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient

class ScoutActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var store: ScoutStore

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ScoutStore(this)
        val bridge = ScoutBridge(this, store)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(bridge, "ScoutBridge")
            webViewClient = WebViewClient()
            loadUrl("file:///android_asset/web/scout.html")
        }
        setContentView(webView)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.evaluateJavascript("window.__onScoutResume && window.__onScoutResume();", null)
        }
    }

    fun notifyUploadResult(ok: Boolean, code: String, message: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                val safeCode = org.json.JSONObject.quote(code)
                val safeMsg = org.json.JSONObject.quote(message)
                webView.evaluateJavascript(
                    "window.__onUploadResult && window.__onUploadResult($ok, $safeCode, $safeMsg);",
                    null
                )
            }
        }
    }
}

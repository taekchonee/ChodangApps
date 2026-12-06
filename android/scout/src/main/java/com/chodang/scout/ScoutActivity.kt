package com.chodang.scout

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient

class ScoutActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var store: ScoutStore
    private lateinit var bridge: ScoutBridge
    private var pendingAutoUpload = false

    companion object {
        const val EXTRA_AUTO_UPLOAD = "extra_auto_upload"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ScoutStore(this)
        bridge = ScoutBridge(this, store)
        if (intent?.getBooleanExtra(EXTRA_AUTO_UPLOAD, false) == true) {
            pendingAutoUpload = true
        }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(bridge, "ScoutBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    triggerPendingAutoUploadIfReady()
                }
            }
            loadUrl("file:///android_asset/web/scout.html")
        }
        setContentView(webView)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTO_UPLOAD, false) == true) {
            pendingAutoUpload = true
            triggerPendingAutoUploadIfReady()
        }
    }

    override fun onResume() {
        super.onResume()
        syncFromClipboard()
        if (::webView.isInitialized) {
            webView.evaluateJavascript("window.__onScoutResume && window.__onScoutResume();", null)
        }
        triggerPendingAutoUploadIfReady()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && syncFromClipboard() && ::webView.isInitialized) {
            webView.evaluateJavascript("window.__onScoutResume && window.__onScoutResume();", null)
        }
    }

    fun syncFromClipboard(): Boolean {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val txt = runCatching {
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull().orEmpty()
        return store.saveFromClipboard(txt)
    }

    private fun triggerPendingAutoUploadIfReady() {
        if (!pendingAutoUpload) return
        val report = store.getReport()
        val base = store.suggestedWebServerUrl()
        if (report.grade != ScoutGrade.NOT_SCANNED && report.grade != ScoutGrade.GRADE_C && base.isNotBlank()) {
            pendingAutoUpload = false
            intent?.removeExtra(EXTRA_AUTO_UPLOAD)
            webView.postDelayed({
                if (::webView.isInitialized) {
                    webView.evaluateJavascript("window.__onAutoUploadStarted && window.__onAutoUploadStarted();", null)
                }
                bridge.uploadSessionAndOpenBrowser()
            }, 350L)
        } else if (report.grade == ScoutGrade.GRADE_C || base.isBlank()) {
            pendingAutoUpload = false
            intent?.removeExtra(EXTRA_AUTO_UPLOAD)
        }
    }

    fun openBrowser(url: String) {
        runOnUiThread {
            runCatching {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
            }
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

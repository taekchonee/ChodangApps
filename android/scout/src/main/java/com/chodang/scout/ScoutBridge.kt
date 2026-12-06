package com.chodang.scout

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class ScoutBridge(
    private val activity: ScoutActivity,
    private val store: ScoutStore
) {
    @JavascriptInterface
    fun getStateJson(): String = JSONObject()
        .put("accessibilityConnected", ScoutAccessibilityService.instance != null)
        .put("devUpdateUrl", store.devUpdateUrl)
        .put("webServerUrl", store.suggestedWebServerUrl())
        .put("pairingCode", store.pairingCode)
        .put("report", store.getReport().toJson())
        .toString()

    @JavascriptInterface
    fun startScoutFlow() {
        activity.runOnUiThread {
            val svc = ScoutAccessibilityService.instance
            if (svc == null) {
                store.pendingAutoScout = true
                Toast.makeText(activity, "목록에서 '포스 선발대 진단'을 켜 주세요. 켜면 바로 시작됩니다!", Toast.LENGTH_LONG).show()
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                store.pendingAutoScout = false
                svc.showOverlay()
                Toast.makeText(activity, "포스 앱을 열고 상단 선발대 바에서 [1.테이블]을 눌러 주세요!", Toast.LENGTH_LONG).show()
                activity.moveTaskToBack(true)
            }
        }
    }

    @JavascriptInterface
    fun openAccessibilitySettings() {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    @JavascriptInterface
    fun getReportJson(): String = store.getReport().toJson().toString(2)

    @JavascriptInterface
    fun getSessionJson(): String = store.getSessionJson().toString(2)

    @JavascriptInterface
    fun copySessionToClipboard(): Boolean {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("pos_scout_session", getSessionJson()))
        toast("스캔 데이터가 복사되었습니다.")
        return true
    }

    @JavascriptInterface
    fun clearSession() {
        store.clearSession()
    }

    @JavascriptInterface
    fun getDevUpdateUrl(): String = store.devUpdateUrl

    @JavascriptInterface
    fun runDevUpdate(rawUrl: String) {
        val target = rawUrl.trim().ifBlank { store.devUpdateUrl }
        if (target.isNotBlank()) store.devUpdateUrl = target
        activity.runOnUiThread {
            ScoutUpdater.installFromUrl(activity, target) { msg -> toast(msg) }
        }
    }

    @JavascriptInterface
    fun syncFromClipboard(): Boolean = activity.syncFromClipboard()

    @JavascriptInterface
    fun uploadSessionAndOpenBrowser() {
        uploadSessionToWeb(store.suggestedWebServerUrl(), store.pairingCode)
    }

    @JavascriptInterface
    fun uploadSessionToWeb(rawServerUrl: String, rawCode: String) {
        val base = normalizeWebBaseUrl(rawServerUrl.ifBlank { store.suggestedWebServerUrl() })
        if (base.isBlank()) {
            activity.notifyUploadResult(false, "", "웹사이트 연결 코드를 복사한 뒤 다시 시도해 주세요.")
            return
        }
        val code = rawCode.trim().uppercase()
        store.webServerUrl = base
        store.pairingCode = code

        val payload = JSONObject()
            .put("code", code)
            .put("session", store.getSessionJson())
            .toString()

        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$base/api/sessions/upload").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 7000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val resJson = runCatching { JSONObject(body) }.getOrNull()
                if (status in 200..299 && resJson?.optBoolean("ok", true) != false) {
                    val assigned = resJson?.optString("code", code).orEmpty().ifBlank { code }
                    if (assigned.isNotBlank()) store.pairingCode = assigned
                    val msg = resJson?.optString("message", "").orEmpty()
                        .ifBlank { "웹사이트로 전송 완료! 브라우저로 이동합니다." }
                    activity.notifyUploadResult(true, assigned, msg)
                    val targetUrl = if (assigned.isNotBlank()) "$base/?code=$assigned" else base
                    activity.openBrowser(targetUrl)
                } else {
                    val err = resJson?.optString("error", "").orEmpty().ifBlank { "HTTP $status 전송 실패" }
                    activity.notifyUploadResult(false, code, err)
                }
            } catch (e: Exception) {
                activity.notifyUploadResult(false, code, "서버 연결 실패: ${e.message ?: "네트워크 확인"}")
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    private fun normalizeWebBaseUrl(raw: String): String {
        val t = raw.trim().trimEnd('/')
        if (t.isBlank()) return ""
        val withScheme = if (t.startsWith("http://") || t.startsWith("https://")) t else "http://$t"
        return withScheme.removeSuffix("/api/sessions/upload")
    }

    @JavascriptInterface
    fun toast(msg: String) {
        activity.runOnUiThread { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }
    }
}

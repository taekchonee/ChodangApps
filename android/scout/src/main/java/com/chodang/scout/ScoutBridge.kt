package com.chodang.scout

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONObject

class ScoutBridge(
    private val activity: ScoutActivity,
    private val store: ScoutStore
) {
    @JavascriptInterface
    fun getStateJson(): String = JSONObject()
        .put("accessibilityConnected", ScoutAccessibilityService.instance != null)
        .put("devUpdateUrl", store.devUpdateUrl)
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
    fun toast(msg: String) {
        activity.runOnUiThread { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }
    }
}

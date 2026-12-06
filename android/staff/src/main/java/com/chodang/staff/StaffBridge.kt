package com.chodang.staff

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.chodang.staff.balju.BaljuDailyAlarm
import com.chodang.staff.balju.BaljuNet
import com.chodang.staff.balju.BaljuScheduledSend
import com.chodang.staff.balju.BaljuSms
import org.json.JSONArray
import org.json.JSONObject

/**
 * WebView(`config/staff.html`) ↔ Android Native 브리지 (`window.StaffBridge`).
 * - ownerMode / 알림 연결 상태 전달
 * - 위젯 갱신, 상단 매출 배지 갱신, 알림 켜기/재연결
 * - 내장 발주에이전트(Apps Script 통신, 멀티파트 SMS 발송, 예약 발송 알람, 매일 알림, 연락처 선택)
 */
class StaffBridge(
    private val act: Activity,
    private val prefs: Prefs,
    private val webView: WebView,
    private val isConnected: () -> Boolean,
    private val getActiveBaseUrl: () -> String = { AlertService.baseUrl(prefs) },
    private val getAlertStatusText: () -> String = { AlertService.status },
    private val previewMode: Boolean = false,
    private val onEnableAlerts: () -> Unit,
    private val onUpdateSales: (Long) -> Unit,
    private val onOpenSettings: () -> Unit,
    private val onScroll: () -> Unit = {}
) {
    companion object {
        private const val ACTION_SENT = "com.chodang.staff.BALJU_SMS_SENT"
        const val REQ_SMS_PERM = 7201
        const val REQ_CONTACT = 7202
        const val REQ_RESERVE_PERM = 7203
    }

    private val main = Handler(Looper.getMainLooper())
    private val baljuPrefs = BaljuNet.prefs(act)

    // SMS 발송 진행 상태 (한 번에 한 건)
    private var sendingKey: String? = null
    private var sendingReqId: String? = null
    private var partsLeft = 0
    private var partFailed = false
    private val smsWatchdog = Runnable {
        val reqId = sendingReqId
        if (sendingKey != null && reqId != null) {
            sendingKey = null
            sendingReqId = null
            partsLeft = 0
            partFailed = false
            resolveCb(reqId, false, "문자 발송 응답 시간이 초과(45초)되었습니다. 발송 내역을 확인해 주세요.")
        }
    }

    // 연락처 가져오기 콜백
    private var contactReqId: String? = null
    private var registered = false
    @Volatile var composeActive = false
        private set

    @JavascriptInterface
    fun setComposeActive(active: Boolean) {
        composeActive = active
    }

    private val changedReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            evalJs("window.__onBaljuChanged && window.__onBaljuChanged()")
        }
    }

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val k = sendingKey ?: return
            if (k != i.getStringExtra("key")) return
            if (resultCode != Activity.RESULT_OK) partFailed = true
            if (--partsLeft > 0) return
            main.removeCallbacks(smsWatchdog)
            val reqId = sendingReqId
            sendingKey = null
            sendingReqId = null
            if (reqId != null) {
                if (partFailed) resolveCb(reqId, false, "문자 발송 실패. 신호를 확인하고 다시 시도해 주세요.")
                else resolveCb(reqId, true, "ok")
            }
        }
    }

    init {
        if (!baljuPrefs.contains("suppliers")) {
            val arr = JSONArray()
            val defPhone = BaljuNet.defaultRecipient(act)
            if (defPhone.isNotEmpty()) {
                arr.put(JSONObject().put("name", "드림푸드").put("phone", defPhone))
            }
            baljuPrefs.edit().putString("suppliers", arr.toString()).apply()
        }
    }

    fun register() {
        if (registered) return
        val f1 = IntentFilter(ACTION_SENT)
        val f2 = IntentFilter(BaljuScheduledSend.ACTION_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            act.registerReceiver(sentReceiver, f1, Context.RECEIVER_NOT_EXPORTED)
            act.registerReceiver(changedReceiver, f2, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            act.registerReceiver(sentReceiver, f1)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            act.registerReceiver(changedReceiver, f2)
        }
        registered = true
    }

    fun destroy() {
        main.removeCallbacks(smsWatchdog)
        if (!registered) return
        runCatching { act.unregisterReceiver(sentReceiver) }
        runCatching { act.unregisterReceiver(changedReceiver) }
        registered = false
    }

    fun onActivityResult(req: Int, res: Int, data: Intent?): Boolean {
        if (req != REQ_CONTACT) return false
        val reqId = contactReqId ?: return true
        contactReqId = null
        if (res != Activity.RESULT_OK || data?.data == null) {
            resolveCb(reqId, false, "")
            return true
        }
        val uri = data.data!!
        val cols = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        runCatching {
            act.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val out = JSONObject()
                        .put("name", c.getString(0) ?: "")
                        .put("phone", c.getString(1) ?: "")
                    resolveCb(reqId, true, out.toString())
                } else {
                    resolveCb(reqId, false, "연락처를 읽지 못했습니다.")
                }
            } ?: resolveCb(reqId, false, "연락처를 읽지 못했습니다.")
        }.onFailure {
            resolveCb(reqId, false, "연락처를 읽지 못했습니다.")
        }
        return true
    }

    fun pushNativeState() {
        val obj = JSONObject()
            .put("role", prefs.role)
            .put("ownerMode", prefs.ownerMode)
            .put("alertOn", prefs.on)
            .put("connected", isConnected())
            .put("status", getAlertStatusText())
            .put("activeBase", getActiveBaseUrl())
        evalJs("window.__onNativeState && window.__onNativeState($obj)")
    }

    fun evalJs(js: String) {
        main.post {
            if (!act.isFinishing && !act.isDestroyed) {
                runCatching { webView.evaluateJavascript(js, null) }
            }
        }
    }

    private fun resolveCb(reqId: String, ok: Boolean, payload: String) {
        val qId = JSONObject.quote(reqId)
        val qPayload = JSONObject.quote(payload)
        evalJs("window.__onBridgeCb && window.__onBridgeCb($qId, $ok, $qPayload)")
    }

    // ---------------- 기본 상태 · 제어 ----------------

    @JavascriptInterface
    fun getRole(): String = prefs.role

    @JavascriptInterface
    fun isOwnerMode(): Boolean = prefs.ownerMode

    @JavascriptInterface
    fun isAlertOn(): Boolean = prefs.on

    @JavascriptInterface
    fun isConnected(): Boolean = isConnected.invoke()

    @JavascriptInterface
    fun getAlertStatus(): String = getAlertStatusText()

    @JavascriptInterface
    fun getActiveBase(): String = getActiveBaseUrl()

    /** 사장님 모드 LTE(바깥) 주소. 매장 안 주소로 실패하면 화면이 이 주소로 한 번 더 시도한다. 없으면 "" */
    @JavascriptInterface
    fun getExtBase(): String =
        if (prefs.lteEnabled && prefs.extHost.isNotBlank() && prefs.extPort > 0)
            "http://${prefs.extHost.trim()}:${prefs.extPort}"
        else ""

    @JavascriptInterface
    fun getDefaultRecipesJson(): String = runCatching {
        act.assets.open("recipes.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrDefault("{\"recipes\":[]}")

    /** 웹 화면이 스크롤될 때 알려 준다 (워키토키 바텀업 바를 올리기 위해) */
    @JavascriptInterface
    fun onScrollHint() { onScroll() }

    @JavascriptInterface
    fun toast(msg: String) {
        main.post { Toast.makeText(act, msg, Toast.LENGTH_LONG).show() }
    }

    @JavascriptInterface
    fun enableAlerts() {
        main.post { onEnableAlerts() }
    }

    @JavascriptInterface
    fun wakeService() {
        main.post {
            AlertService.instance?.wake()
            Toast.makeText(act, "포스기에 다시 연결을 시도합니다", Toast.LENGTH_SHORT).show()
        }
    }

    @JavascriptInterface
    fun refreshWidget() {
        main.post { RiceWidgetProvider.refreshAll(act) }
    }

    @JavascriptInterface
    fun updateSales(totalSales: Long) {
        main.post { onUpdateSales(totalSales) }
    }

    @JavascriptInterface
    fun openSettings() {
        main.post { onOpenSettings() }
    }

    /** 태블릿 메뉴판 관리 페이지(tablet.html?admin=1)를 브라우저로 연다 (사장님 전용, PIN은 페이지에서 확인) */
    @JavascriptInterface
    fun openAdminPage(): String {
        if (!prefs.ownerMode) return "사장님 모드에서만 열 수 있어요"
        val base = getActiveBaseUrl().trimEnd('/')
        if (base.isEmpty()) return "포스기에 연결된 뒤에 열 수 있어요"
        return runCatching {
            main.post { act.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("$base/tablet.html?admin=1"))) }
            "OK"
        }.getOrElse { "브라우저를 열지 못했어요" }
    }

    // ---------------- 예약 문의 자동 답장 (ownerMode 전용) ----------------

    @JavascriptInterface
    fun reserveGet(): String {
        if (!prefs.ownerMode) return "{}"
        return com.chodang.staff.reserve.ReserveRules(act).toJson(act).toString()
    }

    /** 켜기 외의 설정 저장: {subId, naverUrl, template, keywords} */
    @JavascriptInterface
    fun reserveSave(json: String): String {
        if (!prefs.ownerMode) return "{}"
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return "{}"
        val r = com.chodang.staff.reserve.ReserveRules(act)
        if (o.has("subId")) r.subId = o.optInt("subId", -1)
        if (o.has("naverUrl")) r.naverUrl = o.optString("naverUrl")
        if (o.has("template")) r.template = o.optString("template")
        if (o.has("keywords")) r.keywords = o.optString("keywords").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return r.toJson(act).toString()
    }

    /** 켜기/끄기. 켤 때 조건이 안 되면 이유를 돌려줌 ("PERM" 이면 권한 창을 띄운 것) */
    @JavascriptInterface
    fun reserveSetEnabled(on: Boolean): String {
        if (!prefs.ownerMode) return "사장님 모드에서만 켤 수 있어요."
        val r = com.chodang.staff.reserve.ReserveRules(act)
        if (!on) { r.enabled = false; return "OK" }
        if (!com.chodang.staff.reserve.ReserveRules.permsOk(act)) {
            main.post { act.requestPermissions(com.chodang.staff.reserve.ReserveRules.PERMS, REQ_RESERVE_PERM) }
            return "PERM"
        }
        if (r.subId < 0) return "답장할 번호(SIM)를 먼저 골라 주세요."
        if (r.naverUrl.isBlank() && r.template.contains("{url}")) return "네이버 예약 링크를 먼저 넣어 주세요."
        r.enabled = true
        return "OK"
    }

    // ---------------- 내장 발주에이전트 (ownerMode 전용) ----------------

    @JavascriptInterface
    fun baljuGetConfig(): String {
        if (!prefs.ownerMode) return "{}"   // 직원 모드에는 발주 주소·토큰을 주지 않음
        val suppliers = runCatching {
            JSONArray(baljuPrefs.getString("suppliers", "[]"))
        }.getOrElse { JSONArray() }
        if (previewMode && suppliers.length() == 0) {
            suppliers.put(JSONObject().put("name", "드림푸드").put("phone", "010-0000-1234"))
            suppliers.put(JSONObject().put("name", "강릉두부유통").put("phone", "010-0000-5678"))
        }
        val sched = BaljuScheduledSend.get(act)
        val out = JSONObject()
            .put("hasConfig", BaljuNet.hasConfig(act) || previewMode)
            .put("url", baljuPrefs.getString("url", "").orEmpty())
            .put("token", baljuPrefs.getString("token", "").orEmpty())
            .put("storeName", BaljuNet.storeName(act))
            .put("defaultRecipient", BaljuNet.defaultRecipient(act).ifEmpty { if (previewMode) "010-0000-1234" else "" })
            .put("notifyOn", BaljuDailyAlarm.enabled(act))
            .put("notifyH", BaljuDailyAlarm.hour(act))
            .put("notifyM", BaljuDailyAlarm.minute(act))
            .put("smsGranted", BaljuSms.granted(act))
            .put("suppliers", suppliers)
            .put("scheduled", sched ?: JSONObject.NULL)
        return out.toString()
    }

    @JavascriptInterface
    fun baljuSaveConfig(json: String) {
        if (!prefs.ownerMode) return
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        baljuPrefs.edit()
            .putString("url", o.optString("url", "").trim())
            .putString("token", o.optString("token", "").trim())
            .putString("storeName", o.optString("storeName", "초당예반").trim().ifEmpty { "초당예반" })
            .apply()
        BaljuDailyAlarm.set(
            act,
            o.optBoolean("notifyOn", false),
            o.optInt("notifyH", 18).coerceIn(0, 23),
            o.optInt("notifyM", 15).coerceIn(0, 59)
        )
    }

    @JavascriptInterface
    fun baljuSaveSuppliers(json: String, syncServer: Boolean) {
        if (!prefs.ownerMode) return
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return
        baljuPrefs.edit().putString("suppliers", arr.toString()).apply()
        if (syncServer && BaljuNet.hasConfig(act)) {
            BaljuNet.call(
                act,
                "saveSuppliers",
                body = JSONObject().put("suppliers", arr),
                onErr = { msg -> toast("시트 저장 실패(휴대폰에는 저장됨): $msg") }
            )
        }
    }

    @JavascriptInterface
    fun baljuApi(reqId: String, action: String, id: String, bodyJson: String) {
        if (!prefs.ownerMode) {
            resolveCb(reqId, false, "사장님 전용 모드에서만 사용할 수 있습니다.")
            return
        }
        if (previewMode && !BaljuNet.hasConfig(act)) {
            resolveCb(reqId, true, PreviewPosServer.mockBaljuApi(action).toString())
            return
        }
        val body = if (bodyJson.isNotBlank()) runCatching { JSONObject(bodyJson) }.getOrNull() else null
        BaljuNet.call(
            act,
            action,
            id = id.ifBlank { null },
            body = body,
            onOk = { res -> resolveCb(reqId, true, res.toString()) },
            onErr = { err -> resolveCb(reqId, false, err) }
        )
    }

    @JavascriptInterface
    fun baljuSendSms(reqId: String, phone: String, message: String) {
        if (!prefs.ownerMode) {
            resolveCb(reqId, false, "사장님 전용 모드에서만 사용할 수 있습니다.")
            return
        }
        main.post {
            if (!BaljuSms.granted(act)) {
                act.requestPermissions(BaljuSms.PERMS, REQ_SMS_PERM)
                resolveCb(reqId, false, "문자 발송에 필요한 권한(SMS, 전화)을 허용한 뒤 다시 눌러 주세요.")
                return@post
            }
            if (sendingKey != null) {
                resolveCb(reqId, false, "이전 문자를 보내는 중입니다.")
                return@post
            }
            try {
                val sms = BaljuSms.manager(act)
                val parts = sms.divideMessage(message)
                val key = System.currentTimeMillis().toString()
                val sent = ArrayList<PendingIntent>(parts.size)
                for (i in parts.indices) {
                    val it = Intent(ACTION_SENT).setPackage(act.packageName).putExtra("key", key)
                    sent.add(
                        PendingIntent.getBroadcast(
                            act,
                            4400 + i,
                            it,
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                        )
                    )
                }
                sendingKey = key
                sendingReqId = reqId
                partsLeft = parts.size
                partFailed = false
                main.removeCallbacks(smsWatchdog)
                main.postDelayed(smsWatchdog, 45_000L)
                Toast.makeText(act, "문자 보내는 중…", Toast.LENGTH_SHORT).show()
                sms.sendMultipartTextMessage(phone.replace(Regex("[^0-9]"), ""), null, parts, sent, null)
            } catch (e: Exception) {
                main.removeCallbacks(smsWatchdog)
                sendingKey = null
                sendingReqId = null
                resolveCb(reqId, false, "발송 오류: ${e.message}")
            }
        }
    }

    @JavascriptInterface
    fun baljuScheduleSet(jobJson: String): Boolean {
        if (!prefs.ownerMode) return false
        if (!BaljuSms.granted(act)) {
            main.post {
                act.requestPermissions(BaljuSms.PERMS, REQ_SMS_PERM)
                Toast.makeText(act, "예약 문자 발송에 필요한 권한(SMS, 전화)을 허용한 뒤 다시 눌러 주세요.", Toast.LENGTH_LONG).show()
            }
            return false
        }
        val job = runCatching { JSONObject(jobJson) }.getOrNull() ?: return false
        BaljuScheduledSend.set(act, job)
        return true
    }

    @JavascriptInterface
    fun baljuScheduleCancel() {
        if (!prefs.ownerMode) return
        BaljuScheduledSend.cancel(act)
    }

    @JavascriptInterface
    fun baljuScheduleFireNow() {
        if (!prefs.ownerMode) return
        BaljuScheduledSend.fireNow(act)
    }

    @JavascriptInterface
    fun baljuPickContact(reqId: String) {
        if (!prefs.ownerMode) {
            resolveCb(reqId, false, "")
            return
        }
        main.post {
            contactReqId = reqId
            runCatching {
                val intent = Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
                @Suppress("DEPRECATION")
                act.startActivityForResult(intent, REQ_CONTACT)
            }.onFailure {
                contactReqId = null
                resolveCb(reqId, false, "연락처 앱을 열지 못했습니다.")
            }
        }
    }
}

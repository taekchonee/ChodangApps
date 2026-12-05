package com.chodang.staff.reserve

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.chodang.staff.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 예약 문의 자동 답장 (staff-alert 앱 안, 사장님 모드 전용)
 * - 기본 꺼짐. 사장님 모드 '태블릿' 탭에서 켜야 문자가 나감.
 * - 사장님이 고른 SIM(예: eSIM 010-9829-7500)으로 '들어온' 문자에만, 같은 SIM 으로 답장.
 * - 문자에 '예약'·'초당예반'(바꿀 수 있음)이 있을 때만, 휴대폰 번호(010·011·016~019)에만, 영문 발신자 제외.
 * - 같은 번호 하루 1번, 하루 전체 상한(기본 60). 보내기 전에 기록부터 저장(중복 발송 방지 우선).
 */
class ReserveRules(context: Context) {

    companion object {
        const val DEFAULT_TEMPLATE = "안녕하세요 초당예반입니다😊 새벽·저녁 식사는 예약제로 운영 중입니다. 필요하실 때 이 번호로 [날짜/시간/인원]을 보내주시거나, 아래 네이버 예약 링크로 편하게 예약해 주세요! {url}"
        const val DEFAULT_URL = "https://map.naver.com/p/entry/place/1869622917"
        val DEFAULT_KEYWORDS = listOf("예약", "초당예반", "예약문의", "자리", "인원", "새벽", "저녁")
        val PERMS = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)

        fun normalize(raw: String): String {
            if (raw.any { it.isLetter() }) return ""   // 영문 발신자(회사·광고) 제외
            var d = raw.filter { it.isDigit() }
            if (d.startsWith("82") && d.length >= 11) d = "0" + d.substring(2)
            return d
        }
        private val MOBILE_PREFIX = listOf("010", "011", "016", "017", "018", "019")
        fun isMobile(num: String) = num.length in 10..11 && MOBILE_PREFIX.any { num.startsWith(it) }
        fun mask(num: String) = if (num.length >= 8) num.take(3) + "-****-" + num.takeLast(4) else num.ifEmpty { "(번호 없음)" }

        fun permsOk(ctx: Context) = PERMS.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

        /** 이 폰의 SIM 목록 (eSIM 표시) */
        fun sims(ctx: Context): JSONArray {
            val out = JSONArray()
            if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return out
            val sm = ctx.getSystemService(SubscriptionManager::class.java) ?: return out
            runCatching {
                sm.activeSubscriptionInfoList.orEmpty().sortedBy { it.simSlotIndex }.forEach { s ->
                    val embedded = s.isEmbedded
                    @Suppress("DEPRECATION") val num = runCatching { s.number }.getOrNull().orEmpty()
                    out.put(JSONObject()
                        .put("id", s.subscriptionId)
                        .put("embedded", embedded)
                        .put("number", num)
                        .put("label", (if (embedded) "eSIM" else "유심 ${s.simSlotIndex + 1}") + " · " + (num.ifEmpty { s.displayName?.toString().orEmpty() })))
                }
            }
            return out
        }

        fun smsManager(ctx: Context, subId: Int): SmsManager =
            if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java).createForSubscriptionId(subId)
            else @Suppress("DEPRECATION") SmsManager.getSmsManagerForSubscriptionId(subId)
    }

    data class Decision(val reply: Boolean, val reason: String)

    private val prefs = context.applicationContext.getSharedPreferences("reserve_reply", Context.MODE_PRIVATE)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) { prefs.edit().putBoolean("enabled", v).apply() }
    /** 답장할 SIM (이 SIM 으로 들어온 문자에만, 이 SIM 으로 답장). -1 = 아직 안 고름 */
    var subId: Int
        get() = prefs.getInt("subId", -1)
        set(v) { prefs.edit().putInt("subId", v).apply() }
    var naverUrl: String
        get() = prefs.getString("naverUrl", DEFAULT_URL).orEmpty()
        set(v) { prefs.edit().putString("naverUrl", v.trim()).apply() }
    var template: String
        get() = prefs.getString("template", DEFAULT_TEMPLATE).orEmpty().ifBlank { DEFAULT_TEMPLATE }
        set(v) { prefs.edit().putString("template", v).apply() }
    var keywords: List<String>
        get() = prefs.getString("keywords", null)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.ifEmpty { null } ?: DEFAULT_KEYWORDS
        set(v) { prefs.edit().putString("keywords", v.joinToString(",")).apply() }
    val dailyCap: Int get() = prefs.getInt("dailyCap", 60)

    fun replyText(): String = template.replace("{url}", naverUrl).trim()

    fun decide(fromRaw: String, body: String, inSub: Int, now: Long = System.currentTimeMillis()): Decision {
        if (!enabled) return Decision(false, "꺼짐")
        if (subId < 0) return Decision(false, "답장할 번호(SIM) 미선택")
        if (inSub >= 0 && inSub != subId) return Decision(false, "다른 SIM")
        if (naverUrl.isBlank() && template.contains("{url}")) return Decision(false, "네이버 링크가 비어 있음")
        val kw = keywords.firstOrNull { body.contains(it) } ?: return Decision(false, "예약 관련 단어 없음")
        val from = normalize(fromRaw)
        if (!isMobile(from)) return Decision(false, "휴대폰 번호 아님")
        val today = dayFmt.format(Date(now))
        if (prefs.getString("last:$from", "") == today) return Decision(false, "오늘 이미 답장함")
        if (todayCount(today) >= dailyCap) return Decision(false, "오늘 답장 상한(${dailyCap}건) 도달")
        return Decision(true, "'$kw' 포함")
    }

    fun markReplied(fromRaw: String, now: Long = System.currentTimeMillis()) {
        val from = normalize(fromRaw)
        val today = dayFmt.format(Date(now))
        val ed = prefs.edit()
        prefs.all.keys.filter { it.startsWith("last:") && prefs.getString(it, "") != today }.forEach { ed.remove(it) }
        ed.putString("last:$from", today).putString("countDay", today).putInt("count", todayCount(today) + 1).commit()
    }

    fun todayCount(today: String = dayFmt.format(Date())) = if (prefs.getString("countDay", "") == today) prefs.getInt("count", 0) else 0

    fun log(fromRaw: String, action: String) {
        val a = runCatching { JSONArray(prefs.getString("log", "[]")) }.getOrDefault(JSONArray())
        val n = JSONArray().put(JSONObject().put("t", System.currentTimeMillis()).put("from", mask(normalize(fromRaw))).put("action", action))
        for (i in 0 until minOf(a.length(), 39)) n.put(a.get(i))
        prefs.edit().putString("log", n.toString()).apply()
    }

    fun toJson(ctx: Context): JSONObject {
        val f = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA)
        val a = runCatching { JSONArray(prefs.getString("log", "[]")) }.getOrDefault(JSONArray())
        val lines = JSONArray()
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { o -> lines.put("${f.format(Date(o.optLong("t")))}  ${o.optString("from")}  ${o.optString("action")}") }
        return JSONObject().put("enabled", enabled).put("subId", subId).put("naverUrl", naverUrl)
            .put("template", template).put("keywords", keywords.joinToString(", ")).put("dailyCap", dailyCap)
            .put("today", todayCount()).put("preview", replyText()).put("log", lines)
            .put("permsOk", permsOk(ctx)).put("sims", sims(ctx))
    }
}

/** 문자 수신 → 규칙 판단 → 고른 SIM 으로 답장 */
class ReserveSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!Prefs(context).ownerMode) return
        val rules = ReserveRules(context)
        if (!rules.enabled) return
        val inSub = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", intent.getIntExtra("subscription", -1))
        val msgs = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull() ?: return
        msgs.groupBy { it.originatingAddress.orEmpty() }.forEach { (from, parts) ->
            if (from.isEmpty()) return@forEach
            val body = parts.joinToString("") { it.messageBody.orEmpty() }
            val d = rules.decide(from, body, inSub)
            if (!d.reply) {
                // 시끄럽지 않게: 예약 관련 문자인데 건너뛴 경우만 기록
                if (d.reason !in setOf("꺼짐", "다른 SIM", "예약 관련 단어 없음")) rules.log(from, "건너뜀: ${d.reason}")
                return@forEach
            }
            rules.markReplied(from)
            val ok = runCatching {
                if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) error("권한 없음")
                val sm = ReserveRules.smsManager(context, rules.subId)
                val text = rules.replyText()
                val p = sm.divideMessage(text)
                if (p.size > 1) sm.sendMultipartTextMessage(ReserveRules.normalize(from), null, p, null, null)
                else sm.sendTextMessage(ReserveRules.normalize(from), null, text, null, null)
            }.isSuccess
            rules.log(from, if (ok) "답장 보냄 (${d.reason})" else "답장 실패 (문자 권한·SIM 확인)")
        }
    }
}

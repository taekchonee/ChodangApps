package com.chodang.reserve

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 예약 문의 자동 답장 규칙 (저장값 + 판단).
 * - 기본은 꺼짐. 사장님이 앱에서 직접 켜야 문자가 나감.
 * - 문자에 '예약' 또는 '초당예반'(바꿀 수 있음)이 있을 때만
 * - 휴대폰 번호(01로 시작, 10~11자리)에만
 * - 같은 번호에는 하루 1번만, 하루 전체 답장 수 상한(기본 60)
 */
class ReplyRules(context: Context) {

    companion object {
        const val DEFAULT_TEMPLATE = "안녕하세요 초당예반입니다😊 새벽·저녁 식사는 예약제로 운영 중입니다. 필요하실 때 이 번호로 [날짜/시간/인원]을 보내주시거나, 아래 네이버 예약 링크로 편하게 예약해 주세요! {url}"
        val DEFAULT_KEYWORDS = listOf("예약", "초당예반")
        const val DEFAULT_URL = "https://map.naver.com/p/entry/place/1869622917"

        /** 번호를 숫자만 남김 (+82 10 → 010) */
        fun normalize(raw: String): String {
            // 영문자가 섞인 발신자(회사·광고 발신명 등)는 숫자만 뽑으면 엉뚱한 번호가 될 수 있어 아예 제외
            if (raw.any { it.isLetter() }) return ""
            var d = raw.filter { it.isDigit() }
            if (d.startsWith("82") && d.length >= 11) d = "0" + d.substring(2)
            return d
        }
        private val MOBILE_PREFIX = listOf("010", "011", "016", "017", "018", "019")
        fun isMobile(num: String) = num.length in 10..11 && MOBILE_PREFIX.any { num.startsWith(it) }
        fun mask(num: String) = if (num.length >= 8) num.take(3) + "-****-" + num.takeLast(4) else num
    }

    data class Decision(val reply: Boolean, val reason: String)

    private val prefs = context.applicationContext.getSharedPreferences("reserve", Context.MODE_PRIVATE)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) { prefs.edit().putBoolean("enabled", v).apply() }
    var naverUrl: String
        get() = prefs.getString("naverUrl", DEFAULT_URL).orEmpty()
        set(v) { prefs.edit().putString("naverUrl", v.trim()).apply() }
    var template: String
        get() = prefs.getString("template", DEFAULT_TEMPLATE).orEmpty().ifBlank { DEFAULT_TEMPLATE }
        set(v) { prefs.edit().putString("template", v).apply() }
    var keywords: List<String>
        get() = prefs.getString("keywords", null)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.ifEmpty { null } ?: DEFAULT_KEYWORDS
        set(v) { prefs.edit().putString("keywords", v.joinToString(",")).apply() }
    var dailyCap: Int
        get() = prefs.getInt("dailyCap", 60)
        set(v) { prefs.edit().putInt("dailyCap", v.coerceIn(1, 500)).apply() }

    fun replyText(): String {
        val url = naverUrl
        return template.replace("{url}", url).replace(Regex("\\s+$"), "").trim()
    }

    /** 답장할지 판단 (보내지는 않음) */
    fun decide(fromRaw: String, body: String, now: Long = System.currentTimeMillis()): Decision {
        if (!enabled) return Decision(false, "자동 답장 꺼짐")
        if (naverUrl.isBlank() && template.contains("{url}")) return Decision(false, "네이버 예약 링크가 비어 있음")
        val from = normalize(fromRaw)
        if (!isMobile(from)) return Decision(false, "휴대폰 번호 아님")
        val kw = keywords.firstOrNull { body.contains(it) } ?: return Decision(false, "예약 관련 단어 없음")
        val today = dayFmt.format(Date(now))
        if (prefs.getString("last:$from", "") == today) return Decision(false, "오늘 이미 답장함")
        if (todayCount(today) >= dailyCap) return Decision(false, "오늘 답장 상한(${dailyCap}건) 도달")
        return Decision(true, "'$kw' 포함")
    }

    fun markReplied(fromRaw: String, now: Long = System.currentTimeMillis()) {
        val from = normalize(fromRaw)
        val today = dayFmt.format(Date(now))
        val cnt = todayCount(today) + 1
        val ed = prefs.edit()
        // 지난 날짜 기록은 정리 (설정 파일이 계속 커지지 않게)
        prefs.all.keys.filter { it.startsWith("last:") && prefs.getString(it, "") != today }.forEach { ed.remove(it) }
        // 발송 전에 바로 디스크에 기록 (앱이 갑자기 꺼져도 같은 번호에 두 번 안 나가게)
        ed.putString("last:$from", today).putString("countDay", today).putInt("count", cnt).commit()
    }

    private fun todayCount(today: String) = if (prefs.getString("countDay", "") == today) prefs.getInt("count", 0) else 0

    // ---- 최근 기록 (번호는 가려서) ----
    fun log(fromRaw: String, action: String) {
        val a = runCatching { JSONArray(prefs.getString("log", "[]")) }.getOrDefault(JSONArray())
        val n = JSONArray()
        n.put(JSONObject().put("t", System.currentTimeMillis()).put("from", mask(normalize(fromRaw))).put("action", action))
        for (i in 0 until minOf(a.length(), 39)) n.put(a.get(i))
        prefs.edit().putString("log", n.toString()).apply()
    }
    fun logLines(): List<String> {
        val a = runCatching { JSONArray(prefs.getString("log", "[]")) }.getOrDefault(JSONArray())
        val f = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA)
        return (0 until a.length()).map { val o = a.getJSONObject(it); "${f.format(Date(o.getLong("t")))}  ${o.getString("from")}  ${o.getString("action")}" }
    }
}

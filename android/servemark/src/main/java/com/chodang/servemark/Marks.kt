package com.chodang.servemark

import android.content.Context

/** 서빙완료로 표시된 테이블 이름들 (앱을 다시 켜도 유지). */
class Marks(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("marks", Context.MODE_PRIVATE)
    @Volatile private var workDay = ""

    private fun todayStr(now: Long) = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(now))

    /** 날짜가 바뀌거나 12시간 넘은 어제 잔류 테이블 표시·선결제·주문 기록을 정리합니다. */
    @Synchronized fun ensureDay(now: Long = System.currentTimeMillis()) {
        val today = todayStr(now)
        if (workDay == today) return
        val saved = prefs.getString("work_day", "").orEmpty()
        if (saved == today) { workDay = today; return }
        val e = prefs.edit().putString("work_day", today)
        if (saved.isNotEmpty() || prefs.all.keys.any { k ->
                k.startsWith("seen:") && (now - prefs.getLong(k, 0L) > 12 * 3600_000L || todayStr(prefs.getLong(k, 0L)) != today)
            }) {
            e.putStringSet("tables", emptySet()).putStringSet("prepaid", emptySet())
            prefs.all.keys.filter { it.startsWith("seen:") || it.startsWith("amt:") || it.startsWith("prio:") }.forEach { e.remove(it) }
        }
        e.apply()
        workDay = today
    }

    fun all(): Set<String> { ensureDay(); return prefs.getStringSet("tables", emptySet())!!.toSet() }

    fun has(table: String) = table in all()

    fun add(table: String) { save(all() + table); prefs.edit().remove("prio:$table").apply() }
    fun remove(table: String) = save(all() - table)
    fun toggle(table: String): Boolean {
        val on = !has(table)
        if (on) add(table) else remove(table)
        return on
    }
    fun clear() = save(emptySet())

    // ---- 선결제 (결제가 서빙완료·조리완료보다 먼저 끝난 테이블): 오버레이에 '선결제' 테두리 표시, 길게 눌러 해제 ----
    fun prepaidAll(): Set<String> { ensureDay(); return prefs.getStringSet("prepaid", emptySet())!!.toSet() }
    fun isPrepaid(table: String) = table in prepaidAll()
    fun addPrepaid(table: String) { prefs.edit().putStringSet("prepaid", prepaidAll() + table).apply() }
    fun removePrepaid(table: String) { if (isPrepaid(table)) prefs.edit().putStringSet("prepaid", prepaidAll() - table).apply() }

    private fun save(s: Set<String>) { prefs.edit().putStringSet("tables", s).apply() }

    // ---- 서빙 순서 (테이블별 주문 시작 시각·금액·우선 시각) ----
    fun orderSince(t: String): Long { ensureDay(); return prefs.getLong("seen:$t", 0L) }
    fun lastAmount(t: String) = prefs.getLong("amt:$t", 0L)
    fun priority(t: String) = prefs.getLong("prio:$t", 0L)
    fun startOrder(t: String, at: Long, amount: Long) {
        prefs.edit().putLong("seen:$t", at).putLong("amt:$t", amount).remove("prio:$t").apply()
    }
    fun setAmount(t: String, amount: Long) { prefs.edit().putLong("amt:$t", amount).apply() }
    fun setPriority(t: String, at: Long) { prefs.edit().putLong("prio:$t", at).apply() }
    fun forgetOrder(t: String) {
        if (orderSince(t) != 0L) prefs.edit().remove("seen:$t").remove("amt:$t").remove("prio:$t").apply()
    }

    /** 테이블 이동: 서빙완료 표시·선결제·순서 기록을 새 테이블로 옮깁니다. */
    fun move(from: String, to: String) {
        val wasMarked = has(from)
        if (isPrepaid(from)) {
            removePrepaid(from)
            addPrepaid(to)
        }
        val e = prefs.edit()
        listOf("seen:", "amt:", "prio:").forEach { k ->
            if (prefs.contains(k + from)) e.putLong(k + to, prefs.getLong(k + from, 0L))
            e.remove(k + from)
        }
        e.apply()
        val s = all() - from
        save(if (wasMarked) s + to else s)
    }

    /** 진단 표시(화면 왼쪽 위 신호 기록)를 켤지 */
    var diagOverlay: Boolean
        get() = prefs.getBoolean("diag", false)
        set(v) { prefs.edit().putBoolean("diag", v).apply() }

    /** 카드 결제 후 영수증 '미출력' 자동 누르기까지 기다리는 초 (0 = 끔, 기본 5초) */
    var receiptSkipSec: Int
        get() = prefs.getInt("receipt_skip_sec", 5)
        set(v) { prefs.edit().putInt("receipt_skip_sec", v.coerceIn(0, 30)).apply() }

    /** 신규주문 방송 시 메뉴 첫 글자 반복 읽기 여부 (기본 끔) */
    var announceMenu: Boolean
        get() = prefs.getBoolean("announce_menu", false)
        set(v) { prefs.edit().putBoolean("announce_menu", v).apply() }

    /** 앱에서 직접 수정한 메뉴 축약어 JSON (비어 있으면 settings.json 기본값 사용) */
    var menuShortsJson: String
        get() = prefs.getString("menu_shorts", "") ?: ""
        set(v) { prefs.edit().putString("menu_shorts", v).apply() }

    /** 이지포스 패키지 이름 (비어 있으면 자동으로 찾음) */
    var targetPackage: String
        get() = prefs.getString("target", "") ?: ""
        set(v) { prefs.edit().putString("target", v).apply() }

    /** 폰 · 주방 스피커 공통 음성 속도 (0.5~2.0배, 기본 1.2배) */
    var ttsRate: Float
        get() = prefs.getFloat("tts_rate", 1.2f).coerceIn(0.5f, 2.0f)
        set(v) { prefs.edit().putFloat("tts_rate", v.coerceIn(0.5f, 2.0f)).apply() }
}

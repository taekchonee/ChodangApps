package com.chodang.servemark

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 국 남은 양(바트별)과 공기밥 남은 양(솥별)·밥 짓기 판단.
 *
 * 국: 조리완료 = 1/4 바트 + 1/2 바트(용량 1 : 1.5)를 줄 끝에 추가. 판매는 줄 앞(지금 쓰는 바트)부터 빼고,
 *     취소는 지금 바트에 되돌림. 직원이 바트를 길게 눌러 % 를 고치면 그 바트만 바뀜.
 *     알림: 마지막 1/2 바트만 남았고 그게 alertPct(50%) 이하가 되면 "끓이세요" 한 번.
 * 밥: 아침에 넣은 솥 수로 시작(그날만). 판매는 지금 솥부터 빼고, '새로 지음'은 40분 뒤 줄 끝에 +1솥.
 *     지난 1달 같은 시간대(평일/주말) 평균 × 오늘 장사 빠르기로 예상해, 짓는 시간 안에 여유가 바닥나고
 *     마감까지 더 필요하면 "밥 지으세요" 한 번. 솥도 길게 눌러 % 를 고칠 수 있음.
 * 테이블마다 마지막으로 본 수량을 기억해 바뀐 만큼만 셉니다(포장 포함).
 */
class Soup(context: Context) {

    data class Pot(val key: String, val name: String, val menus: List<String>, val pot: Int, val alertPct: Int,
                   val unit: String, val say: String, val action: String) {
        val ready get() = pot > 0 && menus.isNotEmpty()
        fun count(items: Map<String, Int>) = items.entries.filter { e -> menus.any { e.key.contains(it) } }.sumOf { it.value }
    }

    data class Rice(val menus: List<String>, val perPot: Int, val cookMin: Int, val margin: Int, val close: String,
                    val say: String, val slotMin: Int, val weekday: Map<Int, Double>, val weekend: Map<Int, Double>) {
        fun count(items: Map<String, Int>) = items.entries.filter { e -> menus.any { e.key.contains(it) } }.sumOf { it.value }
        val closeMin get() = close.split(":").let { it[0].toInt() * 60 + it[1].toInt() }
    }

    /** 바트 하나 (size "1/4"/"1/2", 용량, 남은 양, 몇 번째 배치) */
    data class Vat(val size: String, val cap: Double, var amt: Double, val batch: Int)

    companion object {
        const val RICE = "rice"
        const val UNDO_MS = 15_000L
        const val RICE_DONE_SAY = "취사가 완료되었습니다. 밥을 저어주세요"
        const val RICE_STIR_DELAY_MS = 5L * 60_000L
        const val PHASE_COOKING = "cooking"
        const val PHASE_WARMING = "warming"
        const val PHASE_IDLE = "idle"
        /** 1/4 바트 : 1/2 바트 = 1 : 1.5 → 1배치의 0.4 / 0.6 */
        val VATS = listOf("1/4" to 0.4, "1/2" to 0.6)
    }

    private data class CookerState(
        val phase: String,
        val label: String,
        val sinceAt: Long,
        val remainMin: Int,
        val warmMin: Int
    )

    private val prefs = context.applicationContext.getSharedPreferences("soup", Context.MODE_PRIVATE)
    private val last = mutableMapOf<String, MutableMap<String, Int>>()
    /** 테이블별 실제로 공기밥 잔량에서 차감 완료된 공기 수 (서빙완료 전=0, 서빙완료/추가주문 시 누적 반영) */
    private val riceDeducted = mutableMapOf<String, Int>()
    private val undo = mutableMapOf<String, Pair<Long, Map<String, Any?>>>()
    var announce: ((String) -> Unit)? = null

    init {
        runCatching {
            val o = JSONObject(prefs.getString("last", "{}"))
            o.keys().forEach { t -> val m = o.getJSONObject(t); last[t] = m.keys().asSequence().associateWith { m.getInt(it) }.toMutableMap() }
        }
        if (prefs.contains("rice_deducted")) {
            runCatching {
                val o = JSONObject(prefs.getString("rice_deducted", "{}"))
                o.keys().forEach { t ->
                    val n = o.optInt(t, 0)
                    if (n > 0) riceDeducted[t] = n
                }
            }
        } else {
            // 구버전 업그레이드 시 이미 차감되어 있던 테이블의 중복 차감 방지
            last.forEach { (t, m) ->
                val n = m[RICE] ?: 0
                if (n > 0) riceDeducted[t] = n
            }
            saveLast()
        }
        // 3단계 전력 상태(취사중·보온중·대기중) 통합 마이그레이션 1회 정리
        if (!prefs.getBoolean("migrated_cooker_3stage_v1", false)) {
            val now = System.currentTimeMillis()
            val st = prefs.getString("cooker_status", "").orEmpty().trim()
            val phase = normalizeCookerPhase(st, null).ifEmpty { PHASE_IDLE }
            val ed = prefs.edit()
                .putBoolean("migrated_cooker_3stage_v1", true)
                .putString("cooker_phase", phase)
                .putString("cooker_status", phaseLabel(phase))
            when (phase) {
                PHASE_COOKING -> {
                    val since = prefs.getLong("cooker_phase_since", 0L)
                        .takeIf { it > 0L }
                        ?: prefs.getLong("cooker_state_since", 0L).takeIf { it > 0L }
                        ?: now
                    ed.putLong("cooker_phase_since", since)
                }
                PHASE_WARMING -> {
                    val since = prefs.getLong("cooker_phase_since", 0L)
                        .takeIf { it > 0L }
                        ?: prefs.getLong("rice_done_at", 0L).takeIf { it > 0L }
                        ?: now
                    ed.putLong("cooker_phase_since", since)
                }
                else -> {
                    ed.putLong("cooker_phase_since", 0L)
                        .putLong("rice_done_at", 0L)
                        .putBoolean("rice_stir_reminded", false)
                        .putString("rice_cook", "[]")
                }
            }
            ed.apply()
        }
    }

    private fun pots() = RemoteConfig.soups
    private fun rice() = RemoteConfig.rice
    private fun today(now: Long = System.currentTimeMillis()) = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date(now))
    private fun started(k: String) = if (k == RICE) {
        prefs.contains("rice_pots") && prefs.getString("rice_day", "") == today()
    } else {
        prefs.getBoolean("started_$k", false) && prefs.contains("vats_$k")
    }

    private fun ensureRiceDay(now: Long) {
        val t = today(now)
        if (prefs.getString("rice_day", "") != t) {
            val keepCook = if (prefs.getString("rice_cook_day", "") == t) {
                cooking().filter { it > now }
            } else {
                emptyList()
            }
            // 날이 바뀌면 어제 다 쓴 빈 솥은 정리 (남은 밥이 있는 솥만 이월)
            val ed = prefs.edit().putString("rice_day", t).putFloat("rice_used", 0f).putLong("rice_start", now)
                .putString("rice_cook", JSONArray(keepCook).toString())
                .putBoolean("alerted_rice", false)
                .putLong("rice_done_at", 0L).putBoolean("rice_stir_reminded", false)
            if (prefs.contains("rice_pots")) {
                ed.putString("rice_pots", JSONArray(riceAmts().filter { it > 0.001 }.ifEmpty { listOf(0.0) }).toString())
            }
            ed.apply()
        }
    }

    private fun normalizeCookerPhase(status: String, powerWatts: Double?): String {
        val clean = status.trim()
        val lower = clean.lowercase(Locale.US)
        return when {
            clean.contains("취사") && !clean.contains("완료") -> PHASE_COOKING
            clean.contains("보온") || clean.contains("완료") || lower == "warming" || lower == "warm" -> PHASE_WARMING
            clean.contains("대기") || clean.contains("꺼짐") || clean.contains("종료") || lower == "idle" || lower == "off" || lower == "standby" -> PHASE_IDLE
            lower == "cooking" || lower == "cook" -> PHASE_COOKING
            powerWatts != null -> when {
                powerWatts >= 250.0 -> PHASE_COOKING
                powerWatts >= 15.0 -> PHASE_WARMING
                else -> PHASE_IDLE
            }
            else -> ""
        }
    }

    private fun phaseLabel(phase: String): String = when (phase) {
        PHASE_COOKING -> "취사중"
        PHASE_WARMING -> "보온중"
        else -> "대기중"
    }

    private fun rawCookerPhase(now: Long = System.currentTimeMillis()): String {
        val at = prefs.getLong("cooker_status_at", 0L)
        val fresh = at > 0L && (prefs.getString("cooker_status_day", "") == today(now) || now - at <= 12 * 3600_000L)
        if (!fresh) return PHASE_IDLE
        val stored = prefs.getString("cooker_phase", "").orEmpty().trim()
        if (stored == PHASE_COOKING || stored == PHASE_WARMING || stored == PHASE_IDLE) return stored
        return normalizeCookerPhase(prefs.getString("cooker_status", "").orEmpty(), null).ifEmpty { PHASE_IDLE }
    }

    private fun resolveCookerState(now: Long = System.currentTimeMillis()): CookerState {
        val cookMin = rice().cookMin.coerceAtLeast(1)
        val rawPhase = rawCookerPhase(now)
        val manualActive = activeCooking(now)
        return when {
            rawPhase == PHASE_COOKING -> {
                val since = prefs.getLong("cooker_phase_since", 0L).takeIf { it > 0L } ?: now
                val powerEnd = since + cookMin * 60_000L
                val endAt = manualActive.firstOrNull()?.let { minOf(it, powerEnd) } ?: powerEnd
                val remMin = kotlin.math.ceil(((endAt - now) / 60_000.0).coerceAtLeast(0.0)).toInt()
                CookerState(PHASE_COOKING, "취사중", since, remMin, -1)
            }
            manualActive.isNotEmpty() -> {
                val endAt = manualActive.first()
                val remMin = kotlin.math.ceil(((endAt - now) / 60_000.0).coerceAtLeast(0.0)).toInt()
                val since = (endAt - cookMin * 60_000L).coerceAtLeast(0L)
                CookerState(PHASE_COOKING, "취사중", since, remMin, -1)
            }
            rawPhase == PHASE_WARMING -> {
                val since = prefs.getLong("cooker_phase_since", 0L)
                    .takeIf { it > 0L }
                    ?: prefs.getLong("rice_done_at", 0L).takeIf { it > 0L }
                    ?: now
                val warmMin = ((now - since) / 60_000L).toInt().coerceAtLeast(0)
                CookerState(PHASE_WARMING, "보온중", since, -1, warmMin)
            }
            else -> CookerState(PHASE_IDLE, "대기중", 0L, -1, -1)
        }
    }

    /** 밥솥 플러그 신호를 마지막으로 받은 시각 (없으면 0) */
    @Synchronized fun cookerStatusAt(): Long = prefs.getLong("cooker_status_at", 0L)

    @Synchronized fun cookerStatus(now: Long = System.currentTimeMillis()): String =
        resolveCookerState(now).label

    private fun activeCooking(now: Long): List<Long> {
        val t = today(now)
        if (!started(RICE) && prefs.getString("rice_cook_day", "") != t) return emptyList()
        return cooking().filter { it > now }
    }

    /** HA 스마트플러그 실시간 전력량 기반 3단계(취사중·보온중·대기중) 반영 (/api/dash?cooker=...&power=...) */
    @Synchronized fun updateCookerStatus(status: String, powerWatts: Double? = null): String {
        val now = System.currentTimeMillis()
        val nextPhase = normalizeCookerPhase(status, powerWatts)
        if (nextPhase.isEmpty()) return ""
        val prevPhase = rawCookerPhase(now)
        val prevSince = prefs.getLong("cooker_phase_since", 0L)
        val label = phaseLabel(nextPhase)
        val ed = prefs.edit()
            .putString("cooker_phase", nextPhase)
            .putString("cooker_status", label)
            .putLong("cooker_status_at", now)
            .putString("cooker_status_day", today(now))
        var autoFinishCook = false
        if (prevPhase != nextPhase) {
            when (nextPhase) {
                PHASE_COOKING -> {
                    ed.putLong("cooker_phase_since", now)
                        .putLong("rice_done_at", 0L)
                        .putBoolean("rice_stir_reminded", false)
                }
                PHASE_WARMING -> {
                    ed.putLong("cooker_phase_since", now)
                    if (prevPhase == PHASE_COOKING && prevSince > 0L && now - prevSince >= 15L * 60_000L) {
                        autoFinishCook = true
                    }
                }
                else -> {
                    ed.putLong("cooker_phase_since", 0L)
                        .putLong("rice_done_at", 0L)
                        .putBoolean("rice_stir_reminded", false)
                }
            }
            val pTag = if (powerWatts != null) " (${"%.0f".format(powerWatts)}W)" else ""
            Diag.add("밥솥 단계 변경: ${phaseLabel(prevPhase)} → $label$pTag")
        } else if (nextPhase != PHASE_IDLE && prevSince <= 0L) {
            ed.putLong("cooker_phase_since", now)
        }
        ed.apply()
        if (autoFinishCook) {
            finishRiceCook(manual = false)
        }
        return label
    }

    // ---------------- 바트 저장 ----------------

    private fun vats(key: String): MutableList<Vat> = runCatching {
        val a = JSONArray(prefs.getString("vats_$key", "[]"))
        (0 until a.length()).map { a.getJSONArray(it).let { v -> Vat(v.getString(0), v.getDouble(1), v.getDouble(2), v.getInt(3)) } }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun saveVats(key: String, list: List<Vat>) {
        // 다 쓴 바트는 지우되, 가장 새 배치(1/4·1/2)는 비어도 남겨 둠
        val newest = list.maxOfOrNull { it.batch } ?: 0
        val keep = list.filter { it.amt > 0.001 || it.batch == newest }
        prefs.edit().putString("vats_$key", JSONArray(keep.map { JSONArray().put(it.size).put(it.cap).put(it.amt).put(it.batch) }).toString()).apply()
    }

    private fun riceAmts(): MutableList<Double> = runCatching {
        val a = JSONArray(prefs.getString("rice_pots", "[]")); (0 until a.length()).map { a.getDouble(it) }.toMutableList()
    }.getOrDefault(mutableListOf())

    /** 오늘 지은 솥을 순서대로 저장. 다 쓴 빈 솥(0)도 지우지 않고 남겨 둠 → 오늘 몇 솥이 나갔는지 보임 (날이 바뀌면 초기화) */
    private fun saveRice(list: List<Double>) {
        val keep = list.map { if (it > 0.001) it else 0.0 }.ifEmpty { listOf(0.0) }
        prefs.edit().putString("rice_pots", JSONArray(keep).toString()).apply()
    }

    /**
     * 새 솥을 더하기 위한 목록. 빈 솥은 그대로 두되, 하루 시작할 때 만든 자리표시용 빈 솥([0.0], 아직 한 공기도 안 나감)은 지움.
     */
    private fun riceAmtsForAdd(): MutableList<Double> {
        val a = riceAmts()
        if (a.size == 1 && a[0] <= 0.001 && prefs.getFloat("rice_used", 0f) <= 0.001f) a.clear()
        return a
    }

    private fun cooking(): MutableList<Long> = runCatching {
        val a = JSONArray(prefs.getString("rice_cook", "[]")); (0 until a.length()).map { a.getLong(it) }.toMutableList()
    }.getOrDefault(mutableListOf())

    /** 판매(n>0)는 앞에서부터 빼고, 취소(n<0)는 지금 그릇에 되돌림(넘치면 앞 그릇으로) */
    private fun take(amts: MutableList<Double>, caps: List<Double>, n: Double) {
        if (amts.isEmpty()) return
        if (n > 0) {
            var left = n
            for (i in amts.indices) { val d = minOf(amts[i], left); amts[i] -= d; left -= d; if (left <= 0) break }
        } else {
            var left = -n
            val cur = amts.indexOfFirst { it > 0.001 }.let { if (it < 0) amts.size - 1 else it }
            var i = cur
            while (left > 0 && i >= 0) { val d = minOf(caps[i] - amts[i], left); amts[i] += d; left -= d; i-- }
            if (left > 0) amts[cur] += left
        }
    }

    // ---------------- 화면 읽기 반영 ----------------

    @Synchronized fun knows(table: String) = table in last

    @Synchronized fun observe(table: String, items: Map<String, Int>, served: Boolean = false) {
        if (items.isEmpty()) return
        val before = last[table] ?: mutableMapOf()
        val now = mutableMapOf<String, Int>()
        var changed = table !in last
        fun oneSoup(key: String, n: Int) {
            if (n > 0) now[key] = n
            val d = n - (before[key] ?: 0)
            if (d != 0) { changed = true; sold(key, d, table) }
        }
        pots().forEach { oneSoup(it.key, it.count(items)) }

        val riceCount = rice().count(items)
        if (riceCount > 0) now[RICE] = riceCount
        if (riceCount != (before[RICE] ?: 0)) changed = true

        // 공기밥은 서빙완료 상태일 때만 차감 (서빙완료 후 공기밥 추가주문·일부 취소 포함)
        if (served) {
            val deducted = riceDeducted[table] ?: 0
            val diff = riceCount - deducted
            if (diff != 0) {
                changed = true
                if (riceCount > 0) riceDeducted[table] = riceCount else riceDeducted.remove(table)
                val why = if (deducted > 0 && diff > 0) "$table 서빙완료 후 추가" else "$table 서빙완료"
                sold(RICE, diff, why)
            }
        }
        last[table] = now
        if (changed) saveLast()
    }

    /** 홀 서빙완료 표시(served=true) 시 미차감 공기밥을 차감하고, 해제(served=false) 시 차감분을 되돌립니다. */
    @Synchronized fun setRiceServed(table: String, served: Boolean) {
        val ordered = last[table]?.get(RICE) ?: 0
        val deducted = riceDeducted[table] ?: 0
        val target = if (served) ordered else 0
        val diff = target - deducted
        if (diff == 0) return
        if (target > 0) riceDeducted[table] = target else riceDeducted.remove(table)
        val why = if (served) "$table 서빙완료" else "$table 서빙완료 해제"
        sold(RICE, diff, why)
        saveLast()
    }

    @Synchronized fun release(table: String, cancelled: Boolean) {
        val m = last.remove(table)
        val deducted = riceDeducted.remove(table) ?: 0
        if (m == null && deducted == 0) return
        val orderedRice = m?.get(RICE) ?: 0
        if (m != null && m.isNotEmpty()) {
            Diag.add("$table 국·밥 ${if (cancelled) "취소 → 되돌림" else "결제 → 정산"}: ${m.entries.joinToString { "${it.key} ${it.value}" }}")
        }
        if (cancelled) {
            m?.forEach { (k, n) -> if (k != RICE && n > 0) sold(k, -n, "$table 취소") }
            if (deducted > 0) sold(RICE, -deducted, "$table 취소")
        } else {
            // 서빙완료 표시 없이 바로 결제된 테이블·포장의 미차감 공기밥 정산
            val remainRice = orderedRice - deducted
            if (remainRice > 0) sold(RICE, remainRice, "$table 결제 정산")
        }
        saveLast()
    }

    @Synchronized fun move(from: String, to: String) {
        var changed = false
        last.remove(from)?.let { last[to] = it; changed = true }
        riceDeducted.remove(from)?.let { riceDeducted[to] = it; changed = true }
        if (changed) saveLast()
    }

    private fun sold(key: String, n: Int, why: String) {
        if (!started(key)) return
        if (key == RICE) {
            ensureRiceDay(System.currentTimeMillis())
            val a = riceAmts(); take(a, a.map { maxOf(it, rice().perPot.toDouble()) }, n.toDouble()); saveRice(a)
            prefs.edit().putFloat("rice_used", prefs.getFloat("rice_used", 0f) + n).apply()
            Diag.add("공기밥 ${if (n > 0) "$n" else "취소 ${-n}"} ($why) → ${a.sum().roundToInt()}공기 남음")
            checkRice(System.currentTimeMillis())
            return
        }
        val p = pots().firstOrNull { it.key == key } ?: return
        val v = vats(key)
        val a = v.map { it.amt }.toMutableList()
        take(a, v.map { it.cap }, n.toDouble())
        v.forEachIndexed { i, x -> x.amt = a[i] }
        saveVats(key, v)
        Diag.add("${p.name} ${if (n > 0) "판매 $n" else "취소 ${-n}"} ($why) → ${"%.1f".format(a.sum())}${p.unit} 남음")
        checkSoup(p)
    }

    /** 마지막 1/2 바트만 남았고 그게 alertPct 이하 → 한 번 방송 */
    private fun soupLow(p: Pot): Boolean {
        if (!p.ready || !started(p.key)) return false
        val v = vats(p.key)
        val lastVat = v.lastOrNull() ?: return true
        val others = v.dropLast(1).sumOf { it.amt }
        return others <= 0.001 && lastVat.amt / lastVat.cap * 100 <= p.alertPct + 0.001
    }

    private fun checkSoup(p: Pot) {
        val low = soupLow(p)
        val alerted = prefs.getBoolean("alerted_${p.key}", false)
        if (low && !alerted) {
            prefs.edit().putBoolean("alerted_${p.key}", true).apply()
            Diag.add("${p.name} 1/2 바트 ${p.alertPct}% 이하 → 방송")
            if (p.say.isNotBlank()) announce?.invoke(p.say)
        } else if (!low && alerted) prefs.edit().putBoolean("alerted_${p.key}", false).apply()
    }

    // ---------------- 버튼 ----------------

    private fun snapshot(key: String) {
        val names = if (key == RICE) listOf("rice_day", "rice_used", "rice_cook", "rice_start", "rice_pots", "alerted_rice", "rice_done_at", "rice_stir_reminded")
            else listOf("vats_$key", "started_$key", "alerted_$key")
        undo[key] = System.currentTimeMillis() to names.associateWith { prefs.all[it] }
    }

    /** 국: 조리완료(+1배치) / 밥: 새로 지음(40분 뒤 +1솥) */
    @Synchronized fun open(key: String, manual: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (key == RICE) {
            val t = today(now)
            val existing = activeCooking(now)
            snapshot(key)
            if (!started(RICE)) {
                prefs.edit().putString("rice_pots", "[0.0]").putString("rice_day", t)
                    .putFloat("rice_used", 0f).putLong("rice_start", now)
                    .putString("rice_cook", JSONArray(existing).toString())
                    .putString("rice_cook_day", t)
                    .putBoolean("alerted_rice", false).apply()
            } else {
                ensureRiceDay(now)
            }
            val c = cooking().apply { add(now + rice().cookMin * 60_000L) }
            lastRiceOpenAt = now
            prefs.edit().putString("rice_cook", JSONArray(c).toString())
                .putString("rice_cook_day", t)
                .putBoolean("alerted_rice", false).apply()
            Diag.add("공기밥 새로 지음${if (manual) "(수동)" else ""} (${rice().cookMin}분 뒤 +${rice().perPot}공기)")
            return true
        }
        val p = pots().firstOrNull { it.key == key && it.ready } ?: return false
        snapshot(key)
        val v = if (started(key)) vats(key) else mutableListOf()
        val b = (v.maxOfOrNull { it.batch } ?: -1) + 1
        VATS.forEach { (size, frac) -> v += Vat(size, p.pot * frac, p.pot * frac, b) }
        val ed = prefs.edit().putBoolean("started_$key", true).putBoolean("alerted_$key", false)
        if (key == "miyeok") ed.remove("miyeok_cook_end")
        ed.apply()
        saveVats(key, v)
        Diag.add("${p.name} 조리완료 → ${"%.1f".format(v.sumOf { it.amt })}${p.unit} 남음")
        return true
    }

    /** 스마트 플러그 보온 전환 시: 짓는 중인 밥 1솥을 즉시 완료 처리(단독 신호도 +1솥 보장) + 취사완료 즉시 방송(5분 뒤 2차 방송 예약) */
    @Synchronized fun finishRiceCook(manual: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("rice_done_at", 0L) < 90_000L) {
            Diag.add("공기밥 취사완료 중복 신호 무시")
            return true
        }
        // 짓는 중인 타이머가 아직 남아 있으면 (보온 전환이 일찍 잡혀도) 반영은 타이머 종료 시점(tick)에 함
        if (!manual) {
            val pending = cooking().filter { it > now }.minOrNull()
            if (pending != null) {
                val leftMin = kotlin.math.ceil((pending - now) / 60_000.0).toInt()
                Diag.add("공기밥 보온 전환 신호 → 아직 취사 중(${leftMin}분 남음), 반영은 타이머 끝날 때")
                return true
            }
        }
        snapshot(RICE)
        val wasStarted = started(RICE)
        val t = today(now)
        val carriedCook = if (!wasStarted && prefs.getString("rice_cook_day", "") == t) {
            cooking().filter { it > now }
        } else {
            emptyList()
        }
        if (!wasStarted) {
            prefs.edit().putString("rice_pots", "[0.0]").putString("rice_day", t)
                .putFloat("rice_used", 0f).putLong("rice_start", now)
                .putString("rice_cook", JSONArray(carriedCook).toString())
                .putString("rice_cook_day", t)
                .putBoolean("alerted_rice", false).apply()
        } else {
            ensureRiceDay(now)
        }
        val c = cooking()
        val hadCooking = c.isNotEmpty()
        if (hadCooking) c.removeAt(0)
        val a = riceAmtsForAdd()
        a += rice().perPot.toDouble()
        val prevPhase = rawCookerPhase(now)
        val ed = prefs.edit().putString("rice_cook", JSONArray(c).toString())
            .putString("rice_cook_day", t)
            .putLong("rice_done_at", now)
            .putBoolean("rice_stir_reminded", false)
            .putBoolean("alerted_rice", false)
            .putString("cooker_phase", PHASE_WARMING)
            .putString("cooker_status", "보온중")
            .putLong("cooker_status_at", now)
            .putString("cooker_status_day", t)
        if (prevPhase != PHASE_WARMING || prefs.getLong("cooker_phase_since", 0L) <= 0L) {
            ed.putLong("cooker_phase_since", now)
        }
        ed.apply()
        saveRice(a)
        val tag = if (hadCooking) "플러그" else "플러그 단독"
        Diag.add("공기밥 취사 완료($tag) → ${a.sum().roundToInt()}공기 남음 · 밥 젓기 1차 방송")
        announce?.invoke(RICE_DONE_SAY)
        checkRice(now)
        return true
    }

    /** 직원이 실제로 보고 고침: i 번째 바트/솥을 pct% 로 */
    @Synchronized fun set(key: String, i: Int, pct: Int): Boolean {
        if (!started(key) || pct !in 0..100) return false
        if (key == RICE) {
            ensureRiceDay(System.currentTimeMillis())
            val a = riceAmts(); if (i !in a.indices) return false
            snapshot(key)
            a[i] = rice().perPot * pct / 100.0
            if (pct > 0 || a.size == 1) prefs.edit().putString("rice_pots", JSONArray(a).toString()).apply() else saveRice(a)
            Diag.add("공기밥 ${i + 1}번째 솥 ${pct}% 로 고침 → ${riceAmts().sum().roundToInt()}공기")
            checkRice(System.currentTimeMillis())
            return true
        }
        val p = pots().firstOrNull { it.key == key } ?: return false
        val v = vats(key); if (i !in v.indices) return false
        snapshot(key)
        v[i].amt = v[i].cap * pct / 100.0
        saveVats(key, v)
        Diag.add("${p.name} ${v[i].size} 바트 ${pct}% 로 고침 → ${"%.1f".format(vats(key).sumOf { it.amt })}${p.unit}")
        checkSoup(p)
        return true
    }

    /**
     * 솥 수 맞추기 (0.1 단위, 하루 중 언제든). 나머지 솥이 있으면 그게 '지금' 솥.
     * 처음이면 그때부터 셈 시작, 이미 세는 중이면 남은 밥만 맞춤(짓는 중인 밥·오늘 판매 기록은 그대로).
     */
    @Synchronized fun riceStart(pots: Double): Boolean {
        if (pots < 0 || pots > 20) return false
        snapshot(RICE)
        val now = System.currentTimeMillis(); val per = rice().perPot.toDouble()
        val tenths = (pots * 10).roundToInt()
        val full = tenths / 10; val rem = tenths % 10
        val a = (if (rem > 0) listOf(rem / 10.0 * per) else emptyList()) + List(full) { per }
        if (!started(RICE)) {
            val t = today(now)
            val keepCook = if (prefs.getString("rice_cook_day", "") == t) {
                cooking().filter { it > now }
            } else {
                emptyList()
            }
            prefs.edit().putString("rice_day", t).putFloat("rice_used", 0f).putLong("rice_start", now)
                .putString("rice_cook", JSONArray(keepCook).toString())
                .putString("rice_cook_day", t)
                .putBoolean("alerted_rice", false).apply()
        } else ensureRiceDay(now)
        saveRice(a)
        Diag.add("공기밥 솥 수 맞춤: ${"%.1f".format(tenths / 10.0)}솥")
        checkRice(now)
        return true
    }

    /** 방금 누른 것 되돌리기 (15초 안) */
    @Synchronized fun undo(key: String): Boolean {
        val (at, m) = undo.remove(key) ?: return false
        if (System.currentTimeMillis() - at > UNDO_MS) return false
        val e = prefs.edit()
        m.forEach { (k, v) ->
            when (v) {
                null -> e.remove(k); is Float -> e.putFloat(k, v); is Int -> e.putInt(k, v); is Long -> e.putLong(k, v)
                is Boolean -> e.putBoolean(k, v); is String -> e.putString(k, v)
            }
        }
        e.apply()
        Diag.add("$key 되돌리기")
        return true
    }

    // ---------------- 밥 예측 ----------------

    private fun minuteOfDay(now: Long) = Calendar.getInstance().apply { timeInMillis = now }.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) + it.get(Calendar.SECOND) / 60.0 }
    private fun weekend(now: Long) = Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.DAY_OF_WEEK).let { it == Calendar.SATURDAY || it == Calendar.SUNDAY }

    /** 지난 1달 평균으로 [from, to) 분 사이에 쓰는 공기 수 */
    private fun usage(from: Double, to: Double, wk: Boolean): Double {
        val r = rice(); val prof = if (wk) r.weekend else r.weekday
        var sum = 0.0
        prof.forEach { (s, v) ->
            val a = maxOf(from, s.toDouble()); val b = minOf(to, (s + r.slotMin).toDouble())
            if (b > a) sum += v * (b - a) / r.slotMin
        }
        return sum
    }

    private data class Plan(val toClose: Double, val runOut: Int, val low: Boolean)

    private fun plan(now: Long): Plan {
        val r = rice(); if (r.perPot <= 0) return Plan(0.0, -1, false)
        val wk = weekend(now); val m = minuteOfDay(now)
        val start = minuteOfDay(prefs.getLong("rice_start", now)).coerceAtMost(m)
        val exp = usage(start, m, wk)
        val used = prefs.getFloat("rice_used", 0f).toDouble()
        val f = if (exp >= 5) (used / exp).coerceIn(0.6, 1.6) else 1.0
        val close = r.closeMin.toDouble()
        val remain = riceAmts().sum()
        val cook = cooking().toMutableList()
        // 실시간 전력 기반 취사중이 3분 이상 지속 중이고 수동 타이머가 없으면 1솥 진행 중으로 예측에 반영
        if (cook.isEmpty() && rawCookerPhase(now) == PHASE_COOKING) {
            val since = prefs.getLong("cooker_phase_since", 0L)
            if (since > 0L && now - since >= 3L * 60_000L) {
                cook += (since + r.cookMin * 60_000L)
            }
        }
        val toClose = usage(m, close, wk) * f
        var cum = 0.0; var runOut = -1; var t = m
        while (t < close) {
            cum += usage(t, t + 1, wk) * f
            val ready = cook.count { it <= now + ((t + 1 - m) * 60_000).toLong() } * r.perPot
            if (cum > remain + ready) { runOut = (t + 1 - m).roundToInt(); break }
            t += 1.0
        }
        val soon = usage(m, m + r.cookMin, wk) * f
        val readySoon = cook.count { it <= now + r.cookMin * 60_000L } * r.perPot
        val low = remain + readySoon - soon < r.margin && toClose > remain + cook.size * r.perPot
        return Plan(toClose, runOut, low)
    }

    /** 다 지어진 밥 더하기 + 밥 지을지 판단 (몇 초마다 불러도 됨) */
    @Synchronized fun startMiyeokTimer(now: Long = System.currentTimeMillis()): Boolean {
        prefs.edit().putLong("miyeok_cook_end", now + 120L * 60_000L).apply()
        Diag.add("미역국 120분 조리 타이머 시작")
        return true
    }

    @Synchronized fun cancelMiyeokTimer(): Boolean {
        prefs.edit().remove("miyeok_cook_end").apply()
        Diag.add("미역국 조리 타이머 취소")
        return true
    }

    private fun fireMiyeokDoneWebhook() {
        kotlin.concurrent.thread(name = "miyeok-ha", isDaemon = true) {
            runCatching {
                val conn = (java.net.URL("http://192.168.0.45/api/webhook/chodang_miyeok_done").openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 3000
                    readTimeout = 3000
                }
                try { conn.responseCode } finally { conn.disconnect() }
            }.onFailure { Diag.add("미역국 HA 웹훅 실패: ${it.message}") }
        }
    }

    /** 미역국 120분 타이머가 끝났는지 확인 (밥 시작 여부와 상관없이 매번 확인) */
    @Synchronized fun tickMiyeok(now: Long) {
        val mEnd = prefs.getLong("miyeok_cook_end", 0L)
        if (mEnd in 1..now) {
            prefs.edit().remove("miyeok_cook_end").apply()
            open("miyeok")
            Diag.add("미역국 120분 조리 완료 → 바트 채움 + 가스밸브 차단 호출")
            fireMiyeokDoneWebhook()
        }
    }

    @Synchronized fun tick(now: Long) {
        tickMiyeok(now)
        if (!started(RICE)) return
        ensureRiceDay(now)
        val c = cooking()
        val done = c.filter { it <= now }
        if (done.isNotEmpty()) {
            c.removeAll(done)
            val a = riceAmtsForAdd()
            repeat(done.size) { a += rice().perPot.toDouble() }
            prefs.edit().putString("rice_cook", JSONArray(c).toString())
                .putLong("rice_done_at", now)
                .putBoolean("rice_stir_reminded", false)
                .putString("cooker_phase", PHASE_WARMING)
                .putString("cooker_status", "보온중")
                .putLong("cooker_phase_since", now)
                .putLong("cooker_status_at", now)
                .putString("cooker_status_day", today(now))
                .apply()
            saveRice(a)
            Diag.add("공기밥 다 지음 → ${a.sum().roundToInt()}공기 남음 · 밥 젓기 1차 방송")
            announce?.invoke(RICE_DONE_SAY)
        }
        val doneAt = prefs.getLong("rice_done_at", 0L)
        val stirred = prefs.getBoolean("rice_stir_reminded", false)
        if (doneAt > 0L && !stirred && now - doneAt >= RICE_STIR_DELAY_MS) {
            prefs.edit().putBoolean("rice_stir_reminded", true).apply()
            Diag.add("공기밥 취사완료 5분 경과 → 밥 젓기 2차 방송")
            announce?.invoke(RICE_DONE_SAY)
        }
        checkRice(now)
    }

    @Volatile private var lastRiceOpenAt = 0L
    @Volatile private var lastAutoCookAt = 0L

    private fun checkRice(now: Long) {
        if (!started(RICE) || rice().weekday.isEmpty()) return
        val m = minuteOfDay(now)
        if (m < 8 * 60 || m >= rice().closeMin) return
        if (now - lastRiceOpenAt < 3 * 60_000L) return
        val low = plan(now).low
        val alerted = prefs.getBoolean("alerted_rice", false)
        if (low && !alerted) {
            prefs.edit().putBoolean("alerted_rice", true).apply()
            Diag.add("공기밥 부족 예상 → 방송")
            if (rice().say.isNotBlank()) announce?.invoke(rice().say)
        } else if (!low && alerted) prefs.edit().putBoolean("alerted_rice", false).apply()
    }

    // ---------------- 직원 폰 앱용 ----------------

    @Synchronized fun json(): String {
        val now = System.currentTimeMillis()
        tickMiyeok(now)   // 미역국 타이머 끝났으면 이 응답부터 바로 반영
        val arr = JSONArray()
        pots().forEach { p ->
            val st = started(p.key)
            val v = if (st) vats(p.key) else VATS.map { (s, f) -> Vat(s, p.pot * f, 0.0, 0) }
            val multi = v.map { it.batch }.distinct().size > 1
            val newest = v.maxOfOrNull { it.batch } ?: 0
            val nowIdx = v.indexOfFirst { it.amt > 0.001 }
            val va = JSONArray()
            v.forEachIndexed { i, x ->
                val pre = if (!multi) "" else if (x.batch == newest) "새 " else "남은 "
                va.put(JSONObject().put("i", i).put("size", x.size).put("pct", (x.amt / x.cap * 100).roundToInt().coerceIn(0, 100))
                    .put("serv", x.amt).put("cap", x.cap).put("now", st && i == nowIdx)
                    .put("label", pre + x.size + if (!st) "" else if (i == nowIdx) " · 지금" else if (x.amt <= 0.001) " · 다 씀" else ""))
            }
            arr.put(JSONObject().put("key", p.key).put("kind", "soup").put("name", p.name).put("ready", p.ready)
                .put("started", st).put("remain", v.sumOf { it.amt }.roundToInt()).put("pot", p.pot).put("alertPct", p.alertPct)
                .put("unit", p.unit).put("action", p.action).put("say", p.say).put("low", soupLow(p)).put("vats", va)
                .put("miyeokCookEndAt", if (p.key == "miyeok") prefs.getLong("miyeok_cook_end", 0L) else 0L))
        }
        val rc = rice()
        val o = JSONObject().put("key", RICE).put("kind", "rice").put("name", "공기밥").put("ready", rc.perPot > 0 && rc.menus.isNotEmpty())
            .put("started", started(RICE)).put("perPot", rc.perPot).put("cookMin", rc.cookMin).put("unit", "공기").put("say", rc.say)
        // 아침 준비용: 최근 평일/주말 하루 평균 사용량
        val wkToday = weekend(now)
        val avgBowls = usage(0.0, 1440.0, wkToday)
        o.put("weekend", wkToday).put("avgBowls", avgBowls.roundToInt())
            .put("avgPots", if (rc.perPot > 0) (avgBowls / rc.perPot * 10).roundToInt() / 10.0 else 0.0)
        if (started(RICE)) {
            tick(now)
        }
        val cs = resolveCookerState(now)
        val cUpdatedAt = prefs.getLong("cooker_status_at", 0L)
        o.put("cookerPhase", cs.phase)
            .put("cookerStatus", cs.label)
            .put("cookerCooking", cs.phase == PHASE_COOKING)
            .put("cookerSince", cs.sinceAt)
            .put("cookerRemainMin", cs.remainMin)
            .put("cookerWarmMin", cs.warmMin)
            .put("cookerUpdatedAt", cUpdatedAt)
        if (started(RICE)) {
            val a = riceAmts()
            val pl = plan(now)
            val doneAt = if (cs.phase == PHASE_WARMING) cs.sinceAt else 0L
            val doneMin = if (cs.phase == PHASE_WARMING) cs.warmMin else -1
            val usedToday = prefs.getFloat("rice_used", 0f).toDouble().coerceAtLeast(0.0)
            o.put("usedToday", usedToday.roundToInt())
                .put("usedPots", if (rc.perPot > 0) (usedToday / rc.perPot * 10).roundToInt() / 10.0 else 0.0)
            o.put("remain", a.sum().roundToInt()).put("potsNow", (a.sum() / rc.perPot * 10).roundToInt() / 10.0)
                .put("pots", JSONArray(a.map { (it / rc.perPot * 100).roundToInt().coerceIn(0, 100) }))
                .put("cooking", JSONArray(cooking().map { kotlin.math.ceil(((it - now) / 60_000.0).coerceAtLeast(0.0)).toInt() }))
                .put("riceDoneAt", doneAt).put("riceDoneMin", doneMin)
                .put("toClose", pl.toClose.roundToInt()).put("runOut", pl.runOut).put("low", pl.low)
                .put("closed", minuteOfDay(now) >= rc.closeMin)
        } else {
            val activeCook = activeCooking(now)
            o.put("cooking", JSONArray(activeCook.map { kotlin.math.ceil(((it - now) / 60_000.0).coerceAtLeast(0.0)).toInt() }))
        }
        arr.put(o)
        return JSONObject().put("items", arr).put("now", now).toString()
    }

    private fun saveLast() {
        val o = JSONObject()
        last.forEach { (t, m) -> o.put(t, JSONObject(m as Map<*, *>)) }
        val rd = JSONObject()
        riceDeducted.forEach { (t, n) -> if (n > 0) rd.put(t, n) }
        prefs.edit()
            .putString("last", o.toString())
            .putString("rice_deducted", rd.toString())
            .apply()
    }
}

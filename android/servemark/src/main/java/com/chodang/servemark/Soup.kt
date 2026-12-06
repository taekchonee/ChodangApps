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

    /** 밥솥 하나 (남은 공기, 실제 포스 판매 차감량, 빈 솥 자리표시 여부) */
    data class RicePot(var amt: Double, var sold: Double = 0.0, var placeholder: Boolean = false)

    companion object {
        const val RICE = "rice"
        const val UNDO_MS = 15_000L
        const val RICE_DONE_SAY = "취사가 완료되었습니다. 밥을 저어주세요"
        const val RICE_STIR_DELAY_MS = 5L * 60_000L
        const val PHASE_COOKING = "cooking"
        /** 뜸 깜빡임 방지: 취사중 → 보온/대기로 내려간 신호는 이 시간 동안 계속 유지돼야 인정 (전력이 250W 근처에서 흔들림) */
        const val COOKER_DROP_CONFIRM_MS = 3L * 60_000L
        /** 타이머가 끝나도 밥솥이 아직 취사 중(뜸)이면 완료를 미루는 최대 시간 */
        const val RICE_STEAM_MAX_MS = 10L * 60_000L
        /** 취사 중 전력 기록 간격 */
        const val COOKER_LOG_EVERY_MS = 60_000L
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
            val ed = prefs.edit().putString("rice_day", t).putString("rice_rollover_day", t)
                .putFloat("rice_used", 0f).putLong("rice_start", now)
                .putString("rice_cook", JSONArray(keepCook).toString())
                .putBoolean("alerted_rice", false).putBoolean("alerted_instant", false)
                .putLong("rice_done_at", 0L).putBoolean("rice_stir_reminded", false)
            if (prefs.contains("rice_pots")) {
                val carried = ricePotList().filter { it.amt > 0.001 }.map { RicePot(it.amt, 0.0, false) }
                ed.putString("rice_pots", encodeRicePots(carried.ifEmpty { listOf(RicePot(0.0, 0.0, true)) }))
            }
            ed.apply()
        }
    }

    /** 자정 직후 아직 오늘 수량을 설정하기 전에도 어제 빈 솥·사용량·알림 플래그를 미리 정리 */
    private fun rolloverRiceIfNewDay(now: Long) {
        val t = today(now)
        if (!prefs.contains("rice_pots")) return
        if (prefs.getString("rice_day", "") == t || prefs.getString("rice_rollover_day", "") == t) return
        val carried = ricePotList().filter { it.amt > 0.001 }.map { RicePot(it.amt, 0.0, false) }
        val keepCook = if (prefs.getString("rice_cook_day", "") == t) cooking().filter { it > now } else emptyList()
        prefs.edit()
            .putString("rice_rollover_day", t)
            .putFloat("rice_used", 0f)
            .putString("rice_cook", JSONArray(keepCook).toString())
            .putBoolean("alerted_rice", false)
            .putBoolean("alerted_instant", false)
            .putLong("rice_done_at", 0L)
            .putBoolean("rice_stir_reminded", false)
            .putString("rice_pots", encodeRicePots(carried.ifEmpty { listOf(RicePot(0.0, 0.0, true)) }))
            .apply()
    }

    private fun normalizeCookerPhase(status: String, powerWatts: Double?): String {
        val clean = status.trim()
        val lower = clean.lowercase(Locale.US)
        return when {
            clean.contains("대기") || clean.contains("꺼짐") || clean.contains("종료") || lower == "idle" || lower == "off" || lower == "standby" -> PHASE_IDLE
            clean.contains("보온") || clean.contains("완료") || lower == "warming" || lower == "warm" -> PHASE_WARMING
            clean.contains("취사") -> PHASE_COOKING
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
        val rawNext = normalizeCookerPhase(status, powerWatts)
        if (rawNext.isEmpty()) return ""
        val prevPhase = rawCookerPhase(now)
        val prevSince = prefs.getLong("cooker_phase_since", 0L)
        // 뜸 깜빡임 방지: 취사중 → 보온/대기로 내려간 신호는 3분 계속 유지돼야 인정하고, 그 전에는 취사중으로 둔다
        var dropSince = prefs.getLong("cooker_drop_since", 0L)
        val nextPhase = if (prevPhase == PHASE_COOKING && rawNext != PHASE_COOKING) {
            if (dropSince <= 0L) dropSince = now
            if (now - dropSince < COOKER_DROP_CONFIRM_MS) PHASE_COOKING else rawNext
        } else {
            dropSince = 0L
            rawNext
        }
        val label = phaseLabel(nextPhase)
        val ed = prefs.edit()
            .putString("cooker_phase", nextPhase)
            .putString("cooker_status", label)
            .putLong("cooker_status_at", now)
            .putString("cooker_status_day", today(now))
            .putLong("cooker_drop_since", dropSince)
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
                    // 취사 → 대기로 바로 바뀌는 경우도 있다 (취사 끝 직후 전력이 10W 밑으로 3분 넘게 떨어짐): 15분 넘게 취사했으면 완료로 봄
                    if (prevPhase == PHASE_COOKING && prevSince > 0L && now - prevSince >= 15L * 60_000L) {
                        autoFinishCook = true
                    }
                }
            }
            val pTag = if (powerWatts != null) " (${"%.0f".format(powerWatts)}W)" else ""
            Diag.add("밥솥 단계 변경: ${phaseLabel(prevPhase)} → $label$pTag")
        } else if (nextPhase != PHASE_IDLE && prevSince <= 0L) {
            ed.putLong("cooker_phase_since", now)
        }
        if (powerWatts != null && (nextPhase == PHASE_COOKING || prevPhase == PHASE_COOKING) &&
            now - prefs.getLong("cooker_log_at", 0L) >= COOKER_LOG_EVERY_MS) {
            ed.putLong("cooker_log_at", now)
            val hold = if (rawNext != nextPhase) " (보온 전환 확인 중)" else ""
            Diag.add("밥솥 전력 ${"%.0f".format(powerWatts)}W · ${phaseLabel(nextPhase)}$hold")
        }
        ed.apply()
        if (autoFinishCook) {
            // 전력으로 취사가 끝난 것을 확인했으니 40분 타이머가 남아 있어도 지금 반영한다
            finishRiceCook(manual = false, fromPower = true)
            if (nextPhase == PHASE_IDLE) {
                // finishRiceCook 이 보온중으로 적어 두므로, 실제 상태(대기)로 되돌려 놓는다
                prefs.edit().putString("cooker_phase", PHASE_IDLE).putString("cooker_status", label)
                    .putLong("cooker_phase_since", 0L)
                    .putLong("rice_done_at", 0L).putBoolean("rice_stir_reminded", false).apply()
            }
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

    private fun ricePotList(): MutableList<RicePot> = runCatching {
        val a = JSONArray(prefs.getString("rice_pots", "[]"))
        (0 until a.length()).map { idx ->
            val obj = a.optJSONObject(idx)
            if (obj != null) {
                RicePot(
                    amt = obj.optDouble("amt", 0.0),
                    sold = obj.optDouble("sold", 0.0),
                    placeholder = obj.optBoolean("placeholder", false)
                )
            } else {
                RicePot(amt = a.optDouble(idx, 0.0), sold = 0.0, placeholder = false)
            }
        }.toMutableList()
    }.getOrDefault(mutableListOf())

    private fun encodeRicePots(list: List<RicePot>): String {
        val keep = list.map {
            val cleanAmt = if (it.amt > 0.001) it.amt else 0.0
            RicePot(cleanAmt, it.sold.coerceAtLeast(0.0), it.placeholder && cleanAmt <= 0.001)
        }.ifEmpty { listOf(RicePot(0.0, 0.0, placeholder = true)) }
        val arr = JSONArray()
        keep.forEach {
            arr.put(JSONObject().put("amt", it.amt).put("sold", it.sold).put("placeholder", it.placeholder))
        }
        return arr.toString()
    }

    private fun riceAmts(): MutableList<Double> = ricePotList().map { it.amt }.toMutableList()

    /** 오늘 지은 솥을 순서대로 저장. 다 쓴 빈 솥(0)도 지우지 않고 남겨 둠 → 오늘 몇 솥이 나갔는지 보임 */
    private fun saveRicePots(list: List<RicePot>) {
        prefs.edit().putString("rice_pots", encodeRicePots(list)).apply()
    }

    /**
     * 새 솥을 더하기 위한 목록. 실제 쓴 빈 솥은 남기고, 자리표시용 빈 솥(placeholder)만 제거.
     */
    private fun ricePotsForAdd(): MutableList<RicePot> =
        ricePotList().apply { removeAll { it.placeholder && it.amt <= 0.001 } }

    /** 주문은 들어왔는데 아직 서빙완료가 안 돼서 잔량에서 안 빠진 공기밥 (나가야 할 밥) */
    private fun pendingRice(): Int =
        last.entries.sumOf { (t, m) -> maxOf(0, (m[RICE] ?: 0) - (riceDeducted[t] ?: 0)) }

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
            while (left > 0.0001 && i >= 0) {
                val room = (caps[i] - amts[i]).coerceAtLeast(0.0)
                val d = minOf(room, left); amts[i] += d; left -= d; i--
            }
            if (left > 0.0001) {
                for (j in (cur + 1) until amts.size) {
                    val room = (caps[j] - amts[j]).coerceAtLeast(0.0)
                    val d = minOf(room, left); amts[j] += d; left -= d
                    if (left <= 0.0001) break
                }
            }
            if (left > 0.0001) amts[amts.lastIndex] += left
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
            val pots = ricePotList()
            val before = pots.map { it.amt }
            val a = before.toMutableList()
            take(a, a.map { maxOf(it, rice().perPot.toDouble()) }, n.toDouble())
            pots.forEachIndexed { idx, rp ->
                val diff = before[idx] - a[idx]
                if (diff > 0.0001) rp.sold += diff
                else if (diff < -0.0001) rp.sold = (rp.sold + diff).coerceAtLeast(0.0)
                rp.amt = a[idx]
                if (rp.amt > 0.001) rp.placeholder = false
            }
            saveRicePots(pots)
            prefs.edit().putFloat("rice_used", (prefs.getFloat("rice_used", 0f) + n).coerceAtLeast(0f)).apply()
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
        val names = if (key == RICE) listOf(
            "rice_day", "rice_rollover_day", "rice_used", "rice_cook", "rice_cook_day", "rice_start", "rice_pots",
            "alerted_rice", "alerted_instant", "rice_done_at", "rice_stir_reminded",
            "cooker_phase", "cooker_status", "cooker_phase_since", "cooker_status_at", "cooker_status_day"
        ) else listOf("vats_$key", "started_$key", "alerted_$key", "miyeok_cook_end")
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
                prefs.edit().putString("rice_pots", encodeRicePots(listOf(RicePot(0.0, 0.0, placeholder = true)))).putString("rice_day", t)
                    .putFloat("rice_used", 0f).putLong("rice_start", now)
                    .putString("rice_cook", JSONArray(existing).toString())
                    .putString("rice_cook_day", t)
                    .putBoolean("alerted_rice", false).putBoolean("alerted_instant", false).apply()
            } else {
                ensureRiceDay(now)
            }
            val c = cooking().apply { add(now + rice().cookMin * 60_000L) }
            lastRiceOpenAt = now
            prefs.edit().putString("rice_cook", JSONArray(c).toString())
                .putString("rice_cook_day", t)
                .putBoolean("alerted_rice", false).putBoolean("alerted_instant", false).apply()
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
    @Synchronized fun finishRiceCook(manual: Boolean = false, fromPower: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("rice_done_at", 0L) < 15L * 60_000L) {
            Diag.add("공기밥 취사완료 중복 신호 무시")
            return true
        }
        // 짓는 중인 타이머가 아직 남아 있으면 (보온 전환이 일찍 잡혀도) 반영은 타이머 종료 시점(tick)에 함
        if (!manual && !fromPower) {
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
            rolloverRiceIfNewDay(now)
            val carriedPots = if (prefs.contains("rice_pots")) ricePotList().filter { it.amt > 0.001 } else emptyList()
            prefs.edit().putString("rice_pots", encodeRicePots(carriedPots.ifEmpty { listOf(RicePot(0.0, 0.0, true)) }))
                .putString("rice_day", t).putString("rice_rollover_day", t)
                .putFloat("rice_used", 0f).putLong("rice_start", now)
                .putString("rice_cook", JSONArray(carriedCook).toString())
                .putString("rice_cook_day", t)
                .putBoolean("alerted_rice", false).putBoolean("alerted_instant", false).apply()
        } else {
            ensureRiceDay(now)
        }
        val c = cooking()
        val hadCooking = c.isNotEmpty()
        if (hadCooking) c.removeAt(0)
        val pots = ricePotsForAdd()
        pots += RicePot(rice().perPot.toDouble(), 0.0, false)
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
        saveRicePots(pots)
        val tag = if (hadCooking) "플러그" else "플러그 단독"
        Diag.add("공기밥 취사 완료($tag) → ${pots.sumOf { it.amt }.roundToInt()}공기 남음 · 밥 젓기 1차 방송")
        announce?.invoke(RICE_DONE_SAY)
        checkRice(now)
        return true
    }

    /** 직원이 실제로 보고 고침: i 번째 바트/솥을 pct% 로 */
    @Synchronized fun set(key: String, i: Int, pct: Int): Boolean {
        if (!started(key) || pct !in 0..100) return false
        if (key == RICE) {
            ensureRiceDay(System.currentTimeMillis())
            val pots = ricePotList(); if (i !in pots.indices) return false
            snapshot(key)
            pots[i].amt = rice().perPot * pct / 100.0
            pots[i].placeholder = false
            saveRicePots(pots)
            Diag.add("공기밥 ${i + 1}번째 솥 ${pct}% 로 고침 → ${pots.sumOf { it.amt }.roundToInt()}공기")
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

    /** 직원이 실제 인분/공기 단위로 바트·솥 남은 양을 직접 보정 */
    @Synchronized fun setServings(key: String, i: Int, serv: Double): Boolean {
        if (!started(key)) return false
        val now = System.currentTimeMillis()
        if (key == RICE) {
            ensureRiceDay(now)
            val pots = ricePotList(); if (i !in pots.indices) return false
            val maxBowls = rice().perPot.toDouble().coerceAtLeast(1.0)
            snapshot(key)
            pots[i].amt = serv.coerceIn(0.0, maxBowls)
            pots[i].placeholder = false
            saveRicePots(pots)
            Diag.add("공기밥 ${i + 1}번째 솥 ${"%.1f".format(pots[i].amt)}공기로 고침 → ${pots.sumOf { it.amt }.roundToInt()}공기")
            checkRice(now)
            return true
        }
        val p = pots().firstOrNull { it.key == key } ?: return false
        val v = vats(key); if (i !in v.indices) return false
        snapshot(key)
        v[i].amt = serv.coerceIn(0.0, v[i].cap)
        saveVats(key, v)
        Diag.add("${p.name} ${v[i].size} 바트 ${"%.1f".format(v[i].amt)}${p.unit}로 고침 → ${"%.1f".format(vats(key).sumOf { it.amt })}${p.unit}")
        checkSoup(p)
        return true
    }

    /** +1 / -1 인분(공기) 단위 보정 */
    @Synchronized fun step(key: String, i: Int, delta: Int): Boolean {
        if (!started(key)) return false
        if (key == RICE) {
            val pots = ricePotList(); if (i !in pots.indices) return false
            return setServings(key, i, pots[i].amt + delta)
        }
        val v = vats(key); if (i !in v.indices) return false
        return setServings(key, i, v[i].amt + delta)
    }

    /**
     * 솥 수 맞추기 (0.1 단위, 하루 중 언제든). 나머지 솥이 있으면 그게 '지금' 솥.
     * 처음이면 그때부터 셈 시작, 이미 세는 중이면 남은 밥만 맞춤(짓는 중인 밥·오늘 판매 기록은 그대로).
     */
    /** 실수로 만든 공기밥 솥을 목록에서 삭제 (오늘 판매량은 유지하고 빈 솥 수에서만 제외) */
    @Synchronized fun deleteRicePot(i: Int): Boolean {
        if (!started(RICE)) return false
        val now = System.currentTimeMillis()
        ensureRiceDay(now)
        val pots = ricePotList()
        if (i !in pots.indices) return false
        snapshot(RICE)
        val removed = pots.removeAt(i)
        saveRicePots(pots)
        Diag.add("공기밥 ${i + 1}번째 솥 삭제 (남은=${"%.1f".format(removed.amt)}, 판매=${"%.1f".format(removed.sold)}) → ${pots.sumOf { it.amt }.roundToInt()}공기")
        checkRice(now)
        return true
    }

    @Synchronized fun riceStart(pots: Double): Boolean {
        if (pots < 0 || pots > 20) return false
        snapshot(RICE)
        val now = System.currentTimeMillis(); val per = rice().perPot.toDouble()
        val tenths = (pots * 10).roundToInt()
        val full = tenths / 10; val rem = tenths % 10
        val newPots = (if (rem > 0) listOf(RicePot(rem / 10.0 * per)) else emptyList()) + List(full) { RicePot(per) }
        val oldEmpties = if (started(RICE)) {
            ensureRiceDay(now)
            ricePotList().filter { !it.placeholder && it.amt <= 0.001 }
        } else {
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
            emptyList()
        }
        val combined = oldEmpties + newPots
        saveRicePots(combined.ifEmpty { listOf(RicePot(0.0, 0.0, placeholder = true)) })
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
        // 서빙대기 주문(나가야 할 밥)은 이미 쓴 것으로 보고 예측한다 (표시 잔량은 서빙완료 기준 그대로)
        val remain = riceAmts().sum() - pendingRice()
        val cook = cooking().toMutableList()
        // 실시간 전력 기반 취사중이 3분 이상 지속 중이고 수동 타이머가 없으면 1솥 진행 중으로 예측에 반영
        if (cook.isEmpty() && rawCookerPhase(now) == PHASE_COOKING) {
            val since = prefs.getLong("cooker_phase_since", 0L)
            if (since > 0L && now - since >= 1L * 60_000L) {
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
        snapshot("miyeok")
        prefs.edit().putLong("miyeok_cook_end", now + 120L * 60_000L).apply()
        Diag.add("미역국 120분 조리 타이머 시작")
        return true
    }

    @Synchronized fun cancelMiyeokTimer(): Boolean {
        snapshot("miyeok")
        prefs.edit().remove("miyeok_cook_end").apply()
        Diag.add("미역국 조리 타이머 취소")
        return true
    }

    private fun fireMiyeokDoneWebhook() {
        kotlin.concurrent.thread(name = "miyeok-ha", isDaemon = true) {
            var ok = false
            var lastErr = ""
            for (attempt in 1..2) {
                val r = runCatching {
                    val conn = (java.net.URL("http://192.168.0.45/api/webhook/chodang_miyeok_done").openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 3000
                        readTimeout = 3000
                    }
                    try { conn.responseCode } finally { conn.disconnect() }
                }
                val code = r.getOrNull()
                if (code != null && code in 200..299) { ok = true; break }
                lastErr = r.exceptionOrNull()?.message ?: "HTTP ${code ?: "?"}"
                if (attempt == 1) Thread.sleep(1500)
            }
            if (!ok) {
                Diag.add("미역국 가스밸브 차단 실패: $lastErr")
                announce?.invoke("미역국 120분 타이머 완료, 가스밸브 자동 차단에 실패했습니다. 직접 확인하세요")
            }
        }
    }

    /** 미역국 120분 타이머가 끝났는지 확인 (어제 등 3시간 넘게 지난 타이머는 폐기) */
    @Synchronized fun tickMiyeok(now: Long) {
        val mEnd = prefs.getLong("miyeok_cook_end", 0L)
        if (mEnd in 1..now) {
            prefs.edit().remove("miyeok_cook_end").apply()
            if (now - mEnd > 3 * 3600_000L) {
                Diag.add("미역국 지난 타이머 폐기 (3시간 초과)")
                return
            }
            open("miyeok")
            Diag.add("미역국 120분 조리 완료 → 바트 채움 + 가스밸브 차단 호출")
            announce?.invoke("미역국 120분 조리가 완료되었습니다. 바트를 확인해 주세요")
            fireMiyeokDoneWebhook()
        }
    }

    @Synchronized fun tick(now: Long) {
        tickMiyeok(now)
        rolloverRiceIfNewDay(now)
        if (!started(RICE)) return
        ensureRiceDay(now)
        val c = cooking()
        // 뜸: 타이머가 끝나도 밥솥이 아직 취사 중이면 완료를 미루고, 최대 10분까지 기다린다
        val steaming = rawCookerPhase(now) == PHASE_COOKING
        val done = c.filter { it <= now && !(steaming && now - it < RICE_STEAM_MAX_MS) }
        if (steaming && done.size < c.count { it <= now }) {
            val logAt = prefs.getLong("steam_log_at", 0L)
            if (now - logAt >= COOKER_LOG_EVERY_MS) {
                prefs.edit().putLong("steam_log_at", now).apply()
                Diag.add("공기밥 타이머 끝 · 밥솥 아직 취사 중 → 뜸으로 보고 완료를 기다림 (최대 10분)")
            }
        }
        if (done.isNotEmpty()) {
            c.removeAll(done)
            val pots = ricePotsForAdd()
            repeat(done.size) { pots += RicePot(rice().perPot.toDouble(), 0.0, false) }
            prefs.edit().putString("rice_cook", JSONArray(c).toString())
                .putLong("rice_done_at", now)
                .putBoolean("rice_stir_reminded", false)
                .putString("cooker_phase", PHASE_WARMING)
                .putString("cooker_status", "보온중")
                .putLong("cooker_phase_since", now)
                .putLong("cooker_status_at", now)
                .putString("cooker_status_day", today(now))
                .apply()
            saveRicePots(pots)
            Diag.add("공기밥 다 지음 → ${pots.sumOf { it.amt }.roundToInt()}공기 남음 · 밥 젓기 1차 방송")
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

    private fun isNearClose(now: Long): Boolean {
        val rc = rice()
        val m = minuteOfDay(now)
        return rc.closeMin > 0 && m >= rc.closeMin - 30 && m < rc.closeMin
    }

    private fun checkRice(now: Long) {
        if (!started(RICE)) return
        val short = pendingRice() - riceAmts().sum()
        val alertedI = prefs.getBoolean("alerted_instant", false)
        if (short > 0.5 && !alertedI) {
            val n = kotlin.math.ceil(short).toInt()
            prefs.edit().putBoolean("alerted_instant", true).apply()
            Diag.add("공기밥 모자람 ${n}공기 (주문 ${pendingRice()} > 솥 ${riceAmts().sum().roundToInt()}) → 즉석밥 방송")
            announce?.invoke("밥이 모자라요. 즉석밥 ${n}개 돌리세요")
        } else if (short <= 0.5 && alertedI) prefs.edit().putBoolean("alerted_instant", false).apply()
        if (rice().weekday.isEmpty()) return
        val m = minuteOfDay(now)
        if (m < 8 * 60 || m >= rice().closeMin) return
        if (now - lastRiceOpenAt < 3 * 60_000L) return
        val low = plan(now).low
        val nearClose = isNearClose(now)
        val alerted = prefs.getBoolean("alerted_rice", false)
        if (low && !alerted) {
            prefs.edit().putBoolean("alerted_rice", true).apply()
            if (nearClose) {
                Diag.add("공기밥 마감 임박 부족 → 즉석밥 안내")
                announce?.invoke("마감 전이라 새 밥을 짓기엔 늦어요. 부족하면 즉석밥을 준비해 주세요")
            } else {
                Diag.add("공기밥 부족 예상 → 방송")
                if (rice().say.isNotBlank()) announce?.invoke(rice().say)
            }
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
            val potList = ricePotList()
            val a = potList.map { it.amt }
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
                .put("pendingOrders", pendingRice())
                .put("potBowls", JSONArray(a.map { it.roundToInt().coerceAtLeast(0) }))
                .put("potDetails", JSONArray().apply {
                    potList.forEachIndexed { idx, rp ->
                        put(JSONObject().put("i", idx)
                            .put("pct", (rp.amt / rc.perPot * 100).roundToInt().coerceIn(0, 100))
                            .put("bowls", rp.amt.roundToInt().coerceAtLeast(0))
                            .put("sold", rp.sold.roundToInt().coerceAtLeast(0))
                            .put("placeholder", rp.placeholder))
                    }
                })
                .put("toClose", pl.toClose.roundToInt()).put("runOut", pl.runOut).put("low", pl.low)
                .put("nearClose", isNearClose(now))
                .put("closed", minuteOfDay(now) >= rc.closeMin)
            val (lv, say, why) = riceAdvice(now, a.sum(), pl, cs, rc)
            o.put("adviceLevel", lv).put("adviceSay", say).put("adviceWhy", why)
        } else {
            val activeCook = activeCooking(now)
            o.put("cooking", JSONArray(activeCook.map { kotlin.math.ceil(((it - now) / 60_000.0).coerceAtLeast(0.0)).toInt() }))
        }
        arr.put(o)
        return JSONObject().put("items", arr).put("now", now).toString()
    }

    /** 공기밥 카드 맨 아래 결론 문장: (level ok|warn|danger, 문장, 이유). 밥 짓는 시간은 설정값(40분) 기준 */
    private fun riceAdvice(now: Long, sum: Double, pl: Plan, cs: CookerState, rc: Rice): Triple<String, String, String> {
        if (minuteOfDay(now) >= rc.closeMin) return Triple("ok", "영업 마감 시간", "")
        val pend = pendingRice()
        val real = sum - pend
        val s = sum.roundToInt()
        val head = if (pend > 0) "솥에 ${s}공기 중 ${pend}공기는 이미 주문 받음 → 실제 ${real.roundToInt()}공기" else "솥에 ${s}공기"
        val cookLeft = cooking().filter { it > now }.minOrNull()?.let { kotlin.math.ceil((it - now) / 60_000.0).toInt() }
            ?: if (cs.phase == PHASE_COOKING) cs.remainMin.coerceAtLeast(0) else -1
        val isCooking = cookLeft >= 0
        val hhmm = { min: Int -> SimpleDateFormat("H시 mm분", Locale.KOREA).format(Date(now + min * 60_000L)).replace(" 00분", "") }
        if (real < -0.5) {
            val n = kotlin.math.ceil(-real).toInt()
            val say = if (isCooking) "즉석밥 ${n}개 돌리세요" else "즉석밥 ${n}개 돌리고, 지금 밥 지으세요"
            val why = "솥에 ${s}공기인데 이미 ${pend}공기 주문 받음" + (if (isCooking) "\n${cookLeft}분 뒤 ${rc.perPot}공기 나와요" else "")
            return Triple("danger", say, why)
        }
        if (isCooking) {
            if (pl.runOut < 0) return Triple("ok", "밥 나올 때까지 버틸 수 있어요", "$head\n${cookLeft}분 뒤 ${rc.perPot}공기 나오면 마감까지 충분해요")
            if (pl.runOut <= cookLeft) return Triple("danger", "밥 나오기 전에 떨어질 수 있어요 · 즉석밥 준비", "$head\n약 ${pl.runOut}분 뒤 바닥, 밥은 ${cookLeft}분 뒤 나와요")
            val dl = pl.runOut - rc.cookMin
            return if (dl <= 0) Triple("danger", "한 솥 더 지금 지으세요", "$head\n짓는 밥까지 써도 약 ${pl.runOut}분 뒤 바닥나요")
            else Triple("warn", "한 솥 더: ${hhmm(dl)}까지 지으세요", "$head\n짓는 밥까지 써도 약 ${pl.runOut}분 뒤 바닥나요")
        }
        if (pl.runOut < 0) return Triple("ok", "오늘은 더 안 지어도 돼요", "$head\n마감까지 약 ${pl.toClose.roundToInt()}공기 필요")
        val dl = pl.runOut - rc.cookMin
        if (dl <= 0 && isNearClose(now)) return Triple("warn", "마감 임박 · 부족하면 즉석밥 준비", "$head\n마감(${rc.close}) 전이라 새 밥 짓기는 늦고 약 ${pl.runOut}분 뒤 바닥 예상")
        if (dl <= 0) return Triple("danger", "지금 지으세요", "$head\n약 ${pl.runOut}분 뒤 바닥 · 밥 짓는 데 ${rc.cookMin}분")
        return Triple(if (dl <= 15) "warn" else "ok", "${hhmm(dl)}까지만 지으면 돼요", "$head\n약 ${pl.runOut}분 뒤 바닥 · 밥 짓는 데 ${rc.cookMin}분")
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

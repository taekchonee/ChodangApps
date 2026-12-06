package com.chodang.servemark

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 주방 주문표(티켓). 홀 포스기 테이블 칸에서 읽은 메뉴로 만듭니다.
 * - 새 주문: 테이블의 메뉴 전체로 티켓 하나 (kind=new)
 * - 추가 주문: 조리 전 티켓이 있으면 거기에 더하고, 없으면 '추가' 티켓을 새로 (맨 앞, kind=add)
 * - 메뉴 변경(빠지고 늘어남): 조리 전 티켓이면 그 안에서 바꾸고, 없으면 '변경' 티켓 (kind=change)
 * - 취소된 메뉴는 바로 지우지 않고 취소선으로 잠깐(CANCEL_SHOW) 보여 줍니다.
 * - 주문 전체 취소 → 카드에 '주문 취소'를 잠깐 띄운 뒤 삭제
 * - 테이블 이동 → 티켓을 새 테이블로 옮김 (movedFrom 기록)
 * - 주방 '조리완료' → cooked 시각 기록 (되돌리기 가능)
 * - 홀 '서빙완료' 또는 결제로 테이블이 비면 → 조용히 삭제
 * 메인 스레드에서 바꾸고, 주방 화면 서버(다른 스레드)는 json() 으로 읽기만 합니다.
 */
class Kitchen(context: Context) {

    companion object {
        /** 조리가 필요 없는 메뉴: 카드 아래에 작게만 표시, 이것만으로는 주방 카드를 만들지 않음 */
        val EXTRA: List<String> get() = RemoteConfig.extra
        /** 담아 나가기만 하는 메뉴: 같은 크기로 살짝 흐리게 */
        val LOW: List<String> get() = RemoteConfig.low
        /** 여러 주문을 묶어 한 번에 조리하는 메뉴 → 주방 화면 위에 합계 */
        val BATCH: List<String> get() = RemoteConfig.batch
        private const val PREPAID_DONE_KEEP = 3 * 60_000L
        /** 취소 표시를 남겨 두는 시간 */
        const val CANCEL_SHOW = 90_000L
        private const val MAX_RECENT_SERVED = 8

        /** 조리가 필요한 메뉴인지 */
        fun forKitchen(name: String) = EXTRA.none { name.contains(it) }
        private fun needsCooking(m: Map<String, Int>) = m.keys.any { forKitchen(it) }
    }

    /** 추가 주문 한 줄 (메뉴, 수량, 추가된 시각) */
    data class Add(val name: String, var qty: Int, val at: Long)

    data class ServedRecord(val table: String, val summary: String, val count: Int, val at: Long)

    data class Ticket(
        val id: Long,
        var table: String,
        val items: LinkedHashMap<String, Int>,
        val kind: String,          // new / add / change
        val created: Long,
        var cooked: Long = 0L,
        val cancelled: LinkedHashMap<String, Int> = LinkedHashMap(),
        var cancelAt: Long = 0L,   // 마지막으로 메뉴가 취소된 시각
        var voided: Long = 0L,     // 주문 전체가 취소된 시각
        var movedFrom: String = "",
        /** items 중 나중에 추가된 몫 (카드에서 구분선 아래에 표시) */
        val adds: MutableList<Add> = mutableListOf(),
        /** 홀에서 서빙완료한 시각 (주방 화면에서 숨김, 서빙완료 해제하면 되살림) */
        var served: Long = 0L,
        /** 선결제: 홀에서 결제가 먼저 끝났지만 아직 조리 전인 주문표 (조리완료 전까지 주방 화면에 남김) */
        var prepaid: Boolean = false,
    )

    private val prefs = context.applicationContext.getSharedPreferences("kitchen", Context.MODE_PRIVATE)
    private val tickets = mutableListOf<Ticket>()
    /** 새 주문 표가 생길 때 앞에 밀려 있던 그릇 수 (그릇당 조리시간 학습용, 메모리만) */
    private val aheadAt = HashMap<Long, Int>()
    /** 포스기 전체 주문 기준 학습: 주문→조리완료 분, 걸린 그릇 수(앞선 그릇 포함) */
    @Volatile var onCookSample: ((Double, Int) -> Unit)? = null

    private fun sampleCooked(t: Ticket, now: Long) {
        val ahead = aheadAt.remove(t.id) ?: return
        if (t.kind != "new" || t.adds.isNotEmpty() || t.prepaid) return
        val own = t.items.entries.filter { forKitchen(it.key) }.sumOf { it.value }
        if (own <= 0) return
        val ms = now - t.created
        if (ms <= 0L || ms > 90 * 60_000L) return
        onCookSample?.invoke(ms / 60_000.0, ahead + own)
    }
    /** 테이블별 마지막으로 읽은 메뉴 (추가·취소를 알아채기 위함) */
    private val lastItems = mutableMapOf<String, Map<String, Int>>()
    /** 테이블별 최초 주문 시각 (카드의 큰 경과 시간 기준) */
    private val start = mutableMapOf<String, Long>()
    private var nextId = System.currentTimeMillis()
    @Volatile private var snapshot: String = "{\"tickets\":[]}"

    private var statsDay = ""
    private var paidSales = 0L
    @Volatile private var activeSales = 0L
    private var countChodang = 0
    private var countJjamppong = 0
    private var countJeyuk = 0
    private val menuCounts = LinkedHashMap<String, Int>()
    private val recentServed = mutableListOf<ServedRecord>()

    private fun todayStr(now: Long) = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(now))

    private fun ensureStatsDay(now: Long) {
        val d = todayStr(now)
        if (statsDay == d) return
        statsDay = d
        paidSales = 0L
        countChodang = 0
        countJjamppong = 0
        countJeyuk = 0
        menuCounts.clear()
        recentServed.clear()
        saveStats()
    }

    private fun adjustDailyCounts(items: Map<String, Int>, sign: Int) {
        items.forEach { (name, qty) ->
            val d = qty * sign
            when {
                name.contains("초당순두부") -> countChodang = (countChodang + d).coerceAtLeast(0)
                name.contains("짬뽕순두부") -> countJjamppong = (countJjamppong + d).coerceAtLeast(0)
                name.contains("제육") -> countJeyuk = (countJeyuk + d).coerceAtLeast(0)
            }
            val clean = name.trim()
            if (clean.isNotEmpty() && forKitchen(clean)) {
                val next = (menuCounts[clean] ?: 0) + d
                if (next > 0) menuCounts[clean] = next else menuCounts.remove(clean)
            }
        }
        saveStats()
    }

    private fun saveStats() {
        val mc = JSONObject()
        menuCounts.forEach { (k, v) -> if (v > 0) mc.put(k, v) }
        val rs = JSONArray()
        recentServed.forEach { r ->
            rs.put(JSONObject().put("table", r.table).put("summary", r.summary).put("count", r.count).put("at", r.at))
        }
        prefs.edit()
            .putString("stats_day", statsDay)
            .putLong("paid_sales", paidSales)
            .putInt("cnt_chodang", countChodang)
            .putInt("cnt_jjamppong", countJjamppong)
            .putInt("cnt_jeyuk", countJeyuk)
            .putString("menu_counts", mc.toString())
            .putString("recent_served", rs.toString())
            .apply()
    }

    private fun summarizeTickets(list: List<Ticket>): Pair<String, Int> {
        val merged = LinkedHashMap<String, Int>()
        list.forEach { t ->
            t.items.forEach { (k, q) ->
                if (q > 0 && forKitchen(k)) merged[k] = (merged[k] ?: 0) + q
            }
        }
        val count = merged.values.sum()
        if (merged.isEmpty()) return "" to 0
        val entries = merged.entries.toList()
        val head = entries.take(2).joinToString(" · ") { "${it.key} ${it.value}" }
        val summary = if (entries.size > 2) "$head 외 ${entries.size - 2}" else head
        return summary to count
    }

    private fun recordRecentServed(table: String, ticketsDone: List<Ticket>, now: Long) {
        ensureStatsDay(now)
        val (summary, count) = summarizeTickets(ticketsDone)
        if (summary.isBlank()) return
        recentServed.add(0, ServedRecord(table, summary, count, now))
        while (recentServed.size > MAX_RECENT_SERVED) recentServed.removeAt(recentServed.lastIndex)
        saveStats()
    }

    @Synchronized fun recentServedJson(now: Long = System.currentTimeMillis()): JSONArray {
        ensureStatsDay(now)
        val arr = JSONArray()
        recentServed.filter { todayStr(it.at) == statsDay }.take(6).forEach { r ->
            arr.put(JSONObject()
                .put("table", r.table)
                .put("summary", r.summary)
                .put("count", r.count)
                .put("at", r.at))
        }
        return arr
    }

    @Synchronized fun recordSale(amount: Long, now: Long = System.currentTimeMillis()) {
        if (amount <= 0L) return
        ensureStatsDay(now)
        paidSales += amount
        saveStats()
    }

    fun setActiveSales(amount: Long) {
        activeSales = amount.coerceAtLeast(0L)
    }

    @Synchronized fun statsJson(now: Long = System.currentTimeMillis()): JSONObject {
        ensureStatsDay(now)
        val total = paidSales + activeSales
        val topArr = JSONArray()
        menuCounts.entries
            .filter { it.value > 0 }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .forEach { (name, qty) ->
                topArr.put(JSONObject().put("name", name).put("qty", qty))
            }
        return JSONObject()
            .put("paidSales", paidSales)
            .put("activeSales", activeSales)
            .put("totalSales", total)
            .put("chodang", countChodang)
            .put("jjamppong", countJjamppong)
            .put("jeyuk", countJeyuk)
            .put("topMenus", topArr)
    }

    /** 주방 방송 연결: 짧은 이벤트 문구 하나씩 (예: "신규주문", "제육 2개 추가") */
    var announce: ((String) -> Unit)? = null
    /** 신규주문 메뉴 축약어 별도 전달 (각 직원 앱이 기기별 설정에 따라 합쳐 읽음) */
    var announceMenuPart: ((String) -> Unit)? = null
    /** 신규주문 시 메뉴 첫 글자 반복 읽기 여부 (구버전 호환용) */
    var announceMenu: () -> Boolean = { false }
    /** 메뉴 이름 → 방송할 축약어 */
    var menuShort: (String) -> String = { RemoteConfig.menuShort(it) }
    private fun ev(key: String) { RemoteConfig.phrase(key).takeIf { it.isNotBlank() }?.let { announce?.invoke(it) } }

    /** 묶음 조리 메뉴가 다른 테이블에서 이미 조리 대기 중이면 "제육 총 n개 입니다" 문구를 만든다 (n = KDS 묶음 조리 합계 = 전체 미조리 대기 합계) */
    private fun batchPhrases(table: String, added: Map<String, Int>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        added.forEach { (name, q) ->
            val b = BATCH.firstOrNull { name.contains(it) } ?: return@forEach
            val otherWaiting = tickets.filter { it.table != table && it.voided == 0L && it.served == 0L && it.cooked == 0L }
                .sumOf { t -> t.items.filterKeys { it.contains(b) }.values.sum() }
            val totalWaiting = tickets.filter { it.voided == 0L && it.served == 0L && it.cooked == 0L }
                .sumOf { t -> t.items.filterKeys { it.contains(b) }.values.sum() }
            if (otherWaiting > 0 && q > 0 && totalWaiting > 0) out[name] = RemoteConfig.batchPhrase(b, totalWaiting)
        }
        return out
    }
    private fun batchCheck(table: String, added: Map<String, Int>) {
        batchPhrases(table, added).values.forEach { announce?.invoke(it) }
    }
    /** 고유어 개수 ("하나", "두 개", "세 개" …) */
    private fun countWord(n: Int): String = when (n) {
        1 -> "하나"; 2 -> "두 개"; 3 -> "세 개"; 4 -> "네 개"; 5 -> "다섯 개"; 6 -> "여섯 개"
        7 -> "일곱 개"; 8 -> "여덟 개"; 9 -> "아홉 개"; 10 -> "열 개"; else -> "${n}개"
    }
    private fun setCountWord(n: Int): String = when (n) {
        1 -> "하나"; 2 -> "둘"; 3 -> "셋"; 4 -> "넷"; 5 -> "다섯"; 6 -> "여섯"
        7 -> "일곱"; 8 -> "여덟"; 9 -> "아홉"; 10 -> "열"; else -> "${n}개"
    }

    /**
     * 세트 묶음 읽기. 1번 세트 = 초당순두부+짬뽕순두부+제육불고기+세트할인, 2번 세트 = 열무비빔국수+짬뽕순두부+제육불고기+세트할인.
     * 세트할인 수량만큼만 묶고(1번 세트 먼저), 묶고 남은 메뉴는 그대로 돌려준다. 세트할인이 없으면 아무것도 묶지 않는다.
     * 예) 초당2 짬뽕1 제육1 세트할인1 → ["일번 세트 하나"], 남은 메뉴 = 초당1
     */
    private fun bundleSets(items: Map<String, Int>): Pair<List<String>, Map<String, Int>> {
        val n = items["세트할인"] ?: 0
        if (n <= 0) return emptyList<String>() to items
        val c = items["초당순두부"] ?: 0
        val y = items["열무비빔국수"] ?: 0
        var j = items["짬뽕순두부"] ?: 0
        var z = items["제육불고기"] ?: 0
        val s1 = minOf(n, c, j, z)
        j -= s1; z -= s1
        val s2 = minOf(n - s1, y, j, z)
        j -= s2; z -= s2
        if (s1 + s2 == 0) return emptyList<String>() to items
        val rest = LinkedHashMap(items)
        rest["초당순두부"] = c - s1
        rest["열무비빔국수"] = y - s2
        rest["짬뽕순두부"] = j
        rest["제육불고기"] = z
        val parts = mutableListOf<String>()
        if (s1 > 0) parts += "일번 세트 ${setCountWord(s1)}"
        if (s2 > 0) parts += "이번 세트 ${setCountWord(s2)}"
        return parts to rest
    }
    private fun spoken(m: Map<String, Int>) = m.filterKeys { forKitchen(it) }.entries.joinToString(", ") { "${it.key} ${it.value}개" }

    init { load() }

    // ---------------- 읽기 ----------------

    @Synchronized fun knownTable(t: String) = t in lastItems
    @Synchronized fun itemsOf(t: String): Map<String, Int> = lastItems[t] ?: emptyMap()

    /** 주방 화면용 JSON (서버 스레드에서 읽음) */
    fun json(memoLookup: ((String) -> List<String>)? = null): String = snapshot.let {
        val cfg = RemoteConfig.forKds()
        val root = JSONObject(it).put("now", System.currentTimeMillis()).put("cfg", cfg)
            .put("low", cfg.get("low")).put("extra", cfg.get("extra")).put("batch", cfg.get("batch"))
            .put("stats", statsJson())
        if (memoLookup != null) {
            val arr = root.optJSONArray("tickets")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val tObj = arr.optJSONObject(i) ?: continue
                    val lines = memoLookup(tObj.optString("table"))
                    if (lines.isNotEmpty()) tObj.put("memo", JSONArray(lines))
                }
            }
        }
        root.toString()
    }

    // ---------------- 홀 화면을 읽고 반영 ----------------

    /** 테이블에 주문이 처음 보였을 때 */
    @Synchronized fun newOrder(table: String, items: Map<String, Int>, now: Long) {
        ensureStatsDay(now)
        adjustDailyCounts(items, +1)
        tickets.removeAll { it.table == table && it.voided == 0L && !(it.prepaid && it.cooked == 0L) }
        lastItems[table] = items
        start[table] = now
        if (needsCooking(items)) {
            val ahead = pendingBowls(exceptTable = table)
            val nt = Ticket(nextId++, table, LinkedHashMap(items), "new", now)
            aheadAt[nt.id] = ahead
            tickets += nt
            ev("new")
            // "초당 두 개, 짬뽕 두 개, 제육 두 개 …" 다 읽은 뒤, 묶음 메뉴는 마지막에 "제육 총 n개 입니다"(기존 대기분 포함 합계)
            val batch = batchPhrases(table, items)
            // 세트할인이 있으면 "일번 세트 하나, 이번 세트 둘"처럼 세트로 묶어 읽고, 남는 메뉴만 따로 읽는다
            val (setParts, rest) = bundleSets(items)
            val chars = setParts + rest.filterKeys { forKitchen(it) }.entries.mapNotNull { (name, q) ->
                val ch = menuShort(name)
                if (ch.isEmpty() || q <= 0) null else "$ch ${countWord(q)}"
            }
            if (chars.isNotEmpty()) {
                val joined = chars.joinToString(", ")
                val menuCb = announceMenuPart
                if (menuCb != null) menuCb(joined)
                else if (announceMenu()) announce?.invoke(joined)
            }
            batch.values.forEach { announce?.invoke(it) }
        }
        save()
    }

    /**
     * 같은 테이블의 메뉴가 바뀌었을 때. 늘어난 메뉴가 있으면 true.
     * 메뉴를 못 읽은 경우(빈 목록)는 무시합니다.
     */
    @Synchronized fun update(table: String, items: Map<String, Int>, now: Long): Boolean {
        if (items.isEmpty()) return false
        val before = lastItems[table] ?: emptyMap()
        val added = LinkedHashMap<String, Int>()
        val removed = LinkedHashMap<String, Int>()
        (before.keys + items.keys).forEach { k ->
            val d = (items[k] ?: 0) - (before[k] ?: 0)
            if (d > 0) added[k] = d else if (d < 0) removed[k] = -d
        }
        lastItems[table] = items
        if (added.isEmpty() && removed.isEmpty()) return false
        ensureStatsDay(now)
        if (added.isNotEmpty()) adjustDailyCounts(added, +1)
        if (removed.isNotEmpty()) adjustDailyCounts(removed, -1)

        // 추가 주문 → "추가주문, 5번 테이블, 짬뽕순두부 1개" (조리할 메뉴만 읽음)
        if (needsCooking(added)) {
            val items = added.filterKeys { forKitchen(it) }.entries.joinToString(", ") { "${menuShort(it.key).ifBlank { it.key }} ${countWord(it.value)}" }
            val f = RemoteConfig.phrase("add").ifBlank { "추가주문, {table}번 테이블, {items}" }
            announce?.invoke(f.replace("{table}", table).replace("{items}", items))
        }
        // 조리할 메뉴가 빠졌으면 → "메뉴변경 발생"
        if (needsCooking(removed)) ev("change")
        val live = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L }
        val open = live.lastOrNull { it.cooked == 0L }
        val willMakeChangeCard = open == null && needsCooking(added) && needsCooking(removed)
        // 빠진 메뉴: 조리 전 티켓 먼저, 없으면 조리완료 티켓에서 빼고 취소선으로 남깁니다.
        removed.forEach { (k, q) ->
            var left = q
            (live.filter { it.cooked == 0L }.reversed() + live.filter { it.cooked > 0L }.reversed()).forEach { t ->
                if (left == 0) return@forEach
                val have = t.items[k] ?: 0
                if (have <= 0) return@forEach
                val take = minOf(have, left)
                if (have - take > 0) t.items[k] = have - take else t.items.remove(k)
                // 추가분에서 먼저(최근 것부터) 뺍니다.
                var fromAdds = take
                t.adds.asReversed().filter { it.name == k }.forEach { a ->
                    val d = minOf(a.qty, fromAdds); a.qty -= d; fromAdds -= d
                }
                t.adds.removeAll { it.qty <= 0 }
                if (!willMakeChangeCard || t.cooked == 0L) {
                    t.cancelled[k] = (t.cancelled[k] ?: 0) + take
                    t.cancelAt = now
                }
                left -= take
            }
        }
        if (added.isNotEmpty()) {
            if (open != null) added.forEach { (k, q) ->
                open.items[k] = (open.items[k] ?: 0) + q
                open.adds += Add(k, q, now)
            }
            else if (needsCooking(added)) {
                val kind = if (needsCooking(removed)) "change" else "add"
                tickets += Ticket(nextId++, table, added, kind, now).also { t ->
                    added.forEach { (k, q) -> t.adds += Add(k, q, now) }
                    if (kind == "change") { t.cancelled.putAll(removed); t.cancelAt = now }
                }
            }
        }
        if (needsCooking(added)) batchCheck(table, added)
        // 미서빙 티켓에 조리할 메뉴가 하나도 안 남으면 → 전체 취소로 보여 줌 (조리완료 후 서빙 전 포함)
        tickets.filter { it.voided == 0L && it.served == 0L && !needsCooking(it.items) }.forEach {
            if (it.cancelled.isNotEmpty()) it.voided = now
        }
        tickets.removeAll { it.voided == 0L && it.cooked == 0L && !needsCooking(it.items) && it.cancelled.isEmpty() }
        save()
        return added.isNotEmpty()
    }

    private val unserved = mutableSetOf<String>()

    /** 주문 전체 취소: 카드에 '주문 취소'를 잠깐 띄운 뒤 expire() 가 지움 */
    @Synchronized fun voidTable(table: String, now: Long) {
        ensureStatsDay(now)
        lastItems[table]?.let { adjustDailyCounts(it, -1) }
        if (tickets.any { it.table == table && it.voided == 0L }) ev("void")
        tickets.filter { it.table == table && it.voided == 0L }.forEach { it.voided = now }
        lastItems.remove(table); start.remove(table); unserved.remove(table)
        save()
    }

    /** 결제로 테이블이 비었을 때(forget=true), 또는 홀에서 서빙완료 했을 때 → 조용히 삭제 */
    @Synchronized fun clearTable(table: String, forget: Boolean, keepPending: Boolean = false) {
        // keepPending(선결제): 아직 조리 안 한 주문표는 지우지 않고 '선결제' 로 표시만 해 둠 (조리완료하면 expire 가 정리)
        val changed = if (keepPending) {
            var c = tickets.removeAll { it.table == table && it.voided == 0L && !(it.cooked == 0L && needsCooking(it.items)) }
            tickets.filter { it.table == table && it.voided == 0L }.forEach { it.prepaid = true; c = true }
            c
        } else {
            val directDone = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L && it.cooked > 0L }
            if (directDone.isNotEmpty()) recordRecentServed(table, directDone, System.currentTimeMillis())
            tickets.removeAll { it.table == table && it.voided == 0L }
        }
        if (forget) { lastItems.remove(table); start.remove(table); unserved.remove(table) }
        if (changed || forget) save()
    }

    /** 조리완료됐는데 아직 서빙 안 된 테이블이면 조리완료 시각(가장 이른 것), 아니면 0 (수동 해제 시 재자동완료 방지) */
    @Synchronized fun cookedWaiting(table: String): Long {
        if (table in unserved) return 0L
        val mine = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L }
        if (mine.isEmpty() || mine.any { it.cooked == 0L }) return 0L
        return mine.minOf { it.cooked }
    }

    /** 홀 서빙완료: 그 테이블 주문표를 주방 화면에서 숨깁니다. */
    @Synchronized fun serve(table: String, now: Long) {
        unserved.remove(table)
        val target = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L }
        target.forEach { it.served = now }
        if (target.isNotEmpty()) recordRecentServed(table, target, now)
        save()
    }

    /** 서빙완료 해제(잘못 누름): 가장 최근 숨긴 주문표만 되살립니다. */
    @Synchronized fun unserve(table: String) {
        unserved += table
        val restored = tickets.filter { it.table == table && it.served > 0L && it.voided == 0L }
            .maxByOrNull { it.served }
        if (restored != null) {
            restored.served = 0L
            val idx = recentServed.indexOfFirst { it.table == table }
            if (idx >= 0) {
                recentServed.removeAt(idx)
                saveStats()
            }
        }
        save()
    }

    /** 테이블 이동: 주문표를 새 테이블로 옮깁니다. */
    @Synchronized fun move(from: String, to: String) {
        val active = tickets.filter { it.table == from && it.voided == 0L }
        if (active.isNotEmpty()) ev("move")
        active.forEach { it.table = to; it.movedFrom = from }
        if (unserved.remove(from)) unserved += to
        lastItems.remove(from)?.let { lastItems[to] = it }
        start.remove(from)?.let { start[to] = it }
        save()
    }

    /** 오래된 취소·전날 잔류 티켓 정리 (주기적으로 호출) */
    @Synchronized fun expire(now: Long) {
        val today = todayStr(now)
        var changed = tickets.removeAll { it.voided > 0L && now - it.voided > CANCEL_SHOW }
        if (tickets.removeAll { (now - it.created > 12 * 3600_000L) || todayStr(it.created) != today }) changed = true
        // 선결제 주문표는 조리완료되면 (홀에는 이미 빈 테이블이라) 잠시 뒤 정리
        if (tickets.removeAll { it.prepaid && it.cooked > 0L && now - it.cooked > PREPAID_DONE_KEEP }) changed = true
        tickets.forEach { t ->
            if (t.cancelled.isNotEmpty() && now - t.cancelAt > CANCEL_SHOW) { t.cancelled.clear(); changed = true }
        }
        // 취소 표시가 끝났는데 조리할 메뉴가 하나도 안 남은 주문표(조리완료 포함)는 지웁니다.
        if (tickets.removeAll { it.voided == 0L && it.cancelled.isEmpty() && !needsCooking(it.items) }) changed = true
        val staleTables = start.entries.filter { (_, v) -> now - v > 12 * 3600_000L || todayStr(v) != today }.map { it.key }
        if (staleTables.isNotEmpty()) {
            staleTables.forEach { t -> start.remove(t); lastItems.remove(t); unserved.remove(t) }
            changed = true
        }
        if (changed) save()
    }

    // ---------------- 주방에서 누름 ----------------

    data class CookVoiceResult(
        val ok: Boolean,
        val table: String,
        val cookedItems: Map<String, Int>,
        val remainingItems: Map<String, Int>,
        val error: String = ""
    )

    private fun menuMatchesAny(itemName: String, targets: List<String>): Boolean {
        val normItem = itemName.replace(" ", "")
        return targets.any { t ->
            val nt = t.replace(" ", "")
            nt.isNotEmpty() && (normItem.contains(nt) || nt.contains(normItem))
        }
    }

    /**
     * 주방 직원 음성 조리완료 처리.
     * - mode = "all": 해당 테이블의 미완료 티켓 전체 조리완료
     * - mode = "exclude": menus에 해당하는 메뉴만 남기고 나머지 전부 조리완료 (티켓 자동 분할)
     * - mode = "only": menus에 해당하는 메뉴만 조리완료하고 나머지는 유지 (티켓 자동 분할)
     */
    @Synchronized fun cookByVoice(table: String, mode: String, menus: List<String>, now: Long): CookVoiceResult {
        val open = tickets.filter { it.table == table && it.cooked == 0L && it.voided == 0L && it.served == 0L }
        if (open.isEmpty()) {
            return CookVoiceResult(false, table, emptyMap(), emptyMap(), "조리 대기 중인 주문이 없습니다.")
        }
        val totalCooked = LinkedHashMap<String, Int>()
        val totalRemaining = LinkedHashMap<String, Int>()

        if (mode == "all" || menus.isEmpty()) {
            unserved.remove(table)
            open.forEach { t ->
                t.cooked = now
                sampleCooked(t, now)
                t.items.forEach { (k, v) -> if (forKitchen(k)) totalCooked[k] = (totalCooked[k] ?: 0) + v }
            }
            save()
            return CookVoiceResult(true, table, totalCooked, emptyMap())
        }

        val toAdd = mutableListOf<Ticket>()
        open.forEach { t ->
            val doneMap = LinkedHashMap<String, Int>()
            val keepMap = LinkedHashMap<String, Int>()
            t.items.forEach { (k, v) ->
                val matched = menuMatchesAny(k, menus)
                val isCooked = if (mode == "exclude") !matched else matched
                if (isCooked) doneMap[k] = v else keepMap[k] = v
            }
            if (doneMap.isEmpty()) {
                keepMap.forEach { (k, v) -> if (forKitchen(k)) totalRemaining[k] = (totalRemaining[k] ?: 0) + v }
                return@forEach
            }
            doneMap.forEach { (k, v) -> if (forKitchen(k)) totalCooked[k] = (totalCooked[k] ?: 0) + v }
            keepMap.forEach { (k, v) -> if (forKitchen(k)) totalRemaining[k] = (totalRemaining[k] ?: 0) + v }

            if (keepMap.isEmpty() || !needsCooking(keepMap)) {
                unserved.remove(table)
                t.cooked = now
            } else {
                // 완료된 메뉴는 별도 cooked 티켓으로 분리하고, 남은 메뉴는 원래 미완료 티켓에 유지
                toAdd += Ticket(
                    id = nextId++,
                    table = t.table,
                    items = doneMap,
                    kind = t.kind,
                    created = t.created,
                    cooked = now,
                    movedFrom = t.movedFrom
                )
                t.items.clear()
                t.items.putAll(keepMap)
                t.adds.removeAll { it.name !in keepMap }
            }
        }
        if (totalCooked.isEmpty()) {
            val msg = if (mode == "exclude") "제외한 메뉴 외에 완료할 메뉴가 없습니다." else "해당 메뉴를 주문에서 찾지 못했습니다."
            return CookVoiceResult(false, table, emptyMap(), totalRemaining, msg)
        }
        tickets.addAll(toAdd)
        save()
        return CookVoiceResult(true, table, totalCooked, totalRemaining)
    }

    @Synchronized fun cook(id: Long, now: Long): String? {
        val t = tickets.firstOrNull { it.id == id && it.cooked == 0L && it.voided == 0L } ?: return null
        unserved.remove(t.table)
        t.cooked = now
        sampleCooked(t, now)
        save()
        return t.table
    }

    // ---------------- 태블릿 메뉴판용 (읽기만) ----------------

    /** 아직 조리 전인 그릇 수 (조리 필요 메뉴만, 취소·서빙완료 제외). cutoff 이전에 생긴 티켓만, exceptTable 은 빼고 셈 */
    @Synchronized fun pendingBowls(cutoff: Long = Long.MAX_VALUE, exceptTable: String? = null): Int =
        tickets.filter { it.cooked == 0L && it.voided == 0L && it.served == 0L && it.created <= cutoff && it.table != exceptTable }
            .sumOf { t -> t.items.entries.filter { forKitchen(it.key) }.sumOf { it.value } }

    /** 이 테이블에 조리 전인 조리 필요 메뉴가 남아 있는지 */
    /** 칸의 지금 메뉴: 취소 뺀 주문들을 메뉴 이름별로 합침 (화면 표시용, 세트할인 줄 제외) */
    @Synchronized fun menuOf(table: String): List<Pair<String, Int>> {
        val sum = LinkedHashMap<String, Int>()
        tickets.filter { it.table == table && it.voided == 0L }.forEach { t ->
            t.items.forEach { (n, q) -> if (q > 0 && !n.startsWith("세트할인")) sum[n] = (sum[n] ?: 0) + q }
        }
        return sum.map { it.key to it.value }
    }

    /** 칸의 가장 오래된 주문이 들어온 뒤 경과 분 (주문 없으면 -1). 포스 화면 색(5·10분) 기준용 */
    @Synchronized fun orderAgeMin(table: String, now: Long): Int {
        val first = tickets.filter { it.table == table && it.voided == 0L }.minOfOrNull { it.created } ?: return -1
        return ((now - first) / 60_000L).toInt().coerceAtLeast(0)
    }

    @Synchronized fun hasUncooked(table: String): Boolean =
        tickets.any { it.table == table && it.cooked == 0L && it.voided == 0L && it.served == 0L && needsCooking(it.items) }

    /** 혼잡도 계산용: 최초 주문 또는 가장 최근 추가 주문 시각 */
    @Synchronized fun lastActivityAt(table: String): Long =
        tickets.filter { it.table == table && it.voided == 0L }
            .maxOfOrNull { t -> maxOf(t.created, t.adds.maxOfOrNull { a -> a.at } ?: 0L) } ?: 0L

    @Synchronized fun undo(id: Long) {
        val t = tickets.firstOrNull { it.id == id && it.cooked > 0L } ?: return
        val parent = tickets.firstOrNull {
            it.id != t.id && it.table == t.table && it.voided == 0L && it.served == 0L && it.cooked == 0L && it.created == t.created
        }
        if (parent != null) {
            t.items.forEach { (k, q) -> parent.items[k] = (parent.items[k] ?: 0) + q }
            t.adds.forEach { a -> parent.adds += a }
            tickets.remove(t)
        } else {
            t.cooked = 0L
        }
        save()
    }

    // ---------------- 저장 ----------------

    private fun pairs(m: Map<String, Int>) = JSONArray().apply { m.forEach { (k, q) -> put(JSONArray().put(k).put(q)) } }
    private fun unpairs(a: JSONArray?) = LinkedHashMap<String, Int>().apply {
        if (a != null) for (j in 0 until a.length()) put(a.getJSONArray(j).getString(0), a.getJSONArray(j).getInt(1))
    }

    private fun save() {
        val arr = JSONArray()
        tickets.forEach { t ->
            arr.put(JSONObject().put("id", t.id).put("table", t.table).put("kind", t.kind)
                .put("add", t.kind != "new").put("created", t.created).put("cooked", t.cooked)
                .put("items", pairs(t.items)).put("cancelled", pairs(t.cancelled))
                .put("cancelAt", t.cancelAt).put("voided", t.voided).put("served", t.served).put("movedFrom", t.movedFrom).put("prepaid", t.prepaid)
                .put("adds", JSONArray().apply { t.adds.forEach { a -> put(JSONArray().put(a.name).put(a.qty).put(a.at)) } }))
        }
        val last = JSONObject()
        lastItems.forEach { (t, m) -> last.put(t, JSONObject(m as Map<*, *>)) }
        val st = JSONObject(); start.forEach { (t, v) -> st.put(t, v) }
        snapshot = JSONObject().put("tickets", arr)
            .put("low", JSONArray(LOW)).put("extra", JSONArray(EXTRA)).put("batch", JSONArray(BATCH)).toString()
        prefs.edit().putString("tickets", arr.toString()).putString("last", last.toString()).putString("start", st.toString())
            .putLong("nextId", nextId).apply()
    }

    private fun load() {
        nextId = maxOf(nextId, prefs.getLong("nextId", 0L))
        statsDay = prefs.getString("stats_day", "").orEmpty()
        paidSales = prefs.getLong("paid_sales", 0L)
        countChodang = prefs.getInt("cnt_chodang", 0)
        countJjamppong = prefs.getInt("cnt_jjamppong", 0)
        countJeyuk = prefs.getInt("cnt_jeyuk", 0)
        menuCounts.clear()
        if (prefs.contains("menu_counts")) {
            runCatching {
                val mc = JSONObject(prefs.getString("menu_counts", "{}") ?: "{}")
                mc.keys().forEach { k ->
                    val v = mc.optInt(k, 0)
                    if (v > 0) menuCounts[k] = v
                }
            }
        } else {
            if (countChodang > 0) menuCounts["초당순두부"] = countChodang
            if (countJjamppong > 0) menuCounts["짬뽕순두부"] = countJjamppong
            if (countJeyuk > 0) menuCounts["제육불고기"] = countJeyuk
        }
        val now = System.currentTimeMillis()
        ensureStatsDay(now)
        recentServed.clear()
        runCatching {
            val rs = JSONArray(prefs.getString("recent_served", "[]") ?: "[]")
            for (i in 0 until rs.length()) {
                val o = rs.getJSONObject(i)
                val at = o.optLong("at", 0L)
                if (at > 0L && todayStr(at) == statsDay && recentServed.size < MAX_RECENT_SERVED) {
                    val tbl = o.optString("table").trim()
                    val sum = o.optString("summary").trim()
                    if (tbl.isNotEmpty() && sum.isNotEmpty()) {
                        recentServed += ServedRecord(tbl, sum, o.optInt("count", 0), at)
                    }
                }
            }
        }
        runCatching {
            val arr = JSONArray(prefs.getString("tickets", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val created = o.getLong("created")
                if (now - created > 12 * 3600_000L || todayStr(created) != statsDay) continue
                val kind = o.optString("kind", if (o.optBoolean("add")) "add" else "new")
                tickets += Ticket(o.getLong("id"), o.getString("table"), unpairs(o.getJSONArray("items")), kind,
                    created, o.optLong("cooked"), unpairs(o.optJSONArray("cancelled")),
                    o.optLong("cancelAt"), o.optLong("voided"), o.optString("movedFrom", "")).also { t ->
                    t.served = o.optLong("served")
                    t.prepaid = o.optBoolean("prepaid", false)
                    o.optJSONArray("adds")?.let { a -> for (j in 0 until a.length()) a.getJSONArray(j).let { x -> t.adds += Add(x.getString(0), x.getInt(1), x.getLong(2)) } }
                }
            }
            val st = JSONObject(prefs.getString("start", "{}"))
            st.keys().forEach { k ->
                val v = st.getLong(k)
                if (now - v <= 12 * 3600_000L && todayStr(v) == statsDay) start[k] = v
            }
            val last = JSONObject(prefs.getString("last", "{}"))
            last.keys().forEach { t ->
                if (t in start || tickets.any { it.table == t }) {
                    val m = last.getJSONObject(t)
                    lastItems[t] = m.keys().asSequence().associateWith { m.getInt(it) }
                }
            }
        }
        save()
    }
}

package com.chodang.unified.pos

import android.content.Context
import com.chodang.unified.core.MenuCatalogStore
import com.chodang.unified.core.PosLedgerDb
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 주방 주문표(KDS 티켓) 엔진.
 * 동적 메뉴 카탈로그(MenuCatalogStore)를 기준으로 조리 대상/간편/묶음 메뉴를 구분하며,
 * 상태를 단일 SQLite(PosLedgerDb)에 저장하고 변경 시 즉시 SSE 푸시 콜백을 호출합니다.
 */
class KitchenEngine(context: Context) {
    companion object {
        private const val PREPAID_DONE_KEEP = 3 * 60_000L
        const val CANCEL_SHOW = 90_000L
        private const val MAX_RECENT_SERVED = 8
    }

    data class Add(val name: String, var qty: Int, val at: Long)
    data class ServedRecord(val table: String, val summary: String, val count: Int, val at: Long)

    data class Ticket(
        val id: Long,
        var table: String,
        val items: LinkedHashMap<String, Int>,
        val kind: String,
        val created: Long,
        var cooked: Long = 0L,
        val cancelled: LinkedHashMap<String, Int> = LinkedHashMap(),
        var cancelAt: Long = 0L,
        var voided: Long = 0L,
        var movedFrom: String = "",
        val adds: MutableList<Add> = mutableListOf(),
        var served: Long = 0L,
        var prepaid: Boolean = false
    )

    private val app = context.applicationContext
    private val db = PosLedgerDb.get(app)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private val tickets = mutableListOf<Ticket>()
    private val aheadAt = HashMap<Long, Int>()
    private val lastItems = mutableMapOf<String, Map<String, Int>>()
    private val start = mutableMapOf<String, Long>()
    private var nextId = System.currentTimeMillis()

    @Volatile
    private var snapshot: String = """{"tickets":[]}"""

    private var statsDay = ""
    private var paidSales = 0L

    @Volatile
    private var activeSales = 0L
    private val menuCounts = LinkedHashMap<String, Int>()
    private val recentServed = mutableListOf<ServedRecord>()

    var onCookSample: ((Double, Int) -> Unit)? = null
    var onChanged: (() -> Unit)? = null
    var announce: ((String) -> Unit)? = null
    var announceMenuPart: ((String) -> Unit)? = null

    init {
        load()
    }

    private fun extraList() = MenuCatalogStore.current(app).extraNames
    private fun lowList() = MenuCatalogStore.current(app).lowNames
    private fun batchList() = MenuCatalogStore.current(app).batchNames

    fun forKitchen(name: String): Boolean = extraList().none { name.contains(it) }
    private fun needsCooking(m: Map<String, Int>): Boolean = m.keys.any { forKitchen(it) }
    private fun todayStr(now: Long): String = dayFmt.format(Date(now))

    private fun ensureStatsDay(now: Long) {
        val d = todayStr(now)
        if (statsDay == d) return
        statsDay = d
        paidSales = 0L
        menuCounts.clear()
        recentServed.clear()
    }

    private fun countWord(n: Int): String = when (n) {
        1 -> "하나"
        2 -> "두 개"
        3 -> "세 개"
        4 -> "네 개"
        5 -> "다섯 개"
        6 -> "여섯 개"
        else -> "${n}개"
    }

    private fun menuShort(name: String): String {
        val spec = MenuCatalogStore.current(app).items.firstOrNull {
            name.contains(it.name) || it.aliases.any { a -> name.contains(a) }
        }
        return spec?.aliases?.firstOrNull() ?: name.take(2)
    }

    private fun adjustDailyCounts(items: Map<String, Int>, sign: Int) {
        items.forEach { (name, qty) ->
            val clean = name.trim()
            if (clean.isNotEmpty() && forKitchen(clean)) {
                val next = (menuCounts[clean] ?: 0) + qty * sign
                if (next > 0) menuCounts[clean] = next else menuCounts.remove(clean)
            }
        }
    }

    private fun sampleCooked(t: Ticket, now: Long) {
        val ahead = aheadAt.remove(t.id) ?: return
        if (t.kind != "new" || t.adds.isNotEmpty() || t.prepaid) return
        val own = t.items.entries.filter { forKitchen(it.key) }.sumOf { it.value }
        if (own <= 0) return
        val ms = now - t.created
        if (ms <= 0L || ms > 90 * 60_000L) return
        onCookSample?.invoke(ms / 60_000.0, ahead + own)
    }

    @Synchronized
    fun knownTable(t: String) = t in lastItems

    @Synchronized
    fun itemsOf(t: String): Map<String, Int> = lastItems[t] ?: emptyMap()

    @Synchronized
    fun pendingBowls(exceptTable: String = ""): Int {
        val waiting = tickets.filter {
            it.voided == 0L && it.served == 0L && it.cooked == 0L &&
                (exceptTable.isEmpty() || it.table != exceptTable)
        }
        return waiting.sumOf { t ->
            t.items.entries.filter { forKitchen(it.key) }.sumOf { it.value }
        }
    }

    @Synchronized
    fun newOrder(table: String, items: Map<String, Int>, now: Long) {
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
            announce?.invoke("신규주문")
            val chars = items.filterKeys { forKitchen(it) }.entries.mapNotNull { (name, q) ->
                val ch = menuShort(name)
                if (ch.isEmpty() || q <= 0) null else "$ch ${countWord(q)}"
            }
            if (chars.isNotEmpty()) {
                announceMenuPart?.invoke(chars.joinToString(", "))
            }
            batchList().forEach { b ->
                val addedQty = items.filterKeys { it.contains(b) }.values.sum()
                if (addedQty > 0) {
                    val totalWait = tickets.filter { it.voided == 0L && it.served == 0L && it.cooked == 0L }
                        .sumOf { t -> t.items.filterKeys { it.contains(b) }.values.sum() }
                    val otherWait = totalWait - addedQty
                    if (otherWait > 0) announce?.invoke("$b 총 ${totalWait}개 입니다")
                }
            }
        }
        save()
    }

    @Synchronized
    fun update(table: String, items: Map<String, Int>, now: Long): Boolean {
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

        if (needsCooking(added)) {
            val itemText = added.filterKeys { forKitchen(it) }.entries
                .joinToString(", ") { "${it.key} ${countWord(it.value)}" }
            announce?.invoke("추가주문, ${table}번 테이블, $itemText")
        }
        if (needsCooking(removed)) {
            announce?.invoke("메뉴변경 발생")
        }

        val live = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L }
        val open = live.lastOrNull { it.cooked == 0L }
        val willMakeChangeCard = open == null && needsCooking(added) && needsCooking(removed)

        removed.forEach { (k, q) ->
            var left = q
            (live.filter { it.cooked == 0L }.reversed() + live.filter { it.cooked > 0L }.reversed()).forEach { t ->
                if (left == 0) return@forEach
                val have = t.items[k] ?: 0
                if (have <= 0) return@forEach
                val take = minOf(have, left)
                if (have - take > 0) t.items[k] = have - take else t.items.remove(k)
                var fromAdds = take
                t.adds.asReversed().filter { it.name == k }.forEach { a ->
                    val d = minOf(a.qty, fromAdds)
                    a.qty -= d
                    fromAdds -= d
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
            if (open != null) {
                added.forEach { (k, q) ->
                    open.items[k] = (open.items[k] ?: 0) + q
                    open.adds += Add(k, q, now)
                }
            } else if (needsCooking(added)) {
                val kind = if (needsCooking(removed)) "change" else "add"
                tickets += Ticket(nextId++, table, added, kind, now).also { t ->
                    added.forEach { (k, q) -> t.adds += Add(k, q, now) }
                    if (kind == "change") {
                        t.cancelled.putAll(removed)
                        t.cancelAt = now
                    }
                }
            }
        }
        save()
        return needsCooking(added)
    }

    @Synchronized
    fun move(from: String, to: String) {
        val items = lastItems.remove(from) ?: return
        lastItems[to] = items
        start.remove(from)?.let { start[to] = it }
        tickets.filter { it.table == from }.forEach { t ->
            if (t.movedFrom.isEmpty()) t.movedFrom = from
            t.table = to
        }
        save()
    }

    @Synchronized
    fun voidTable(table: String, now: Long) {
        lastItems.remove(table)
        start.remove(table)
        val live = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L }
        if (live.any { it.cooked == 0L && needsCooking(it.items) }) {
            announce?.invoke("${table}번 테이블 주문 취소")
        }
        live.forEach { t ->
            if (t.cooked == 0L) t.voided = now else tickets.remove(t)
        }
        save()
    }

    @Synchronized
    fun clearTable(table: String, now: Long = System.currentTimeMillis(), prepaid: Boolean = false) {
        lastItems.remove(table)
        start.remove(table)
        val remaining = mutableListOf<Ticket>()
        tickets.forEach { t ->
            if (t.table == table && prepaid && t.cooked == 0L && t.voided == 0L) {
                t.prepaid = true
                remaining += t
            } else if (t.table != table) {
                remaining += t
            }
        }
        tickets.clear()
        tickets.addAll(remaining)
        save()
    }

    @Synchronized
    fun markServed(table: String, now: Long) {
        val list = tickets.filter { it.table == table && it.voided == 0L && it.served == 0L }
        if (list.isEmpty()) return
        list.forEach {
            if (it.cooked == 0L) sampleCooked(it, now)
            it.served = now
        }
        recordRecentServed(table, list, now)
        save()
    }

    @Synchronized
    fun unmarkServed(table: String) {
        val list = tickets.filter { it.table == table && it.served > 0L }
        if (list.isEmpty()) return
        list.forEach { it.served = 0L }
        save()
    }

    @Synchronized
    fun cook(id: Long, now: Long = System.currentTimeMillis()): String? {
        val t = tickets.firstOrNull { it.id == id } ?: return null
        if (t.cooked == 0L) {
            sampleCooked(t, now)
            t.cooked = now
            save()
            return t.table
        }
        return null
    }

    @Synchronized
    fun partialCook(id: Long, itemName: String, qty: Int, now: Long = System.currentTimeMillis()): Boolean {
        if (qty <= 0) return false
        val t = tickets.firstOrNull { it.id == id && it.cooked == 0L && it.voided == 0L } ?: return false
        val have = t.items[itemName] ?: return false
        val take = minOf(have, qty)
        if (have - take > 0) t.items[itemName] = have - take else t.items.remove(itemName)
        var left = take
        t.adds.asReversed().filter { it.name == itemName }.forEach { a ->
            val d = minOf(a.qty, left)
            a.qty -= d
            left -= d
        }
        t.adds.removeAll { it.qty <= 0 }
        val doneItems = LinkedHashMap<String, Int>().apply { put(itemName, take) }
        val doneTicket = Ticket(nextId++, t.table, doneItems, "part", t.created, cooked = now, prepaid = t.prepaid)
        tickets += doneTicket
        if (!needsCooking(t.items)) t.cooked = now
        save()
        return true
    }

    @Synchronized
    fun undo(id: Long) {
        val t = tickets.firstOrNull { it.id == id } ?: return
        t.cooked = 0L
        save()
    }

    @Synchronized
    fun recordSale(amount: Long, now: Long = System.currentTimeMillis()) {
        if (amount <= 0L) return
        ensureStatsDay(now)
        paidSales += amount
        save()
    }

    fun setActiveSales(amount: Long) {
        activeSales = amount.coerceAtLeast(0L)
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
    }

    @Synchronized
    fun statsJson(now: Long = System.currentTimeMillis()): JSONObject {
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
            .put("topMenus", topArr)
    }

    @Synchronized
    fun recentServedJson(now: Long = System.currentTimeMillis()): JSONArray {
        ensureStatsDay(now)
        val arr = JSONArray()
        recentServed.filter { todayStr(it.at) == statsDay }.take(6).forEach { r ->
            arr.put(
                JSONObject()
                    .put("table", r.table)
                    .put("summary", r.summary)
                    .put("count", r.count)
                    .put("at", r.at)
            )
        }
        return arr
    }

    @Synchronized
    fun prune(now: Long = System.currentTimeMillis()) {
        val before = tickets.size
        tickets.removeAll { t ->
            (t.voided > 0L && now - t.voided > CANCEL_SHOW) ||
                (t.prepaid && t.cooked > 0L && now - t.cooked > PREPAID_DONE_KEEP) ||
                (t.served > 0L && now - t.served > 15 * 60_000L)
        }
        if (tickets.size != before) save()
    }

    fun json(memoLookup: ((String) -> List<String>)? = null): String {
        val root = JSONObject(snapshot)
            .put("now", System.currentTimeMillis())
            .put("extra", JSONArray(extraList()))
            .put("low", JSONArray(lowList()))
            .put("batch", JSONArray(batchList()))
            .put("stats", statsJson())
            .put("recentServed", recentServedJson())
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
        return root.toString()
    }

    @Synchronized
    private fun rebuildSnapshot() {
        val arr = JSONArray()
        tickets.filter { it.served == 0L }.forEach { t ->
            val itemsObj = JSONObject()
            t.items.forEach { (k, v) -> itemsObj.put(k, v) }
            val cancelObj = JSONObject()
            t.cancelled.forEach { (k, v) -> cancelObj.put(k, v) }
            val addsArr = JSONArray()
            t.adds.forEach { a ->
                addsArr.put(JSONObject().put("name", a.name).put("qty", a.qty).put("at", a.at))
            }
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("table", t.table)
                    .put("kind", t.kind)
                    .put("items", itemsObj)
                    .put("adds", addsArr)
                    .put("cancelled", cancelObj)
                    .put("created", t.created)
                    .put("tableStart", start[t.table] ?: t.created)
                    .put("cooked", t.cooked)
                    .put("voided", t.voided)
                    .put("cancelAt", t.cancelAt)
                    .put("prepaid", t.prepaid)
                    .put("movedFrom", t.movedFrom)
            )
        }
        snapshot = JSONObject().put("tickets", arr).toString()
    }

    @Synchronized
    private fun save() {
        rebuildSnapshot()
        val state = JSONObject()
            .put("statsDay", statsDay)
            .put("paidSales", paidSales)
            .put("nextId", nextId)
            .put("tickets", JSONObject(snapshot).optJSONArray("tickets"))
            .put("menuCounts", JSONObject().also { m -> menuCounts.forEach { (k, v) -> m.put(k, v) } })
        db.putKv(PosLedgerDb.KV_KITCHEN_STATE, state.toString())
        runCatching { onChanged?.invoke() }
    }

    @Synchronized
    private fun load() {
        val raw = db.getKv(PosLedgerDb.KV_KITCHEN_STATE)
        if (raw.isBlank()) {
            rebuildSnapshot()
            return
        }
        runCatching {
            val o = JSONObject(raw)
            statsDay = o.optString("statsDay", "")
            paidSales = o.optLong("paidSales", 0L)
            nextId = maxOf(nextId, o.optLong("nextId", nextId))
            o.optJSONObject("menuCounts")?.let { mc ->
                mc.keys().forEach { k -> menuCounts[k] = mc.optInt(k, 0) }
            }
            o.optJSONArray("tickets")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val to = arr.optJSONObject(i) ?: continue
                    val items = LinkedHashMap<String, Int>()
                    to.optJSONObject("items")?.let { io -> io.keys().forEach { k -> items[k] = io.optInt(k, 0) } }
                    val cancel = LinkedHashMap<String, Int>()
                    to.optJSONObject("cancelled")?.let { co -> co.keys().forEach { k -> cancel[k] = co.optInt(k, 0) } }
                    val adds = mutableListOf<Add>()
                    to.optJSONArray("adds")?.let { aa ->
                        for (j in 0 until aa.length()) {
                            val ao = aa.optJSONObject(j) ?: continue
                            adds += Add(ao.optString("name"), ao.optInt("qty", 1), ao.optLong("at", 0L))
                        }
                    }
                    val table = to.optString("table")
                    tickets += Ticket(
                        id = to.optLong("id", nextId++),
                        table = table,
                        items = items,
                        kind = to.optString("kind", "new"),
                        created = to.optLong("created", System.currentTimeMillis()),
                        cooked = to.optLong("cooked", 0L),
                        cancelled = cancel,
                        cancelAt = to.optLong("cancelAt", 0L),
                        voided = to.optLong("voided", 0L),
                        movedFrom = to.optString("movedFrom", ""),
                        adds = adds,
                        prepaid = to.optBoolean("prepaid", false)
                    )
                    lastItems[table] = items.toMap()
                    start[table] = to.optLong("tableStart", to.optLong("created", System.currentTimeMillis()))
                }
            }
        }
        rebuildSnapshot()
    }
}

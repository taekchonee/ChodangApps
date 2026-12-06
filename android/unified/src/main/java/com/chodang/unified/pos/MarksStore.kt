package com.chodang.unified.pos

import android.content.Context
import com.chodang.unified.core.PosLedgerDb
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 테이블별 서빙완료/선결제/우선순번/메모 상태를 단일 SQLite(PosLedgerDb)에 보관합니다.
 */
class MarksStore(context: Context) {
    private val db = PosLedgerDb.get(context)
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private var workDay = ""
    private val marked = linkedSetOf<String>()
    private val prepaid = linkedSetOf<String>()
    private val orderSinceMap = LinkedHashMap<String, Long>()
    private val amountMap = LinkedHashMap<String, Long>()
    private val priorityMap = LinkedHashMap<String, Long>()

    init {
        loadFromDb()
    }

    private fun todayStr(now: Long) = dayFmt.format(Date(now))

    @Synchronized
    private fun loadFromDb() {
        val raw = db.getKv(PosLedgerDb.KV_SERVE_MARKS)
        if (raw.isBlank()) return
        runCatching {
            val o = JSONObject(raw)
            workDay = o.optString("workDay", "")
            o.optJSONArray("marked")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { marked += it }
            }
            o.optJSONArray("prepaid")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { prepaid += it }
            }
            o.optJSONObject("orderSince")?.let { m ->
                m.keys().forEach { k -> orderSinceMap[k] = m.optLong(k, 0L) }
            }
            o.optJSONObject("amount")?.let { m ->
                m.keys().forEach { k -> amountMap[k] = m.optLong(k, 0L) }
            }
            o.optJSONObject("priority")?.let { m ->
                m.keys().forEach { k -> priorityMap[k] = m.optLong(k, 0L) }
            }
        }
    }

    @Synchronized
    private fun saveToDb() {
        val o = JSONObject()
            .put("workDay", workDay)
            .put("marked", JSONArray(marked.toList()))
            .put("prepaid", JSONArray(prepaid.toList()))
            .put("orderSince", JSONObject().also { obj -> orderSinceMap.forEach { (k, v) -> obj.put(k, v) } })
            .put("amount", JSONObject().also { obj -> amountMap.forEach { (k, v) -> obj.put(k, v) } })
            .put("priority", JSONObject().also { obj -> priorityMap.forEach { (k, v) -> obj.put(k, v) } })
        db.putKv(PosLedgerDb.KV_SERVE_MARKS, o.toString())
    }

    @Synchronized
    fun ensureDay(now: Long = System.currentTimeMillis()) {
        val today = todayStr(now)
        if (workDay == today) return
        if (workDay.isNotEmpty() || orderSinceMap.values.any { now - it > 12 * 3600_000L || todayStr(it) != today }) {
            marked.clear()
            prepaid.clear()
            orderSinceMap.clear()
            amountMap.clear()
            priorityMap.clear()
        }
        workDay = today
        saveToDb()
    }

    @Synchronized
    fun all(): Set<String> {
        ensureDay()
        return marked.toSet()
    }

    @Synchronized
    fun has(table: String): Boolean {
        ensureDay()
        return table in marked
    }

    @Synchronized
    fun add(table: String) {
        ensureDay()
        marked.add(table)
        priorityMap.remove(table)
        saveToDb()
    }

    @Synchronized
    fun remove(table: String) {
        ensureDay()
        marked.remove(table)
        saveToDb()
    }

    @Synchronized
    fun toggle(table: String): Boolean {
        ensureDay()
        val on = table !in marked
        if (on) add(table) else remove(table)
        return on
    }

    @Synchronized
    fun clear() {
        marked.clear()
        saveToDb()
    }

    @Synchronized
    fun prepaidAll(): Set<String> {
        ensureDay()
        return prepaid.toSet()
    }

    @Synchronized
    fun isPrepaid(table: String): Boolean {
        ensureDay()
        return table in prepaid
    }

    @Synchronized
    fun addPrepaid(table: String) {
        ensureDay()
        prepaid.add(table)
        saveToDb()
    }

    @Synchronized
    fun removePrepaid(table: String) {
        ensureDay()
        if (prepaid.remove(table)) saveToDb()
    }

    @Synchronized
    fun orderSince(t: String): Long {
        ensureDay()
        return orderSinceMap[t] ?: 0L
    }

    @Synchronized
    fun lastAmount(t: String): Long = amountMap[t] ?: 0L

    @Synchronized
    fun priority(t: String): Long = priorityMap[t] ?: 0L

    @Synchronized
    fun startOrder(t: String, at: Long, amount: Long) {
        ensureDay(at)
        orderSinceMap[t] = at
        amountMap[t] = amount
        priorityMap.remove(t)
        saveToDb()
    }

    @Synchronized
    fun setAmount(t: String, amount: Long) {
        amountMap[t] = amount
        saveToDb()
    }

    @Synchronized
    fun setPriority(t: String, at: Long) {
        priorityMap[t] = at
        saveToDb()
    }

    @Synchronized
    fun forgetOrder(t: String) {
        val removed = orderSinceMap.remove(t) != null
        amountMap.remove(t)
        priorityMap.remove(t)
        if (removed) saveToDb()
    }

    @Synchronized
    fun move(from: String, to: String) {
        ensureDay()
        val wasMarked = marked.remove(from)
        if (wasMarked) marked.add(to)
        if (prepaid.remove(from)) prepaid.add(to)
        orderSinceMap.remove(from)?.let { orderSinceMap[to] = it }
        amountMap.remove(from)?.let { amountMap[to] = it }
        priorityMap.remove(from)?.let { priorityMap[to] = it }
        saveToDb()
    }
}

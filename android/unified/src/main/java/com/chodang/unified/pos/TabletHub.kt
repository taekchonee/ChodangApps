package com.chodang.unified.pos

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.chodang.unified.core.MenuCatalogStore
import com.chodang.unified.core.PosLedgerDb
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 손님 태블릿 셀프 주문 중앙 큐 & 조리 대기시간 학습기 (공용 SaaS).
 * 특정 매장 전화번호·외부 URL 없이 매장 설정만 사용합니다.
 */
class TabletHub(
    context: Context,
    private val kitchen: KitchenEngine,
    private val announcer: Announcer,
    private val runner: () -> VoiceOrderRunner?,
    private val onVisualChange: () -> Unit
) {
    companion object {
        const val SLOT_COUNT = 8
        const val WARN_MS = 15_000L
        const val GIVE_UP_MS = 3 * 60_000L
        const val PROCESSING_GIVE_UP_MS = 2 * 60_000L
        private const val ALERT_SHOW_MS = 5 * 60_000L
        private const val MEMO_MAX_AGE_MS = 4 * 3600_000L
        private const val KEEP_ORDERS = 80
    }

    data class Slot(val no: Int, var device: String = "", var since: Long = 0L, var lastSeen: Long = 0L, var name: String = "")

    class TOrder(
        val id: String,
        val slot: Int,
        val device: String,
        val table: String,
        val party: Int,
        val posItems: List<VoiceOrderRunner.Item>,
        val lines: JSONArray,
        val requests: List<String>,
        val total: Long,
        val myBowls: Int,
        val createdAt: Long,
        val bowlsAtOrder: Int
    ) {
        @Volatile var status = "PENDING"
        @Volatile var reason = ""
        var startedAt = 0L
        var posDoneAt = 0L
        var completedAt = 0L
        var warned = false
    }

    data class Memo(val table: String, val lines: List<String>, val at: Long, val orderId: String)
    data class Alert(val id: String, val table: String, val text: String, val at: Long, val level: String)

    private val app = context.applicationContext
    private val db = PosLedgerDb.get(app)
    private val main = Handler(Looper.getMainLooper())

    private val slots = (1..SLOT_COUNT).map { Slot(it) }
    private val orders = LinkedHashMap<String, TOrder>()
    private val memos = LinkedHashMap<String, Memo>()
    private val alerts = mutableListOf<Alert>()
    private var settings = JSONObject()
    private val soldOut = linkedSetOf<String>()

    @Volatile
    private var minPerBowl = 2.0

    var onChanged: (() -> Unit)? = null

    private val ticker = object : Runnable {
        override fun run() {
            runCatching { tick() }
            main.postDelayed(this, 1000L)
        }
    }

    init {
        load()
        kitchen.onCookSample = { mins, bowls ->
            if (bowls > 0 && mins > 0.2) {
                val sample = (mins / bowls).coerceIn(0.3, 12.0)
                minPerBowl = minPerBowl * 0.85 + sample * 0.15
                saveState()
            }
        }
        main.postDelayed(ticker, 1000L)
    }

    @Synchronized
    fun claimSlot(slotNo: Int, device: String, name: String = ""): JSONObject {
        val now = System.currentTimeMillis()
        val s = slots.firstOrNull { it.no == slotNo }
            ?: return JSONObject().put("ok", false).put("error", "잘못된 슬롯 번호입니다.")
        if (s.device.isNotBlank() && s.device != device && now - s.lastSeen < 120_000L) {
            return JSONObject().put("ok", false).put("error", "${slotNo}번 태블릿이 이미 연결되어 있습니다.")
        }
        slots.filter { it.device == device && it.no != slotNo }.forEach {
            it.device = ""; it.since = 0L; it.lastSeen = 0L; it.name = ""
        }
        s.device = device
        s.since = if (s.since == 0L) now else s.since
        s.lastSeen = now
        if (name.isNotBlank()) s.name = name
        saveState()
        return JSONObject().put("ok", true).put("slot", slotNo)
    }

    @Synchronized
    fun heartbeat(slotNo: Int, device: String) {
        val now = System.currentTimeMillis()
        slots.firstOrNull { it.no == slotNo && (it.device.isBlank() || it.device == device) }?.let {
            if (it.device.isBlank()) it.device = device
            it.lastSeen = now
        }
    }

    @Synchronized
    fun releaseSlot(slotNo: Int) {
        slots.firstOrNull { it.no == slotNo }?.let {
            it.device = ""; it.since = 0L; it.lastSeen = 0L; it.name = ""
            saveState()
        }
    }

    @Synchronized
    fun submitOrder(body: JSONObject): JSONObject {
        val id = body.optString("orderId").ifBlank { "to-" + System.currentTimeMillis() }
        orders[id]?.let { existing ->
            return JSONObject().put("ok", true).put("orderId", id).put("status", existing.status)
        }
        val table = body.optString("table").trim()
        if (table.isEmpty()) return JSONObject().put("ok", false).put("error", "테이블 번호가 필요합니다.")

        val lines = body.optJSONArray("lines") ?: JSONArray()
        val posItems = mutableListOf<VoiceOrderRunner.Item>()
        var myBowls = 0
        var total = 0L
        for (i in 0 until lines.length()) {
            val l = lines.optJSONObject(i) ?: continue
            val name = l.optString("posName", l.optString("name")).trim()
            val qty = l.optInt("qty", 1)
            val price = l.optLong("price", 0L)
            if (name.isEmpty() || qty <= 0) continue
            posItems += VoiceOrderRunner.Item(name, qty)
            if (kitchen.forKitchen(name)) myBowls += qty
            total += price * qty
        }
        val reqs = mutableListOf<String>()
        body.optJSONArray("requests")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { reqs += it }
        }
        val now = System.currentTimeMillis()
        if (reqs.isNotEmpty()) {
            memos[table] = Memo(table, reqs, now, id)
            announcer.say("${table}번 테이블 요청: ${reqs.joinToString(", ")}", target = "server", kind = "tablet")
            onVisualChange()
        }

        val order = TOrder(
            id = id,
            slot = body.optInt("slot", 1),
            device = body.optString("device"),
            table = table,
            party = body.optInt("party", 1),
            posItems = posItems,
            lines = lines,
            requests = reqs,
            total = total,
            myBowls = myBowls,
            createdAt = now,
            bowlsAtOrder = kitchen.pendingBowls()
        )
        if (posItems.isEmpty()) {
            order.status = "COMPLETED"
            order.completedAt = now
        }
        orders[id] = order
        while (orders.size > KEEP_ORDERS) {
            val first = orders.keys.firstOrNull() ?: break
            orders.remove(first)
        }
        saveState()
        runCatching { onChanged?.invoke() }
        return JSONObject().put("ok", true).put("orderId", id).put("status", order.status)
    }

    @Synchronized
    fun orderStatus(orderId: String): JSONObject {
        val o = orders[orderId] ?: return JSONObject().put("ok", false).put("status", "UNKNOWN")
        return JSONObject()
            .put("ok", true)
            .put("orderId", o.id)
            .put("table", o.table)
            .put("status", o.status)
            .put("reason", o.reason)
            .put("estMin", estimatedWaitMinutes(o.bowlsAtOrder + o.myBowls))
    }

    fun estimatedWaitMinutes(bowls: Int = kitchen.pendingBowls()): Int =
        (bowls * minPerBowl).roundToInt().coerceAtLeast(if (bowls > 0) 3 else 0)

    @Synchronized
    fun memosFor(table: String): List<String> = memos[table]?.lines ?: emptyList()

    @Synchronized
    fun memoMap(): Map<String, Memo> = memos.toMap()

    @Synchronized
    fun clearMemo(table: String) {
        if (memos.remove(table) != null) {
            saveState()
            onVisualChange()
        }
    }

    @Synchronized
    fun toggleSoldOut(name: String, isOut: Boolean) {
        if (isOut) soldOut.add(name) else soldOut.remove(name)
        saveState()
        runCatching { onChanged?.invoke() }
    }

    @Synchronized
    fun updateSettings(patch: JSONObject) {
        patch.keys().forEach { k -> settings.put(k, patch.get(k)) }
        saveState()
        runCatching { onChanged?.invoke() }
    }

    @Synchronized
    fun menuBundleJson(): JSONObject {
        val catalog = MenuCatalogStore.current(app).rawJson
        return JSONObject()
            .put("menu", catalog)
            .put("settings", settings)
            .put("soldOut", JSONArray(soldOut.toList()))
            .put("estWaitMin", estimatedWaitMinutes())
            .put("minPerBowl", (minPerBowl * 10).roundToInt() / 10.0)
    }

    @Synchronized
    fun adminJson(): JSONObject {
        val recent = JSONArray()
        orders.values.reversed().take(20).forEach { o ->
            recent.put(
                JSONObject()
                    .put("id", o.id)
                    .put("slot", o.slot)
                    .put("table", o.table)
                    .put("status", o.status)
                    .put("reason", o.reason)
                    .put("at", o.createdAt)
                    .put("lines", o.lines)
                    .put("requests", JSONArray(o.requests))
            )
        }
        val slotArr = JSONArray()
        val now = System.currentTimeMillis()
        slots.forEach { s ->
            slotArr.put(
                JSONObject()
                    .put("no", s.no)
                    .put("device", s.device)
                    .put("name", s.name)
                    .put("online", s.device.isNotBlank() && now - s.lastSeen < 60_000L)
            )
        }
        return JSONObject()
            .put("menu", MenuCatalogStore.current(app).rawJson)
            .put("settings", settings)
            .put("soldOut", JSONArray(soldOut.toList()))
            .put("minPerBowl", (minPerBowl * 10).roundToInt() / 10.0)
            .put("slots", slotArr)
            .put("recent", recent)
    }

    @Synchronized
    private fun tick() {
        val now = System.currentTimeMillis()
        memos.entries.removeIf { now - it.value.at > MEMO_MAX_AGE_MS }
        alerts.removeIf { now - it.at > ALERT_SHOW_MS }

        val active = orders.values.firstOrNull { it.status == "PROCESSING" }
        if (active != null) {
            if (now - active.startedAt > WARN_MS && !active.warned) {
                active.warned = true
                alerts += Alert(active.id, active.table, "${active.table}번 테이블 주문 입력 확인 필요", now, "warn")
                runCatching { onChanged?.invoke() }
            }
            if (now - active.startedAt > PROCESSING_GIVE_UP_MS) {
                active.status = "FAILED"
                active.reason = "포스기 입력 시간 초과"
                announcer.say("${active.table}번 태블릿 주문 수동 확인 필요", target = "server", kind = "tabletfail")
                saveState()
                runCatching { onChanged?.invoke() }
            }
            return
        }

        val next = orders.values
            .filter { it.status == "PENDING" }
            .minWithOrNull(compareBy<TOrder> { it.slot }.thenBy { it.createdAt }) ?: return

        if (now - next.createdAt > GIVE_UP_MS) {
            next.status = "FAILED"
            next.reason = "포스기 대기 시간 초과"
            announcer.say("${next.table}번 태블릿 주문 수동 확인 필요", target = "server", kind = "tabletfail")
            saveState()
            runCatching { onChanged?.invoke() }
            return
        }

        val run = runner() ?: return
        next.status = "PROCESSING"
        next.startedAt = now
        run.enqueue(
            table = next.table,
            items = next.posItems,
            raw = "tablet:${next.id}",
            tag = next.id
        ) { ok, err ->
            synchronized(this) {
                if (ok) {
                    next.status = "COMPLETED"
                    next.posDoneAt = System.currentTimeMillis()
                    next.completedAt = next.posDoneAt
                } else {
                    next.status = "FAILED"
                    next.reason = err
                    announcer.say("${next.table}번 태블릿 주문 실패. $err", target = "server", kind = "tabletfail")
                }
                saveState()
                runCatching { onChanged?.invoke() }
            }
        }
    }

    @Synchronized
    private fun saveState() {
        val o = JSONObject()
            .put("settings", settings)
            .put("soldOut", JSONArray(soldOut.toList()))
            .put("minPerBowl", minPerBowl)
        db.putKv(PosLedgerDb.KV_TABLET_STATE, o.toString())
    }

    @Synchronized
    private fun load() {
        val raw = db.getKv(PosLedgerDb.KV_TABLET_STATE)
        if (raw.isBlank()) return
        runCatching {
            val o = JSONObject(raw)
            o.optJSONObject("settings")?.let { settings = it }
            o.optJSONArray("soldOut")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { soldOut += it }
            }
            minPerBowl = o.optDouble("minPerBowl", 2.0).coerceIn(0.3, 12.0)
        }
    }
}

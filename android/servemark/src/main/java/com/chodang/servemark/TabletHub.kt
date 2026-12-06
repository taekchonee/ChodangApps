package com.chodang.servemark

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 태블릿 메뉴판(1~8호)의 '중앙 저장소' 겸 포스기 자동 입력 줄 세우기.
 * 따로 서버·DB 를 두지 않고 포스기 서빙 표시 앱 안에 저장합니다(매장 와이파이 안에서만).
 *
 * - 슬롯: 1~8호를 기기 고유번호(deviceUuid)로 점유. 사장님 앱에서 강제 해제.
 * - 주문: orderId 로 중복 차단 → PENDING → (자동 입력기가 비면) PROCESSING → COMPLETED / FAILED
 *   줄 세우기: 슬롯 번호 작은 순(1호 우선) → 접수 시각 순, 한 번에 1건만 자동 입력기로.
 * - 15초 안에 포스기 입력이 안 끝나면 주방 화면·직원 폰에 '확인 필요' 알림(입력은 계속 시도).
 *   실제 실패(메뉴 버튼 없음 등)는 즉시 '수동 입력 필요' 알림. 같은 주문을 다시 넣지 않음(중복 입력 방지).
 * - 손님 요청사항은 포스기 화면의 그 테이블 칸에 메모 아이콘으로 표시.
 * - 예상 대기: 주방 남은 그릇 수 × 그릇당 평균 조리 분(주문→조리완료 기록으로 조금씩 보정).
 */
class TabletHub(
    context: Context,
    private val kitchen: Kitchen,
    private val announcer: Announcer,
    private val runner: () -> VoiceOrderRunner?,
    private val onVisualChange: () -> Unit,
) {
    companion object {
        const val SLOT_COUNT = 8
        /** 이 시간 안에 포스기 입력이 안 끝나면 확인 알림 */
        const val WARN_MS = 15_000L
        const val DEFAULT_RESERVE_PHONE = "010-9829-7500"
        const val DEFAULT_NAVER_URL = "https://map.naver.com/p/entry/place/1869622917"
        /** 자동 입력기에 아직 못 넘긴 채 이 시간이 지나면 포기하고 수동 입력 요청 */
        const val GIVE_UP_MS = 3 * 60_000L
        /** 포스기 입력 '처리 중'인데 이 시간이 지나도 결과가 안 오면 확인 요청 */
        const val PROCESSING_GIVE_UP_MS = 2 * 60_000L
        /** 포스기 입력 후 이 시간 안에 조리완료가 안 잡히면 대기시간 학습에서 뺌 */
        const val LEARN_WINDOW_MS = 90 * 60_000L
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
        val bowlsAtOrder: Int,
    ) {
        @Volatile var status = "PENDING"
        @Volatile var reason = ""
        var startedAt = 0L
        var posDoneAt = 0L
        var completedAt = 0L
        var seenUncooked = false
        var warned = false
        var learned = false
    }

    data class Memo(val table: String, val lines: List<String>, val at: Long, val orderId: String)
    data class Alert(val id: String, val table: String, val text: String, val at: Long, val level: String)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("tablet", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val logFile = File(app.filesDir, "tablet_orders.jsonl")
    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private val slots = (1..SLOT_COUNT).map { Slot(it) }
    private val orders = LinkedHashMap<String, TOrder>()
    private val memos = LinkedHashMap<String, Memo>()
    private val alerts = mutableListOf<Alert>()
    private var settings = JSONObject()
    private val soldOut = linkedSetOf<String>()
    /** 그릇 하나당 평균 조리 분 (학습값) */
    @Volatile private var minPerBowl = 0.0
    /** 날짜별 포스기 메뉴 판매 수 (주간 인기 1위 계산용, 숫자는 밖으로 내보내지 않음) */
    private val daily = LinkedHashMap<String, JSONObject>()
    private var memoVersion = 0L
    private var lastSnapshotAt = 0L

    private val ticker = object : Runnable {
        override fun run() {
            runCatching { tick() }.onFailure { Diag.add("태블릿 처리 오류: ${it.message}") }
            main.postDelayed(this, 1000L)
        }
    }

    init {
        load()
        kitchen.onCookSample = { m, b -> learnSample(m, b) }
        main.postDelayed(ticker, 1500L)
    }

    fun stop() { main.removeCallbacks(ticker) }

    // ------------------------------------------------------------------
    // 슬롯
    // ------------------------------------------------------------------

    @Synchronized fun slotsJson(device: String): JSONArray = JSONArray().apply {
        val now = System.currentTimeMillis()
        slots.forEach { s ->
            put(JSONObject().put("no", s.no).put("taken", s.device.isNotEmpty())
                .put("mine", device.isNotEmpty() && s.device == device)
                .put("online", s.device.isNotEmpty() && now - s.lastSeen < 90_000L))
        }
    }

    /** 빈 슬롯(또는 이미 내 것)만 점유. 같은 기기가 다른 슬롯을 갖고 있었으면 그건 풀어 줌 */
    @Synchronized fun claim(no: Int, device: String): Pair<Boolean, String> {
        if (device.length < 8) return false to "기기 번호가 올바르지 않아요."
        val s = slots.getOrNull(no - 1) ?: return false to "1~8호 중에서 골라 주세요."
        if (s.device.isNotEmpty() && s.device != device) return false to "${no}호는 다른 태블릿이 쓰고 있어요."
        val now = System.currentTimeMillis()
        slots.filter { it.device == device && it.no != no }.forEach { it.device = ""; it.since = 0L; it.lastSeen = 0L }
        if (s.device != device) { s.device = device; s.since = now }
        s.lastSeen = now
        saveSlots()
        Diag.add("태블릿 ${no}호 점유 (${device.take(8)})")
        return true to ""
    }

    /** 태블릿이 살아 있다는 신호. 슬롯이 강제 해제됐으면 false */
    @Synchronized fun heartbeat(no: Int, device: String): Boolean {
        val s = slots.getOrNull(no - 1) ?: return false
        if (s.device != device || device.isEmpty()) return false
        s.lastSeen = System.currentTimeMillis()
        return true
    }

    @Synchronized fun release(no: Int): Boolean {
        val s = slots.getOrNull(no - 1) ?: return false
        if (s.device.isEmpty()) return true
        Diag.add("태블릿 ${no}호 강제 해제 (${s.device.take(8)})")
        s.device = ""; s.since = 0L; s.lastSeen = 0L
        saveSlots()
        return true
    }

    /** 태블릿 기기 자체에서 본인이 점유한 슬롯 해제 */
    @Synchronized fun releaseMine(no: Int, device: String): Pair<Boolean, String> {
        if (device.length < 8) return false to "기기 번호가 올바르지 않아요."
        val s = slots.getOrNull(no - 1) ?: return false to "1~8호 중에서 골라 주세요."
        if (s.device.isEmpty()) return true to ""
        if (s.device != device) return false to "${no}호는 다른 태블릿이 쓰고 있어요."
        Diag.add("태블릿 ${no}호 본인 해제 (${device.take(8)})")
        s.device = ""; s.since = 0L; s.lastSeen = 0L
        saveSlots()
        return true to ""
    }

    // ------------------------------------------------------------------
    // 주문
    // ------------------------------------------------------------------

    /** 태블릿 주문 접수. 같은 orderId 가 다시 오면(네트워크 재시도) 처음 결과를 그대로 돌려줌 */
    fun submit(raw: String): JSONObject {
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return err("주문 내용을 읽지 못했어요.")
        val id = o.optString("orderId").trim()
        if (id.length < 8 || id.length > 64) return err("주문 번호가 올바르지 않아요.")
        synchronized(this) {
            orders[id]?.let { return statusJson(it).put("ok", true).put("dup", true) }
        }
        val slotNo = o.optInt("slot", 0)
        val device = o.optString("device").trim()
        val table = o.optString("table").trim()
        if (!Regex("^\\d{1,3}$").matches(table)) return err("테이블 번호가 올바르지 않아요.")
        synchronized(this) {
            val s = slots.getOrNull(slotNo - 1)
            if (s == null || s.device != device || device.isEmpty()) return err("이 태블릿의 호수 등록이 풀렸어요. 직원 화면에서 다시 골라 주세요.", "SLOT")
        }
        val arr = o.optJSONArray("posItems") ?: return err("담은 메뉴가 없어요.")
        val items = mutableListOf<VoiceOrderRunner.Item>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val name = it.optString("name").trim()
            val qty = it.optInt("qty", 0)
            if (name.isEmpty() || name.length > 30 || qty !in 1..20) return err("메뉴 수량이 올바르지 않아요.")
            items += VoiceOrderRunner.Item(name, qty)
        }
        if (items.isEmpty() || items.sumOf { it.qty } > 60) return err("담은 메뉴를 다시 확인해 주세요.")
        val lines = o.optJSONArray("lines") ?: JSONArray()
        synchronized(this) {
            val lineNames = (0 until lines.length()).mapNotNull { lines.optJSONObject(it)?.optString("name") }
            val blocked = (lineNames + items.map { it.name }).distinct().filter { it in soldOut }
            if (blocked.isNotEmpty()) return err("${blocked.joinToString(", ")}은(는) 방금 다 떨어졌어요. 다른 메뉴로 골라 주세요.", "SOLDOUT")
        }
        val reqArr = o.optJSONArray("requests") ?: JSONArray()
        val rawRequests = (0 until reqArr.length()).map { reqArr.optString(it).trim() }.filter { it.isNotEmpty() && it.length <= 40 }.take(8)
        val drinkDetails = if (items.any { it.name == "음료수" }) {
            (0 until lines.length()).mapNotNull { lines.optJSONObject(it) }.mapNotNull { l ->
                val ln = l.optString("name").trim()
                val lq = l.optInt("qty", 1)
                if (ln.contains("콜라") || ln.contains("사이다") || (ln.contains("음료") && ln != "음료수")) "$ln $lq" else null
            }
        } else emptyList()
        val requests = if (drinkDetails.isNotEmpty()) (listOf("음료: " + drinkDetails.joinToString(", ")) + rawRequests).take(8) else rawRequests
        val now = System.currentTimeMillis()
        val bowlsNow = kitchen.pendingBowls()
        val order = TOrder(
            id, slotNo, device, table, o.optInt("partySize", 0).coerceIn(0, 30), items, lines, requests,
            o.optLong("total", 0L), o.optInt("myBowls", 0).coerceIn(0, 60), now, bowlsNow,
        )
        synchronized(this) {
            // 같은 주문 번호가 거의 동시에 두 번 온 경우: 먼저 들어온 쪽만 살림 (덮어쓰면 포스에 두 번 들어갈 수 있음)
            orders[id]?.let { return statusJson(it).put("ok", true).put("dup", true) }
            orders[id] = order
            trimOrders()
            if (requests.isNotEmpty()) {
                val prev = memos[table]
                val merged = (prev?.lines.orEmpty() + requests).distinct().take(10)
                memos[table] = Memo(table, merged, now, id)
                memoVersion++
            }
            saveOrders()
        }
        appendLog(order)
        Diag.add("태블릿주문 접수: ${slotNo}호 → ${table}번 " + items.joinToString(", ") { "${it.name} ${it.qty}" } +
            if (requests.isNotEmpty()) " / 요청: ${requests.joinToString(", ")}" else "")
        main.post { onVisualChange(); tick() }
        return statusJson(order).put("ok", true)
    }

    @Synchronized fun status(id: String): JSONObject {
        val o = orders[id] ?: return JSONObject().put("ok", false).put("status", "UNKNOWN")
        return statusJson(o).put("ok", true)
    }

    private fun statusJson(o: TOrder): JSONObject {
        val mpb = currentMinPerBowl()
        val ahead = when {
            o.status == "COMPLETED" && o.posDoneAt > 0L -> kitchen.pendingBowls(cutoff = o.posDoneAt + 5_000L, exceptTable = o.table)
            else -> kitchen.pendingBowls()
        }
        val cooking = o.posDoneAt > 0L && o.completedAt == 0L && kitchen.hasUncooked(o.table)
        val mine = if (o.completedAt > 0L) 0 else o.myBowls
        return JSONObject().put("orderId", o.id).put("status", o.status).put("reason", o.reason)
            .put("table", o.table).put("aheadBowls", ahead)
            .put("waitMin", estimateMin(ahead, mine, mpb))
            .put("cooked", o.completedAt > 0L).put("cooking", cooking)
    }

    private fun err(msg: String, code: String = "") = JSONObject().put("ok", false).put("error", msg).put("code", code)

    // ------------------------------------------------------------------
    // 예상 대기시간
    // ------------------------------------------------------------------

    fun currentMinPerBowl(): Double {
        val learned = minPerBowl
        val base = synchronized(this) { settings.optDouble("defaultMinPerBowl", 1.5) }
        return if (learned > 0.0) learned else base
    }

    private fun estimateMin(bowls: Int, mine: Int, mpb: Double): Int {
        if (bowls + mine <= 0) return 0
        return Math.round((bowls + mine) * mpb).toInt().coerceAtLeast(3)
    }

    /** 주문 전 화면용: 지금 주문하면 대략 몇 분, 피크 지연 안내를 띄울지 */
    fun waitJson(): JSONObject {
        val bowls = kitchen.pendingBowls()
        val mpb = currentMinPerBowl()
        val (delayMin, slow) = synchronized(this) {
            settings.optInt("delayNoticeMin", 20) to (settings.optJSONObject("slowMenus") ?: JSONObject().put("손두부김치", 12))
        }
        val waitMin = estimateMin(bowls, 2, mpb)
        return JSONObject().put("bowls", bowls).put("minPerBowl", Math.round(mpb * 10) / 10.0)
            .put("waitMin", waitMin).put("delay", waitMin >= delayMin).put("delayNoticeMin", delayMin)
            .put("slowMenus", slow)
    }

    // ------------------------------------------------------------------
    // 1초마다 (메인 스레드)
    // ------------------------------------------------------------------

    private fun tick() {
        val now = System.currentTimeMillis()
        val r = runner()
        var changed = false
        synchronized(this) {
            // 1) 15초 확인 알림 / 3분 포기
            orders.values.forEach { o ->
                if (o.status == "PENDING" || o.status == "PROCESSING") {
                    if (!o.warned && now - o.createdAt > WARN_MS) {
                        o.warned = true
                        raiseAlert(o, "${o.table}번 테이블 태블릿 주문이 아직 포스기에 안 들어갔어요. 포스기를 테이블 화면으로 잠시 비워 두세요.", "warn")
                    }
                    if (o.status == "PENDING" && now - o.createdAt > GIVE_UP_MS) {
                        markFailed(o, "포스기가 3분 넘게 바빠서 자동 입력을 못 했어요.")
                        changed = true
                    } else if (o.status == "PROCESSING" && o.startedAt > 0L && now - o.startedAt > PROCESSING_GIVE_UP_MS) {
                        val cancelledInQueue = r?.cancelByTag(o.id) == true
                        if (cancelledInQueue) {
                            markFailed(o, "포스기가 바빠 자동 입력을 취소했어요. 직접 입력해 주세요.")
                        } else {
                            // 이미 포스기 터치를 시작한 상태면 들어갔을 수 있어 확인 요청
                            markFailed(o, VoiceOrderRunner.UNSURE_PREFIX + "포스기 입력이 2분 넘게 끝나지 않았어요.")
                        }
                        changed = true
                    }
                }
            }
            // 2) 조리완료 감지 → 그릇당 조리 분 학습
            orders.values.filter { it.status == "COMPLETED" && it.completedAt == 0L && !it.learned }.forEach { o ->
                if (now - o.posDoneAt > LEARN_WINDOW_MS) { o.learned = true; return@forEach }
                val unc = kitchen.hasUncooked(o.table)
                if (unc) o.seenUncooked = true
                else if (o.seenUncooked && now - o.posDoneAt > 20_000L) {
                    o.completedAt = now
                    o.learned = true
                    changed = true
                }
            }
            // 3) 오래된 알림·메모 정리
            if (alerts.removeAll { now - it.at > ALERT_SHOW_MS }) changed = true
            if (memos.values.removeAll { now - it.at > MEMO_MAX_AGE_MS }) { memoVersion++; changed = true }
        }
        // 4) 자동 입력기가 비었으면 다음 주문 한 건 넘기기 (1호 우선 → 먼저 온 순)
        if (r != null && !r.isBusy()) {
            val next = synchronized(this) {
                orders.values.filter { it.status == "PENDING" }.minWithOrNull(compareBy<TOrder>({ it.slot }, { it.createdAt }))
                    ?.also { it.status = "PROCESSING"; it.startedAt = now }
            }
            if (next != null) {
                changed = true
                r.enqueueTagged(next.table, next.posItems, next.id) { ok, reason ->
                    main.post { onRunnerResult(next, ok, reason) }
                }
            }
        }
        // 5) 오늘 판매 수 스냅샷 (주간 인기 1위용) — 1분에 한 번
        if (now - lastSnapshotAt > 60_000L) { lastSnapshotAt = now; snapshotDaily(now) }
        if (changed) { synchronized(this) { saveOrders() }; onVisualChange() }
    }

    private fun onRunnerResult(o: TOrder, ok: Boolean, reason: String) {
        synchronized(this) {
            if (o.status == "COMPLETED" || o.status == "FAILED") return
            if (ok) {
                o.status = "COMPLETED"
                o.posDoneAt = System.currentTimeMillis()
                alerts.removeAll { it.id == o.id }
                Diag.add("태블릿주문 포스기 입력 완료: ${o.table}번 (${(o.posDoneAt - o.createdAt) / 1000}초)")
            } else {
                markFailed(o, reason)
            }
            saveOrders()
        }
        onVisualChange()
    }

    /** 실패: 다시 넣지 않고(중복 입력 방지) 사람에게 넘김 */
    private fun markFailed(o: TOrder, reasonRaw: String) {
        val unsure = reasonRaw.startsWith(VoiceOrderRunner.UNSURE_PREFIX)
        val reason = reasonRaw.removePrefix(VoiceOrderRunner.UNSURE_PREFIX)
        o.status = "FAILED"
        o.reason = reason
        val what = o.lines.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.joinToString(", ") { "${it.optString("name")} ${it.optInt("qty")}" } }
        alerts.removeAll { it.id == o.id }
        // '주문' 버튼까지 눌렸으면 이미 들어갔을 수 있으므로, 바로 다시 넣지 말고 먼저 포스기에서 확인하도록 안내 (두 번 입력 방지)
        val text = if (unsure) "${o.table}번 테이블 태블릿 주문이 포스기에 들어갔는지 확인해 주세요. 안 들어갔을 때만 직접 입력해 주세요. ($what)"
            else "${o.table}번 테이블 태블릿 주문 포스기 자동입력 실패. 수동 입력이 필요해요. ($what)"
        raiseAlert(o, text, "fail")
        Diag.add("태블릿주문 ${if (unsure) "확인필요" else "실패"}: ${o.table}번 — $reason")
    }

    private fun raiseAlert(o: TOrder, text: String, level: String) {
        alerts.removeAll { it.id == o.id }
        alerts += Alert(o.id, o.table, text, System.currentTimeMillis(), level)
        // 직원 폰(사장님 폰 포함)으로 바로 방송. 주방 화면에는 /api/state 의 tabletAlerts 로 빨간 띠.
        // 방송은 '확인이 필요한 실패'만 (입력 대기 중 안내는 방송하지 않음). 같은 문장을 2번 반복
        if (level == "fail") {
            val one = "${o.table}번 테이블 태블릿메뉴판 주문 동기화 실패."
            announcer.say("$one $one", mini = false, phones = true, target = "phones", kind = "tabletfail")
        }
    }

    /** 포스기 전체 주문 기준 학습 (주방 조리완료 때마다 Kitchen 이 알려 줌) */
    private fun learnSample(minutes: Double, bowls: Int) {
        if (bowls <= 0) return
        val sample = (minutes / bowls).coerceIn(0.3, 8.0)
        val prev = minPerBowl
        minPerBowl = if (prev <= 0.0) sample else prev * 0.8 + sample * 0.2
        prefs.edit().putFloat("mpb", minPerBowl.toFloat()).apply()
        Diag.add("대기시간 학습: ${"%.1f".format(Locale.US, minutes)}분/${bowls}그릇 → 그릇당 ${"%.2f".format(Locale.US, minPerBowl)}분")
    }

    // ------------------------------------------------------------------
    // 포스기 메모 (손님 요청사항)
    // ------------------------------------------------------------------

    @Synchronized fun memos(): List<Memo> = memos.values.toList()
    @Synchronized fun memoTexts(table: String): List<String> = memos[table]?.lines.orEmpty()
    @Synchronized fun memoVersion(): Long = memoVersion
    @Synchronized fun ackMemo(table: String) {
        if (memos.remove(table) != null) { memoVersion++; Diag.add("요청사항 메모 확인: ${table}번") }
    }
    /** 결제·취소로 테이블이 비면 메모도 지움 */
    @Synchronized fun tableCleared(table: String) {
        if (memos.remove(table) != null) memoVersion++
    }
    /** 테이블 이동 시 손님 요청사항 메모도 새 테이블로 옮김 */
    @Synchronized fun moveMemo(from: String, to: String) {
        val m = memos.remove(from) ?: return
        memos[to] = m.copy(table = to)
        memoVersion++
        saveOrders()
    }

    // ------------------------------------------------------------------
    // 주방 화면 · 사장님 앱
    // ------------------------------------------------------------------

    @Synchronized fun alertsJson(): JSONArray = JSONArray().apply {
        alerts.forEach { put(JSONObject().put("id", it.id).put("table", it.table).put("text", it.text).put("at", it.at).put("level", it.level)) }
    }

    @Synchronized fun publicSettings(): JSONObject {
        val s = JSONObject(settings.toString())
        s.remove("defaultMinPerBowl")
        return s
    }

    @Synchronized fun soldOutJson(): JSONArray = JSONArray(soldOut.toList())

    /** 최근 7일 포스기 판매 순위(이름만, 숫자 없음) */
    @Synchronized fun weeklyRank(): JSONArray {
        val since = dayFmt.format(Date(System.currentTimeMillis() - 6 * 86_400_000L))
        val sum = HashMap<String, Int>()
        daily.filterKeys { it >= since }.values.forEach { d -> d.keys().forEach { k -> sum[k] = (sum[k] ?: 0) + d.optInt(k) } }
        return JSONArray(sum.entries.sortedByDescending { it.value }.take(12).map { it.key })
    }

    /** 자가진단용: 등록된 태블릿 수, 지금 연결 중인 수, 끊긴 칸(번호·끊긴 초) */
    @Synchronized fun healthJson(now: Long = System.currentTimeMillis()): JSONObject {
        var taken = 0
        var online = 0
        val off = JSONArray()
        slots.forEach { s ->
            if (s.device.isNotEmpty()) {
                taken++
                if (now - s.lastSeen < 90_000L) online++
                else off.put(JSONObject().put("no", s.no).put("sec", ((now - s.lastSeen) / 1000L).toInt()))
            }
        }
        return JSONObject().put("taken", taken).put("online", online).put("offline", off)
    }

    /** KDS 대기 화면용 태블릿 요약 (waitJson 호출 시 Kitchen 락을 먼저 잡으므로 외부 synchronized 금지) */
    fun summaryJson(now: Long = System.currentTimeMillis()): JSONObject {
        val w = waitJson()
        return synchronized(this) {
            var taken = 0
            var online = 0
            val offlineNos = JSONArray()
            slots.forEach { s ->
                if (s.device.isNotEmpty()) {
                    taken++
                    if (now - s.lastSeen < 90_000L) online++ else offlineNos.put(s.no)
                }
            }
            val today = dayFmt.format(Date(now))
            val todayList = orders.values.filter { dayFmt.format(Date(it.createdAt)) == today }
            val todayOrders = todayList.size
            val pendingOrders = todayList.count { it.status == "PENDING" || it.status == "PROCESSING" }
            val failedOrders = todayList.count { it.status == "FAILED" }
            val recent = JSONArray()
            todayList.takeLast(3).reversed().forEach { o ->
                val head = o.posItems.take(2).joinToString(" · ") { "${it.name} ${it.qty}" }
                val sum = if (o.posItems.size > 2) "$head 외 ${o.posItems.size - 2}" else head
                recent.put(JSONObject()
                    .put("table", o.table)
                    .put("slot", o.slot)
                    .put("status", o.status)
                    .put("at", o.createdAt)
                    .put("summary", sum))
            }
            val alertCount = alerts.count { now - it.at < ALERT_SHOW_MS }
            JSONObject()
                .put("totalSlots", SLOT_COUNT)
                .put("taken", taken)
                .put("online", online)
                .put("offlineNos", offlineNos)
                .put("todayOrders", todayOrders)
                .put("pendingOrders", pendingOrders)
                .put("failedOrders", failedOrders)
                .put("alertCount", alertCount)
                .put("soldOutCount", soldOut.size)
                .put("waitMin", w.optInt("waitMin"))
                .put("delay", w.optBoolean("delay"))
                .put("recent", recent)
        }
    }

    @Synchronized fun adminJson(): JSONObject {
        val now = System.currentTimeMillis()
        val sl = JSONArray()
        slots.forEach { s ->
            sl.put(JSONObject().put("no", s.no).put("taken", s.device.isNotEmpty()).put("device", s.device.take(8))
                .put("since", s.since).put("lastSeen", s.lastSeen).put("online", s.device.isNotEmpty() && now - s.lastSeen < 90_000L))
        }
        val recent = JSONArray()
        orders.values.toList().takeLast(15).reversed().forEach { o ->
            recent.put(JSONObject().put("table", o.table).put("slot", o.slot).put("status", o.status).put("reason", o.reason)
                .put("at", o.createdAt).put("total", o.total).put("lines", o.lines).put("requests", JSONArray(o.requests)))
        }
        return JSONObject().put("slots", sl).put("soldOut", JSONArray(soldOut.toList())).put("settings", settings)
            .put("recent", recent).put("minPerBowl", Math.round(currentMinPerBowl() * 100) / 100.0)
            .put("alerts", alertsJson())
    }

    @Synchronized fun setSoldOut(name: String, on: Boolean) {
        if (name.isBlank()) return
        if (on) soldOut += name else soldOut -= name
        prefs.edit().putString("soldOut", JSONArray(soldOut.toList()).toString()).apply()
        Diag.add("태블릿 품절 ${if (on) "켬" else "끔"}: $name")
    }

    /** 사장님 앱에서 바꾸는 설정 (예약 번호·링크, Q&A 문구, 오늘의 반찬, 지연 안내 기준 등). 아는 키만 받음 */
    @Synchronized fun saveSettings(raw: String): Boolean {
        val inc = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val allowed = setOf("reservePhone", "naverUrl", "qna", "todaySideDishes", "delayNoticeMin", "slowMenus", "defaultMinPerBowl", "notice", "storyIntervalSec")
        inc.keys().forEach { k -> if (k in allowed) settings.put(k, inc.get(k)) }
        prefs.edit().putString("settings", settings.toString()).apply()
        Diag.add("태블릿 설정 저장: ${inc.keys().asSequence().filter { it in allowed }.joinToString(", ")}")
        return true
    }

    // ------------------------------------------------------------------
    // 저장
    // ------------------------------------------------------------------

    private fun snapshotDaily(now: Long) {
        val top = runCatching { kitchen.statsJson(now).optJSONArray("topMenus") }.getOrNull() ?: return
        val day = dayFmt.format(Date(now))
        val o = JSONObject()
        for (i in 0 until top.length()) top.optJSONObject(i)?.let { o.put(it.optString("name"), it.optInt("qty")) }
        synchronized(this) {
            daily[day] = o
            while (daily.size > 8) daily.remove(daily.keys.first())
            val all = JSONObject(); daily.forEach { (k, v) -> all.put(k, v) }
            prefs.edit().putString("daily", all.toString()).apply()
        }
    }

    private fun trimOrders() {
        while (orders.size > KEEP_ORDERS) {
            val first = orders.entries.firstOrNull { it.value.status == "COMPLETED" || it.value.status == "FAILED" } ?: orders.entries.first()
            orders.remove(first.key)
        }
    }

    private fun saveSlots() {
        val a = JSONArray()
        slots.forEach { a.put(JSONObject().put("no", it.no).put("device", it.device).put("since", it.since).put("lastSeen", it.lastSeen)) }
        prefs.edit().putString("slots", a.toString()).apply()
    }

    private fun saveOrders() {
        val a = JSONArray()
        orders.values.toList().takeLast(40).forEach { o ->
            a.put(JSONObject().put("id", o.id).put("slot", o.slot).put("device", o.device).put("table", o.table).put("party", o.party)
                .put("items", JSONArray().apply { o.posItems.forEach { put(JSONObject().put("name", it.name).put("qty", it.qty)) } })
                .put("lines", o.lines).put("requests", JSONArray(o.requests)).put("total", o.total).put("myBowls", o.myBowls)
                .put("createdAt", o.createdAt).put("bowlsAtOrder", o.bowlsAtOrder).put("status", o.status).put("reason", o.reason)
                .put("posDoneAt", o.posDoneAt).put("completedAt", o.completedAt).put("seenUncooked", o.seenUncooked)
                .put("warned", o.warned).put("learned", o.learned))
        }
        val m = JSONArray()
        memos.values.forEach { m.put(JSONObject().put("table", it.table).put("lines", JSONArray(it.lines)).put("at", it.at).put("orderId", it.orderId)) }
        prefs.edit().putString("orders", a.toString()).putString("memos", m.toString()).apply()
    }

    private fun appendLog(o: TOrder) {
        runCatching {
            if (logFile.length() > 3_000_000L) {
                val keep = logFile.readLines().takeLast(4000)
                logFile.writeText(keep.joinToString("\n", postfix = "\n"))
            }
            logFile.appendText(JSONObject().put("t", o.createdAt).put("id", o.id).put("slot", o.slot).put("table", o.table)
                .put("party", o.party).put("lines", o.lines).put("requests", JSONArray(o.requests)).put("total", o.total)
                .put("bowlsAtOrder", o.bowlsAtOrder).put("myBowls", o.myBowls).toString() + "\n")
        }
    }

    private fun load() {
        runCatching {
            JSONArray(prefs.getString("slots", "[]")).let { a ->
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    slots.getOrNull(o.getInt("no") - 1)?.apply {
                        device = o.optString("device"); since = o.optLong("since"); lastSeen = o.optLong("lastSeen")
                    }
                }
            }
        }
        settings = runCatching { JSONObject(prefs.getString("settings", "{}")) }.getOrDefault(JSONObject())
        // 사장님이 알려 준 기본값 (직원 앱 '태블릿' 탭에서 바꾸면 그 값이 우선, 비워 두면 비운 채 유지)
        if (!settings.has("reservePhone")) settings.put("reservePhone", DEFAULT_RESERVE_PHONE)
        if (!settings.has("naverUrl")) settings.put("naverUrl", DEFAULT_NAVER_URL)
        runCatching { JSONArray(prefs.getString("soldOut", "[]")).let { a -> for (i in 0 until a.length()) soldOut += a.getString(i) } }
        minPerBowl = prefs.getFloat("mpb", 0f).toDouble()
        runCatching { JSONObject(prefs.getString("daily", "{}")).let { o -> o.keys().forEach { k -> daily[k] = o.getJSONObject(k) } } }
        runCatching {
            val a = JSONArray(prefs.getString("orders", "[]"))
            for (i in 0 until a.length()) {
                val j = a.getJSONObject(i)
                val its = j.optJSONArray("items") ?: JSONArray()
                val items = (0 until its.length()).map { VoiceOrderRunner.Item(its.getJSONObject(it).getString("name"), its.getJSONObject(it).getInt("qty")) }
                val rq = j.optJSONArray("requests") ?: JSONArray()
                val o = TOrder(j.getString("id"), j.optInt("slot"), j.optString("device"), j.optString("table"), j.optInt("party"), items,
                    j.optJSONArray("lines") ?: JSONArray(), (0 until rq.length()).map { rq.getString(it) }, j.optLong("total"),
                    j.optInt("myBowls"), j.optLong("createdAt"), j.optInt("bowlsAtOrder"))
                o.status = j.optString("status", "FAILED"); o.reason = j.optString("reason")
                o.posDoneAt = j.optLong("posDoneAt"); o.completedAt = j.optLong("completedAt")
                o.seenUncooked = j.optBoolean("seenUncooked"); o.warned = j.optBoolean("warned"); o.learned = j.optBoolean("learned")
                // 앱이 다시 켜졌을 때 입력 중이던 주문은 포스기에 들어갔는지 알 수 없음 → 사람에게 확인 요청(자동 재입력 안 함)
                if (o.status == "PROCESSING") { o.status = "FAILED"; o.reason = "서빙매니저 앱이 다시 시작되어 입력 여부를 알 수 없어요." ; o.warned = true }
                orders[o.id] = o
            }
            val m = JSONArray(prefs.getString("memos", "[]"))
            for (i in 0 until m.length()) {
                val j = m.getJSONObject(i)
                val ls = j.optJSONArray("lines") ?: JSONArray()
                memos[j.getString("table")] = Memo(j.getString("table"), (0 until ls.length()).map { ls.getString(it) }, j.optLong("at"), j.optString("orderId"))
            }
        }.onFailure { Diag.add("태블릿 주문 기록 불러오기 실패: ${it.message}") }
    }
}

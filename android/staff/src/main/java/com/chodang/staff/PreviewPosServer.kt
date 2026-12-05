package com.chodang.staff

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * AI Studio 에뮬레이터 미리보기 전용 로컬 가상 포스 서버 (`127.0.0.1:18080`).
 * - `BuildConfig.DEBUG && isEmulator()`일 때만 동작하므로, 실제 매장 Release APK 및 실기기에서는 절대 실행되지 않습니다.
 * - `staff.html`이 포스기(`serve-mark`)와 연결된 것과 동일한 REST API를 메모리 상태로 응답합니다.
 */
object PreviewPosServer {

    private const val PORT = 18080
    const val BASE_URL = "http://127.0.0.1:$PORT"

    private data class Vat(val size: String, val cap: Double, var amt: Double, val batch: Int)
    private data class SoupState(
        val key: String,
        val name: String,
        val pot: Int,
        val alertPct: Int,
        val unit: String,
        val action: String,
        val say: String,
        val vats: MutableList<Vat>,
        var miyeokCookEndAt: Long = 0L
    )

    private data class TodoItem(
        val id: String,
        val text: String,
        var status: String,
        val createdAt: Long,
        var updatedAt: Long
    )

    @Volatile private var server: ServerSocket? = null
    @Volatile private var appCtx: Context? = null
    private val lock = Any()

    private var initialized = false
    private var noticeText = "점심 12시 단체 8명 예약 · 미역국 넉넉히 준비"
    private var noticeUpdatedAt = System.currentTimeMillis()
    private var menuShortOn = true
    private var ttsRate = 1.2f
    private var todaySales = 1_845_000L

    private data class RicePot(var amt: Double, var sold: Int = 0, var placeholder: Boolean = false)

    private val soups = linkedMapOf<String, SoupState>()
    private val ricePots = mutableListOf<RicePot>()
    private val riceCooking = mutableListOf<Long>()
    private var riceDoneAt = 0L
    private val todos = mutableListOf<TodoItem>()
    private val undoSnapshots = mutableMapOf<String, () -> Unit>()

    fun isEmulator(): Boolean {
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val prod = Build.PRODUCT.lowercase()
        val hw = Build.HARDWARE.lowercase()
        val brand = Build.BRAND.lowercase()
        val dev = Build.DEVICE.lowercase()
        val mfg = Build.MANUFACTURER.lowercase()
        return fp.startsWith("generic") ||
            fp.startsWith("unknown") ||
            fp.contains("emulator") ||
            model.contains("google_sdk") ||
            model.contains("emulator") ||
            model.contains("android sdk built for") ||
            mfg.contains("genymotion") ||
            (brand.startsWith("generic") && dev.startsWith("generic")) ||
            prod.contains("sdk") ||
            prod.contains("emulator") ||
            prod.contains("vbox") ||
            hw.contains("goldfish") ||
            hw.contains("ranchu")
    }

    fun isPreviewEnvironment(): Boolean = BuildConfig.DEBUG && isEmulator()

    fun start(context: Context) {
        if (!isPreviewEnvironment()) return
        appCtx = context.applicationContext
        synchronized(lock) {
            if (!initialized) {
                seedInitialState()
                initialized = true
            }
            if (server != null) return
        }
        val ready = java.util.concurrent.CountDownLatch(1)
        thread(name = "preview-pos-server", isDaemon = true) {
            try {
                val s = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                }
                synchronized(lock) { server = s }
                ready.countDown()
                while (!s.isClosed) {
                    val client = try {
                        s.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    thread(isDaemon = true) { runCatching { handle(client) } }
                }
            } catch (_: Exception) {
                synchronized(lock) { server = null }
                ready.countDown()
            }
        }
        runCatching { ready.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    private fun seedInitialState() {
        val now = System.currentTimeMillis()
        soups.clear()
        // 황태해장국: 여유 있는 상태 (1/4 바트 35% 사용 중 + 1/2 바트 100%)
        soups["hwangtae"] = SoupState(
            key = "hwangtae",
            name = "황태해장국",
            pot = 23,
            alertPct = 50,
            unit = "인분",
            action = "조리완료",
            say = "황태해장국 끓이세요",
            vats = mutableListOf(
                Vat("1/4", 9.2, 3.2, 0),
                Vat("1/2", 13.8, 13.8, 0)
            )
        )
        // 미역국: 끓임 경고 상태 (1/4 다 씀 + 마지막 1/2 바트 42% 남음)
        soups["miyeok"] = SoupState(
            key = "miyeok",
            name = "미역국",
            pot = 23,
            alertPct = 50,
            unit = "인분",
            action = "조리완료",
            say = "미역국 끓이세요",
            vats = mutableListOf(
                Vat("1/4", 9.2, 0.0, 0),
                Vat("1/2", 13.8, 5.8, 0)
            )
        )
        // 공기밥: 1.6솥 남음 (지금 솥 55% + 방금 취사완료 100% 3분 지남) + 1솥 취사 중(24분 남음)
        ricePots.clear()
        ricePots += listOf(RicePot(9.4, 8, false), RicePot(17.0, 0, false))
        riceCooking.clear()
        riceCooking += (now + 24 * 60_000L)
        riceDoneAt = now - 3 * 60_000L

        todos.clear()
        todos += listOf(
            TodoItem("t1", "미역 불려놓기", "doing", now - 3600_000L, now - 1200_000L),
            TodoItem("t2", "황태 육수 2차 끓이기", "today", now - 3000_000L, now - 3000_000L),
            TodoItem("t3", "제육 양념 소분", "today", now - 2400_000L, now - 2400_000L),
            TodoItem("t4", "콩물 냉장고 온도 확인", "done", now - 7200_000L, now - 1800_000L),
            TodoItem("t5", "내일 아침 두부 2판 확인", "tomorrow", now - 1800_000L, now - 1800_000L)
        )
    }

    private fun handle(sock: Socket) = sock.use { s ->
        s.soTimeout = 4000
        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
        val first = reader.readLine() ?: return@use
        while (true) {
            val l = reader.readLine() ?: break
            if (l.isEmpty()) break
        }
        val parts = first.split(" ")
        val method = parts.getOrNull(0) ?: ""
        val target = parts.getOrNull(1) ?: "/"
        val path = target.substringBefore('?')

        fun q(name: String): String? = Regex("[?&]$name=([^&]*)").find(target)?.groupValues?.get(1)
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

        when {
            method == "GET" && (path == "/staff" || path == "/staff.html") -> {
                val bytes = readAssetBytes("staff.html") ?: "<html><body>staff.html missing</body></html>".toByteArray()
                send(s, 200, "text/html; charset=utf-8", bytes)
            }
            method == "GET" && path == "/api/recipes" -> {
                val bytes = readAssetBytes("recipes.json") ?: "{\"recipes\":[]}".toByteArray()
                send(s, 200, "application/json; charset=utf-8", bytes)
            }
            method == "GET" && path == "/api/notice" -> {
                send(s, 200, "application/json; charset=utf-8", noticeJson().toByteArray())
            }
            method == "POST" && path == "/api/notice" -> {
                synchronized(lock) {
                    noticeText = q("text").orEmpty().trim().take(300)
                    noticeUpdatedAt = System.currentTimeMillis()
                }
                send(s, 200, "application/json; charset=utf-8", noticeJson().toByteArray())
            }
            method == "GET" && path == "/api/todos" -> {
                send(s, 200, "application/json; charset=utf-8", todosJson().toByteArray())
            }
            method == "POST" && path == "/api/todos/add" -> {
                val txt = q("text").orEmpty().trim().take(80)
                if (txt.isNotEmpty()) {
                    synchronized(lock) {
                        val now = System.currentTimeMillis()
                        todos.add(0, TodoItem(System.nanoTime().toString(36), txt, "today", now, now))
                    }
                }
                send(s, 200, "application/json; charset=utf-8", todosJson().toByteArray())
            }
            method == "POST" && path == "/api/todos/state" -> {
                val id = q("id").orEmpty()
                val st = q("status").orEmpty()
                if (st in setOf("today", "doing", "tomorrow", "done")) {
                    synchronized(lock) {
                        todos.firstOrNull { it.id == id }?.let {
                            it.status = st
                            it.updatedAt = System.currentTimeMillis()
                        }
                    }
                }
                send(s, 200, "application/json; charset=utf-8", todosJson().toByteArray())
            }
            method == "POST" && path == "/api/todos/delete" -> {
                val id = q("id").orEmpty()
                synchronized(lock) { todos.removeAll { it.id == id } }
                send(s, 200, "application/json; charset=utf-8", todosJson().toByteArray())
            }
            method == "GET" && path == "/api/soup" -> {
                send(s, 200, "application/json; charset=utf-8", soupJson().toByteArray())
            }
            method == "POST" && path == "/api/soup/open" -> {
                val ok = handleSoupOpen(q("key").orEmpty())
                send(s, 200, "application/json; charset=utf-8", soupJson(ok).toByteArray())
            }
            method == "POST" && path == "/api/soup/set" -> {
                val k = q("key").orEmpty()
                val idx = q("i")?.toIntOrNull() ?: -1
                val pct = q("pct")?.toIntOrNull() ?: -1
                val ok = handleSoupSet(k, idx, pct)
                send(s, 200, "application/json; charset=utf-8", soupJson(ok).toByteArray())
            }
            method == "POST" && path == "/api/soup/miyeok_timer" -> {
                val action = q("action") ?: "start"
                synchronized(lock) {
                    soups["miyeok"]?.miyeokCookEndAt =
                        if (action == "cancel") 0L else System.currentTimeMillis() + 120L * 60_000L
                }
                send(s, 200, "application/json; charset=utf-8", soupJson(true).toByteArray())
            }
            method == "POST" && path == "/api/soup/rice_delete" -> {
                val idx = q("i")?.toIntOrNull() ?: -1
                val ok = synchronized(lock) {
                    if (idx !in ricePots.indices) false
                    else {
                        val prevPots = ricePots.map { it.copy() }
                        undoSnapshots["rice"] = {
                            ricePots.clear(); ricePots.addAll(prevPots)
                        }
                        ricePots.removeAt(idx)
                        if (ricePots.isEmpty()) ricePots.add(RicePot(0.0, 0, true))
                        true
                    }
                }
                send(s, 200, "application/json; charset=utf-8", soupJson(ok).toByteArray())
            }
            method == "POST" && path == "/api/soup/rice_done" -> {
                val ok = synchronized(lock) {
                    val prevPots = ricePots.map { it.copy() }
                    val prevCook = riceCooking.toList()
                    val prevDone = riceDoneAt
                    undoSnapshots["rice"] = {
                        ricePots.clear(); ricePots.addAll(prevPots)
                        riceCooking.clear(); riceCooking.addAll(prevCook)
                        riceDoneAt = prevDone
                    }
                    if (riceCooking.isNotEmpty()) riceCooking.removeAt(0)
                    ricePots.removeAll { it.placeholder && it.amt <= 0.001 }
                    ricePots.add(RicePot(17.0, 0, false))
                    riceDoneAt = System.currentTimeMillis()
                    true
                }
                send(s, 200, "application/json; charset=utf-8", soupJson(ok).toByteArray())
            }
            method == "POST" && path == "/api/rice/start" -> {
                val pots = q("pots")?.toDoubleOrNull() ?: -1.0
                val ok = synchronized(lock) {
                    if (pots < 0.0 || pots > 20.0) false
                    else {
                        val prevPots = ricePots.map { it.copy() }
                        undoSnapshots["rice"] = {
                            ricePots.clear(); ricePots.addAll(prevPots)
                        }
                        val oldEmpties = ricePots.filter { !it.placeholder && it.amt <= 0.001 }.map { it.copy() }
                        val tenths = (pots * 10).roundToInt()
                        val full = tenths / 10
                        val rem = tenths % 10
                        ricePots.clear()
                        ricePots.addAll(oldEmpties)
                        if (rem > 0) ricePots.add(RicePot(rem / 10.0 * 17.0))
                        repeat(full) { ricePots.add(RicePot(17.0)) }
                        if (ricePots.isEmpty()) ricePots.add(RicePot(0.0, 0, true))
                        true
                    }
                }
                send(s, 200, "application/json; charset=utf-8", soupJson(ok).toByteArray())
            }
            method == "POST" && path == "/api/soup/undo" -> {
                val key = q("key").orEmpty()
                val ok = synchronized(lock) {
                    val fn = undoSnapshots.remove(key)
                    if (fn != null) { fn(); true } else false
                }
                send(s, 200, "application/json; charset=utf-8", soupJson(ok).toByteArray())
            }
            method == "POST" && path == "/api/say" -> {
                val t = q("text")?.trim().orEmpty()
                send(s, 200, "application/json", "{\"ok\":${t.isNotEmpty()}}".toByteArray())
            }
            path == "/api/announce/menu" -> {
                synchronized(lock) {
                    if (method == "POST") {
                        menuShortOn = when (q("on")) {
                            "1", "true" -> true
                            "0", "false" -> false
                            else -> !menuShortOn
                        }
                    }
                }
                val body = if (method == "POST") "{\"ok\":true,\"on\":$menuShortOn}" else "{\"on\":$menuShortOn}"
                send(s, 200, "application/json", body.toByteArray())
            }
            path == "/api/tts/rate" -> {
                synchronized(lock) {
                    if (method == "POST") {
                        q("rate")?.toFloatOrNull()?.let { ttsRate = it.coerceIn(0.5f, 2.0f) }
                    }
                }
                val body = if (method == "POST") "{\"ok\":true,\"rate\":${"%.2f".format(java.util.Locale.US, ttsRate)}}"
                else "{\"rate\":${"%.2f".format(java.util.Locale.US, ttsRate)}}"
                send(s, 200, "application/json", body.toByteArray())
            }
            method == "GET" && path == "/api/tts" -> {
                send(s, 200, "audio/wav", ByteArray(44))
            }
            else -> send(s, 404, "text/plain", "not found".toByteArray())
        }
    }

    private fun handleSoupOpen(key: String): Boolean = synchronized(lock) {
        if (key == "rice") {
            val prevCook = riceCooking.toList()
            undoSnapshots["rice"] = {
                riceCooking.clear(); riceCooking.addAll(prevCook)
            }
            riceCooking.add(System.currentTimeMillis() + 40L * 60_000L)
            return true
        }
        val st = soups[key] ?: return false
        val prevVats = st.vats.map { it.copy() }
        val prevTimer = st.miyeokCookEndAt
        undoSnapshots[key] = {
            st.vats.clear(); st.vats.addAll(prevVats)
            st.miyeokCookEndAt = prevTimer
        }
        val nextBatch = (st.vats.maxOfOrNull { it.batch } ?: -1) + 1
        st.vats.removeAll { it.amt <= 0.001 }
        st.vats.add(Vat("1/4", st.pot * 0.4, st.pot * 0.4, nextBatch))
        st.vats.add(Vat("1/2", st.pot * 0.6, st.pot * 0.6, nextBatch))
        if (key == "miyeok") st.miyeokCookEndAt = 0L
        true
    }

    private fun handleSoupSet(key: String, idx: Int, pct: Int): Boolean = synchronized(lock) {
        if (pct !in 0..100) return false
        if (key == "rice") {
            if (idx !in ricePots.indices) return false
            val prevPots = ricePots.map { it.copy() }
            undoSnapshots["rice"] = {
                ricePots.clear(); ricePots.addAll(prevPots)
            }
            ricePots[idx].amt = 17.0 * pct / 100.0
            ricePots[idx].placeholder = false
            return true
        }
        val st = soups[key] ?: return false
        if (idx !in st.vats.indices) return false
        val prevVats = st.vats.map { it.copy() }
        undoSnapshots[key] = {
            st.vats.clear(); st.vats.addAll(prevVats)
        }
        st.vats[idx].amt = st.vats[idx].cap * pct / 100.0
        true
    }

    private fun noticeJson(): String = synchronized(lock) {
        JSONObject()
            .put("ok", true)
            .put("text", noticeText)
            .put("updatedAt", noticeUpdatedAt)
            .toString()
    }

    private fun todosJson(): String = synchronized(lock) {
        val arr = JSONArray()
        todos.forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("text", t.text)
                    .put("status", t.status)
                    .put("createdAt", t.createdAt)
                    .put("updatedAt", t.updatedAt)
                    .put("tomorrowUntil", 0L)
            )
        }
        JSONObject().put("ok", true).put("items", arr).toString()
    }

    private fun soupJson(okFlag: Boolean? = null): String = synchronized(lock) {
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        soups.values.forEach { st ->
            val v = st.vats
            val multi = v.map { it.batch }.distinct().size > 1
            val newest = v.maxOfOrNull { it.batch } ?: 0
            val nowIdx = v.indexOfFirst { it.amt > 0.001 }
            val lastVat = v.lastOrNull()
            val others = v.dropLast(1).sumOf { it.amt }
            val low = lastVat != null && others <= 0.001 && (lastVat.amt / lastVat.cap * 100.0 <= st.alertPct + 0.001)
            val va = JSONArray()
            v.forEachIndexed { i, x ->
                val pre = if (!multi) "" else if (x.batch == newest) "새 " else "남은 "
                val suffix = when {
                    i == nowIdx -> " · 지금"
                    x.amt <= 0.001 -> " · 다 씀"
                    else -> ""
                }
                va.put(
                    JSONObject()
                        .put("i", i)
                        .put("size", x.size)
                        .put("pct", (x.amt / x.cap * 100.0).roundToInt().coerceIn(0, 100))
                        .put("serv", x.amt)
                        .put("cap", x.cap)
                        .put("now", i == nowIdx)
                        .put("label", pre + x.size + suffix)
                )
            }
            arr.put(
                JSONObject()
                    .put("key", st.key)
                    .put("kind", "soup")
                    .put("name", st.name)
                    .put("ready", true)
                    .put("started", true)
                    .put("remain", v.sumOf { it.amt }.roundToInt())
                    .put("pot", st.pot)
                    .put("alertPct", st.alertPct)
                    .put("unit", st.unit)
                    .put("action", st.action)
                    .put("say", st.say)
                    .put("low", low)
                    .put("vats", va)
                    .put("miyeokCookEndAt", if (st.key == "miyeok") st.miyeokCookEndAt else 0L)
            )
        }

        // 공기밥 카드
        val perPot = 17
        val remainBowls = ricePots.sumOf { it.amt }
        val cookingMins = riceCooking.map { kotlin.math.ceil(((it - now) / 60_000.0).coerceAtLeast(1.0)).toInt() }
        val doneMin = if (riceDoneAt > 0L && now >= riceDoneAt) ((now - riceDoneAt) / 60_000L).toInt() else -1
        val cookerPhase = when {
            cookingMins.isNotEmpty() -> "cooking"
            doneMin >= 0 -> "warming"
            else -> "idle"
        }
        val cookerStatus = when (cookerPhase) {
            "cooking" -> "취사중"
            "warming" -> "보온중"
            else -> "대기중"
        }
        val usedTodayBowls = ricePots.sumOf { it.sold }.coerceAtLeast(8)
        val potDetails = JSONArray()
        ricePots.forEachIndexed { idx, rp ->
            potDetails.put(
                JSONObject()
                    .put("i", idx)
                    .put("pct", (rp.amt / perPot * 100.0).roundToInt().coerceIn(0, 100))
                    .put("bowls", rp.amt.roundToInt().coerceAtLeast(0))
                    .put("sold", rp.sold)
                    .put("placeholder", rp.placeholder)
            )
        }
        val advLow = remainBowls < 14 && riceCooking.isEmpty()
        val riceObj = JSONObject()
            .put("key", "rice")
            .put("kind", "rice")
            .put("name", "공기밥")
            .put("ready", true)
            .put("started", true)
            .put("perPot", perPot)
            .put("cookMin", 40)
            .put("unit", "공기")
            .put("say", "밥 지으세요")
            .put("weekend", false)
            .put("avgBowls", 68)
            .put("avgPots", 4.0)
            .put("usedToday", usedTodayBowls)
            .put("usedPots", (usedTodayBowls.toDouble() / perPot * 10.0).roundToInt() / 10.0)
            .put("cookerPhase", cookerPhase)
            .put("cookerStatus", cookerStatus)
            .put("cookerCooking", cookerPhase == "cooking")
            .put("cookerSince", if (cookerPhase == "warming") riceDoneAt else 0L)
            .put("cookerRemainMin", if (cookerPhase == "cooking") cookingMins.first() else -1)
            .put("cookerWarmMin", if (cookerPhase == "warming") doneMin else -1)
            .put("cookerUpdatedAt", now)
            .put("remain", remainBowls.roundToInt())
            .put("potsNow", (remainBowls / perPot * 10.0).roundToInt() / 10.0)
            .put("pots", JSONArray(ricePots.map { (it.amt / perPot * 100.0).roundToInt().coerceIn(0, 100) }))
            .put("potBowls", JSONArray(ricePots.map { it.amt.roundToInt().coerceAtLeast(0) }))
            .put("potDetails", potDetails)
            .put("pendingOrders", 0)
            .put("cooking", JSONArray(cookingMins))
            .put("riceDoneAt", riceDoneAt)
            .put("riceDoneMin", doneMin)
            .put("toClose", 38)
            .put("runOut", if (remainBowls < 14) 28 else 55)
            .put("low", advLow)
            .put("adviceLevel", if (advLow) "warn" else "ok")
            .put("adviceSay", if (advLow) "지금 지으세요" else "밥 나올 때까지 버틸 수 있어요")
            .put("adviceWhy", "솥에 ${remainBowls.roundToInt()}공기")
            .put("closed", false)
        arr.put(riceObj)

        val root = JSONObject()
            .put("items", arr)
            .put("now", now)
            .put("stats", JSONObject().put("totalSales", todaySales).put("count", 42))
        if (okFlag != null) root.put("ok", okFlag)
        root.toString()
    }

    /** 미리보기 전용 발주 추천 샘플 응답 (실기기/Release 빌드에서는 절대 호출되지 않음) */
    fun mockBaljuApi(action: String): JSONObject {
        val list = JSONArray()
            .put(JSONObject().put("name", "표고").put("line", "표고 1박스").put("daysSince", 5).put("cycle", 4).put("status", "주기 지남").put("category", "신선"))
            .put(JSONObject().put("name", "바지락살").put("line", "바지락살 2kg").put("daysSince", 4).put("cycle", 4).put("status", "오늘쯤").put("category", "신선"))
            .put(JSONObject().put("name", "대파(깐것)").put("line", "대파 2단").put("daysSince", 3).put("cycle", 3).put("status", "오늘쯤").put("category", "신선"))
            .put(JSONObject().put("name", "두부").put("line", "판두부 3판").put("daysSince", 2).put("cycle", 2).put("status", "오늘쯤").put("category", "신선"))
            .put(JSONObject().put("name", "참기름").put("line", "참기름 1통").put("daysSince", 14).put("cycle", 14).put("status", "오늘쯤").put("category", "공산품"))
        val upcoming = JSONArray()
            .put(JSONObject().put("name", "백오이").put("line", "백오이 1봉").put("daysSince", 3).put("cycle", 4).put("status", "곧 필요").put("category", "신선"))
            .put(JSONObject().put("name", "국산 양파").put("line", "국산 양파 1망").put("daysSince", 5).put("cycle", 7).put("status", "곧 필요").put("category", "신선"))
        val suppliers = JSONArray()
            .put(JSONObject().put("name", "드림푸드").put("phone", "010-0000-1234"))
            .put(JSONObject().put("name", "강릉두부유통").put("phone", "010-0000-5678"))
        return when (action) {
            "recommend", "analyze" -> JSONObject()
                .put("ok", true)
                .put("list", list)
                .put("upcoming", upcoming)
                .put("seasonal", JSONArray())
            "pending" -> JSONObject().put("ok", true).put("queue", JSONArray())
            "suppliers" -> JSONObject().put("ok", true).put("suppliers", suppliers)
            "history" -> JSONObject().put("ok", true).put(
                "values",
                JSONArray()
                    .put(JSONArray().put("날짜").put("품목"))
                    .put(JSONArray().put("2026-11-10").put("표고 1박스, 바지락살 2kg, 대파 2단, 판두부 3판, 백오이 1봉, 국산 양파 1망, 곱슬이콩나물 2봉, 참기름 1통"))
                    .put(JSONArray().put("2026-11-15").put("표고 1박스, 바지락살 2kg, 대파 2단, 판두부 3판, 백오이 1봉, 국산 양파 1망, 곱슬이콩나물 2봉, 참기름 1통"))
                    .put(JSONArray().put("2026-11-20").put("표고 1박스, 바지락살 2kg, 대파 2단, 판두부 3판, 백오이 1봉, 국산 양파 1망, 곱슬이콩나물 2봉, 참기름 1통"))
                    .put(JSONArray().put("2026-11-25").put("표고 1박스, 바지락살 2kg, 대파 2단, 판두부 3판, 곱슬이콩나물 2봉, 생새우살 91/110 1박스"))
                    .put(JSONArray().put("2026-11-28").put("표고 1박스, 바지락살 2kg, 대파 2단, 생새우살 91/110 1박스"))
                    .put(JSONArray().put("2026-11-29").put("판두부 3판, 생새우살 91/110 1박스"))
            )
            else -> JSONObject().put("ok", true)
        }
    }

    private fun readAssetBytes(name: String): ByteArray? = runCatching {
        appCtx?.assets?.open(name)?.use { it.readBytes() }
    }.getOrNull()

    private fun send(sock: Socket, code: Int, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\n" +
            "Content-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply {
            write(head.toByteArray())
            write(body)
            flush()
        }
    }
}

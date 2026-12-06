package com.chodang.servemark

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 주방 태블릿용 아주 작은 웹 서버 (매장 와이파이 안에서만, 포트 8080).
 *  GET  /             → 주방 화면 (assets/kds.html)
 *  GET  /staff        → 직원 앱 하이브리드 화면 (config/staff.html, 5분 자동 갱신)
 *  GET  /api/state    → 주문표 JSON
 *  POST /api/cook?id= → 조리완료
 *  POST /api/undo?id= → 되돌리기
 *  GET  /api/announce?since= → 직원 폰: 새 방송 문장 (없으면 25초까지 기다림)
 *  GET  /say           → 사장님 폰용 직접 방송 화면
 *  POST /api/say?text= → 직접 방송 (홈미니 + 직원 폰)
 *  GET  /api/soup      → 국·공기밥 남은 양
 *  POST /api/soup/open?key= → 국 조리완료(+1배치) / key=rice 면 새로 지음(40분 뒤 +1솥)
 *  POST /api/soup/rice_done → 스마트 플러그 보온 전환 시 짓는 중인 밥 1솥 즉시 완료
 *  POST /api/soup/undo?key= → 방금 누른 것 되돌리기 (15초 안)
 *  POST /api/rice/start?pots= → 아침 시작 밥 솥 수
 *  POST /api/soup/set?key=&i=&pct= → 직원이 바트/솥 남은 % 를 고침
 *  GET  /api/busy      → 포스 혼잡 상태 (5분/10분 그릇 수)
 *  GET/POST /api/announce/menu → 신규주문 메뉴 첫 글자 읽기 토글
 *  POST /api/log?app=&msg= → 다른 앱(간판·주방·알림) 원격 로그 접수
 *  GET  /api/tts?text=&voice= → 고급 여성 TTS 오디오 프록시 + 메모리 LRU 캐시
 */
class KdsServer(
    context: Context,
    private val kitchen: Kitchen,
    private val announcer: Announcer,
    private val soup: Soup,
    private val busy: BusyMonitor,
    private val getMenu: () -> Boolean,
    private val setMenu: (Boolean) -> Unit,
    private val getShorts: () -> String,
    private val setShorts: (String) -> Boolean,
    private val getTtsRate: () -> Float = { 1.2f },
    private val setTtsRate: (Float) -> Unit = {},
    private val voiceOrder: VoiceOrderRunner? = null,
    private val tablet: TabletHub? = null,
    private val onChange: () -> Unit
) {
    private val pinStore = PinStore(context)


    companion object {
        const val PORT = 8080
        private const val TTS_CACHE_MAX_ITEMS = 40
        private const val TTS_CACHE_MAX_BYTES = 8 * 1024 * 1024
        private const val TTS_ITEM_MAX_BYTES = 2 * 1024 * 1024
        private const val TTS_TOTAL_BUDGET_MS = 6000L
        private const val TTS_OWN_BUDGET_MS = 3500L   // 포스기 자체 음성 엔진으로 만드는 시간 (넘으면 PC 음성 서버로)
        private const val WALKIE_MAX_CLIPS = 10
        private const val WALKIE_MAX_BYTES = 512 * 1024
        private val TTS_UPSTREAMS = listOf("http://127.0.0.1:8880/tts", "http://192.168.0.95:8880/tts")
    }

    private data class CachedAudio(val contentType: String, val bytes: ByteArray)

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var server: ServerSocket? = null
    @Volatile private var httpPool: ThreadPoolExecutor? = null
    private val posTts by lazy { PosTts(app) }
    private val ttsCache = LinkedHashMap<String, CachedAudio>(TTS_CACHE_MAX_ITEMS, 0.75f, true)
    private var ttsCacheBytes = 0
    private val ttsInFlight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<CachedAudio?>>()
    private val walkieClips = LinkedHashMap<String, ByteArray>(12, 0.75f, false)

    /** 워키토키 실시간(온에어) 방송: 말하는 동안 소리 조각(PCM 16kHz 16bit 모노)이 계속 쌓이고, 받는 쪽이 조각 번호로 이어서 가져간다 */
    private class LiveStream(val id: String) {
        val chunks = ArrayList<ByteArray>()
        @Volatile var ended = false
        @Volatile var cancelled = false
        val created = System.currentTimeMillis()
    }
    private val liveStreams = LinkedHashMap<String, LiveStream>()
    private val liveLock = Object()
    private val todos = TodoStore(app)
    private val haControl = HaControl(app)
    private val dashPrefs = app.getSharedPreferences("kds_dash", Context.MODE_PRIVATE)
    @Volatile private var lastCallOwnerAt = 0L
    @Volatile private var dashTofuTemp = ""
    @Volatile private var dashTofuAt = 0L
    @Volatile private var dashCookerStatus = ""
    @Volatile private var dashWeatherToday = ""
    @Volatile private var dashWeatherTodayTemp = ""
    @Volatile private var dashWeather = ""
    @Volatile private var dashWeatherTemp = ""
    @Volatile private var dashWeatherAfter = ""
    @Volatile private var dashWeatherAfterTemp = ""
    @Volatile private var weatherFetchAt = 0L
    @Volatile private var weatherFetching = false

    init {
        val savedAt = dashPrefs.getLong("tofu_at", 0L)
        val savedTemp = dashPrefs.getString("tofu_temp", "").orEmpty().trim()
        if (savedTemp.isNotEmpty() && savedAt > 0L && System.currentTimeMillis() - savedAt <= 12 * 3600_000L) {
            dashTofuTemp = savedTemp
            dashTofuAt = savedAt
        }
    }

    private fun soupJsonWithStats(): String {
        val obj = org.json.JSONObject(soup.json())
        obj.put("stats", kitchen.statsJson())
        return obj.toString()
    }

    private fun refreshWeatherIfDue() {
        val now = System.currentTimeMillis()
        if (weatherFetching || now - weatherFetchAt < 15 * 60_000L) return
        weatherFetching = true
        thread(name = "kds-weather", isDaemon = true) {
            try {
                val url = "https://api.open-meteo.com/v1/forecast?latitude=37.46&longitude=126.95&hourly=temperature_2m,precipitation_probability,weathercode&timezone=Asia%2FSeoul&forecast_days=3"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3000
                    readTimeout = 3000
                }
                val body = try {
                    if (conn.responseCode != 200) return@thread
                    conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                } finally {
                    conn.disconnect()
                }
                val root = org.json.JSONObject(body)
                val hourly = root.optJSONObject("hourly") ?: return@thread
                val times = hourly.optJSONArray("time") ?: return@thread
                val temps = hourly.optJSONArray("temperature_2m") ?: return@thread
                val probs = hourly.optJSONArray("precipitation_probability") ?: return@thread
                val codes = hourly.optJSONArray("weathercode") ?: return@thread

                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                fun summarizeDay(dayOffset: Int, prefixLabel: String): Pair<String, String> {
                    val cal = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, dayOffset) }
                    val dayPrefix = fmt.format(cal.time)
                    var maxT = -99.0
                    var minT = 99.0
                    var rainHour = -1
                    var snowHour = -1
                    var cloudy = false
                    for (i in 0 until times.length()) {
                        val ts = times.optString(i)
                        if (!ts.startsWith(dayPrefix)) continue
                        val hr = ts.substringAfter("T").substringBefore(":").toIntOrNull() ?: continue
                        val t = temps.optDouble(i, 0.0)
                        if (t > maxT) maxT = t
                        if (t < minT) minT = t
                        if (hr in 6..22) {
                            val code = codes.optInt(i, 0)
                            val prob = probs.optInt(i, 0)
                            val isSnow = code in 71..77 || code == 85 || code == 86
                            val isRain = code in 51..67 || code in 80..82 || code in 95..99 || prob >= 50
                            if (isSnow && snowHour < 0) snowHour = hr
                            else if (isRain && rainHour < 0) rainHour = hr
                            if (code in 2..48) cloudy = true
                        }
                    }
                    val tempRange = if (maxT > -50 && minT < 60) "${kotlin.math.round(minT).toInt()}~${kotlin.math.round(maxT).toInt()}°C" else ""
                    val desc = when {
                        snowHour >= 0 -> "${prefixLabel}${snowHour}시부터 눈"
                        rainHour >= 0 -> "${prefixLabel}${rainHour}시부터 비"
                        cloudy -> "${prefixLabel}구름·흐림"
                        else -> "${prefixLabel}맑음"
                    }
                    return desc to tempRange
                }

                val (tDesc, tTemp) = summarizeDay(0, "")
                val (tmDesc, tmTemp) = summarizeDay(1, "내일 ")
                val (aDesc, aTemp) = summarizeDay(2, "")
                dashWeatherToday = tDesc
                dashWeatherTodayTemp = tTemp
                dashWeather = tmDesc
                dashWeatherTemp = tmTemp
                dashWeatherAfter = aDesc
                dashWeatherAfterTemp = aTemp
                weatherFetchAt = System.currentTimeMillis()
            } catch (_: Exception) {
            } finally {
                weatherFetching = false
            }
        }
    }

    private fun stateJson(): String {
        refreshWeatherIfDue()
        val obj = org.json.JSONObject(kitchen.json { tablet?.memoTexts(it).orEmpty() })
        obj.put("notice", todos.getNotice())
        obj.put("todos", org.json.JSONObject(todos.listJson()).optJSONArray("items") ?: org.json.JSONArray())
        obj.put("soup", org.json.JSONObject(soup.json()))
        val now = System.currentTimeMillis()
        val tofuValid = dashTofuTemp.isNotEmpty() && (dashTofuAt == 0L || now - dashTofuAt <= 12 * 3600_000L)
        obj.put("dash", org.json.JSONObject()
            .put("weatherToday", dashWeatherToday)
            .put("weatherTodayTemp", dashWeatherTodayTemp)
            .put("weather", dashWeather)
            .put("weatherTemp", dashWeatherTemp)
            .put("weatherAfter", dashWeatherAfter)
            .put("weatherAfterTemp", dashWeatherAfterTemp)
            .put("tofuTemp", if (tofuValid) dashTofuTemp else "")
            .put("tofuUpdatedAt", if (tofuValid) dashTofuAt else 0L)
            .put("cooker", soup.cookerStatus().ifEmpty { dashCookerStatus }))
        obj.put("recentServed", kitchen.recentServedJson(now))
        tablet?.let {
            obj.put("tabletAlerts", it.alertsJson())
            obj.put("tabletSummary", it.summaryJson(now))
        }
        return obj.toString()
    }

    /**
     * 자가진단 신호등 (사장님 앱 상단 칩): 포스 화면·직원 폰·태블릿·밥솥/온도 신호.
     * level: ok(초록) / warn(노랑) / bad(빨강) / idle(회색, 영업시간 밖이거나 해당 없음)
     */
    private fun healthJson(): String {
        val now = System.currentTimeMillis()
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        val minute = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val business = cal.get(java.util.Calendar.DAY_OF_WEEK) != java.util.Calendar.MONDAY && minute in (8 * 60 + 30)..(15 * 60)
        // 영업시간 밖에는 경고를 내지 않음 (회색)
        fun lv(level: String) = if (!business && (level == "warn" || level == "bad")) "idle" else level
        fun chip(key: String, label: String, level: String, text: String) =
            org.json.JSONObject().put("key", key).put("label", label).put("level", lv(level)).put("text", text)
        val chips = org.json.JSONArray()

        // 1) 포스 화면: 테이블 화면을 마지막으로 읽은 뒤 몇 분 지났는지 (잠깐 다른 화면은 정상)
        val sc = ServeService.instance?.healthScanJson()
        if (sc == null) {
            chips.put(chip("pos", "포스 화면", "bad", "서빙매니저가 포스 화면을 읽지 못하고 있어요"))
        } else if (sc.optBoolean("live")) {
            chips.put(chip("pos", "포스 화면", "ok", ""))
        } else {
            val min = ((now - sc.optLong("lastLiveAt", now)) / 60_000L).toInt().coerceAtLeast(0)
            val why = when {
                !sc.optBoolean("targetVisible") -> "포스기가 이지포스 화면이 아니에요"
                sc.optBoolean("stale") -> "화면 읽기가 멈췄어요"
                else -> "포스기가 테이블 화면이 아니에요"
            }
            val level = if (min >= 10) "bad" else if (min >= 3) "warn" else "ok"
            chips.put(chip("pos", "포스 화면", level, if (level == "ok") "" else "$why (${min}분째)"))
        }

        // 2) 방송을 받는 폰(직원·KDS·사장님 폰)
        val phones = announcer.phonesOnline()
        chips.put(chip("phones", "직원 폰 ${phones}대", if (phones == 0) "bad" else "ok",
            if (phones == 0) "방송을 받고 있는 폰이 없어요" else unnamedNote(announcer.unnamedOnline())))

        // 3) 손님 태블릿
        val th = tablet?.healthJson(now)
        val taken = th?.optInt("taken") ?: 0
        val online = th?.optInt("online") ?: 0
        if (th == null || taken == 0) {
            chips.put(chip("tablets", "태블릿", "idle", ""))
        } else {
            val off = th.optJSONArray("offline") ?: org.json.JSONArray()
            val lines = (0 until off.length()).take(3).map { i ->
                val o = off.getJSONObject(i)
                val m = (o.optInt("sec") / 60).coerceAtLeast(1)
                "${o.optInt("no")}호가 ${m}분째 응답 없음"
            }
            val level = if (online == taken) "ok" else if (online == 0) "bad" else "warn"
            chips.put(chip("tablets", "태블릿 $online/$taken", level, lines.joinToString(", ")))
        }

        // 4) 밥솥·두부 온도 신호(HA): 가장 최근 신호가 얼마나 오래됐는지
        val ages = listOf(dashTofuAt, soup.cookerStatusAt()).filter { it > 0L }.map { now - it }
        if (ages.isEmpty()) {
            chips.put(chip("signals", "밥솥·온도", "idle", ""))
        } else {
            val min = ((ages.minOrNull() ?: 0L) / 60_000L).toInt()
            val level = if (min >= 180) "bad" else if (min >= 60) "warn" else "ok"
            chips.put(chip("signals", "밥솥·온도", level, if (level == "ok") "" else "온도·밥솥 신호가 ${min}분째 없어요"))
        }
        return org.json.JSONObject().put("at", now).put("business", business).put("chips", chips).toString()
    }

    private fun createHttpPool(): ThreadPoolExecutor {
        val seq = AtomicInteger(1)
        val factory = ThreadFactory { r ->
            Thread(r, "kds-http-${seq.getAndIncrement()}").apply { isDaemon = true }
        }
        // 방송 대기(롱폴링)가 요청 하나당 스레드를 25초씩 잡으므로, 스레드를 처음부터 넉넉히(필요할 때만 만들어짐).
        // (코어<최대+대기줄 구조는 줄이 꽉 차야 스레드가 늘어 다른 요청이 줄 서서 멈춤)
        return ThreadPoolExecutor(
            48,
            48,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
            factory
        ).apply { allowCoreThreadTimeOut(true) }
    }

    @Volatile private var running = false
    private var todoThread: Thread? = null

    fun start() {
        if (server != null) return
        running = true
        val pool = createHttpPool().also { httpPool = it }
        // 예약·반복 할 일: 30초마다 확인해서 때가 되면 '오늘 할 일'로 올리고 음성 알림
        todoThread = thread(name = "todo-scheduler", isDaemon = true) {
            while (running && !Thread.currentThread().isInterrupted) {
                runCatching {
                    todos.tickSchedules().forEach { t ->
                        announcer.say("새 할 일, ${t.take(80)}", mini = false, phones = true, target = "phones", kind = "todo")
                    }
                }
                try { Thread.sleep(30_000L) } catch (_: InterruptedException) { break }
            }
        }
        thread(name = "kds-server", isDaemon = true) {
            var attempt = 0
            while (server == null && attempt < 5) {
                try {
                    val s = ServerSocket().apply {
                        reuseAddress = true
                        bind(java.net.InetSocketAddress(PORT))
                    }.also { server = it }
                    Diag.add("주방 화면 서버 시작 (포트 $PORT)")
                    while (!s.isClosed) {
                        val c = try { s.accept() } catch (_: SocketException) { break }
                        try {
                            pool.execute { runCatching { handle(c) } }
                        } catch (_: RejectedExecutionException) {
                            runCatching {
                                c.use { sock ->
                                    sock.soTimeout = 1000
                                    send(sock, 503, "text/plain", "busy".toByteArray())
                                }
                            }
                        }
                    }
                    break
                } catch (e: Exception) {
                    attempt++
                    Diag.add("주방 화면 서버 오류($attempt): ${e.message}")
                    server = null
                    if (attempt < 5) runCatching { Thread.sleep(2000) }
                }
            }
        }
    }

    fun stop() {
        running = false
        todoThread?.interrupt()
        todoThread = null
        runCatching { server?.close() }
        server = null
        runCatching { httpPool?.shutdownNow() }
        httpPool = null
    }

    private fun handle(c: Socket) = c.use { sock ->
        sock.soTimeout = 10_000
        val bis = BufferedInputStream(sock.getInputStream())
        val first = readHttpLine(bis) ?: return@use
        var contentLength = 0
        while (true) {
            val l = readHttpLine(bis) ?: break
            if (l.isEmpty()) break
            if (l.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = l.substringAfter(':').trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
        }
        val parts = first.split(" ")
        val method = parts.getOrNull(0) ?: ""
        val target = parts.getOrNull(1) ?: "/"
        val path = target.substringBefore('?')
        val id = Regex("id=(\\d+)").find(target)?.groupValues?.get(1)?.toLongOrNull()

        fun q(name: String) = Regex("[?&]$name=([^&]*)").find(target)?.groupValues?.get(1)
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        when {
            method == "GET" && (path == "/" || path == "/index.html") -> {
                RemoteConfig.refreshIfDue()
                send(sock, 200, "text/html; charset=utf-8", RemoteConfig.kdsHtml())
            }
            method == "GET" && (path == "/staff" || path == "/staff.html") -> {
                RemoteConfig.refreshIfDue()
                send(sock, 200, "text/html; charset=utf-8", RemoteConfig.staffHtml())
            }
            method == "GET" && path == "/api/floor/layout" ->
                send(sock, 200, "application/json; charset=utf-8", (ServeService.instance?.floorLayoutJson() ?: "{\"tables\":[]}").toByteArray())
            method == "GET" && path == "/api/floor/state" ->
                send(sock, 200, "application/json; charset=utf-8", (ServeService.instance?.floorStateJson() ?: "{\"live\":false,\"tables\":[]}").toByteArray())
            method == "GET" && path == "/api/health" ->
                send(sock, 200, "application/json; charset=utf-8", healthJson().toByteArray())
            method == "GET" && path == "/api/state" ->
                send(sock, 200, "application/json; charset=utf-8", stateJson().toByteArray())
            method == "GET" && path == "/api/recipes" ->
                send(sock, 200, "application/json; charset=utf-8", RemoteConfig.recipesJson())
            method == "GET" && path == "/api/notice" ->
                send(sock, 200, "application/json; charset=utf-8", todos.getNoticeJson().toByteArray())
            method == "POST" && path == "/api/notice" ->
                send(sock, 200, "application/json; charset=utf-8", todos.setNotice(q("text").orEmpty()).toByteArray())
            method == "POST" && path == "/api/dash" -> {
                q("tofu")?.trim()?.let {
                    if (it.isNotEmpty()) {
                        val now = System.currentTimeMillis()
                        dashTofuTemp = it
                        dashTofuAt = now
                        dashPrefs.edit().putString("tofu_temp", it).putLong("tofu_at", now).apply()
                    }
                }
                val cookerQ = q("cooker")?.trim().orEmpty()
                val powerQ = q("power")?.trim()?.toDoubleOrNull()
                if (cookerQ.isNotEmpty() || powerQ != null) {
                    val resolved = soup.updateCookerStatus(cookerQ, powerQ)
                    if (resolved.isNotEmpty()) dashCookerStatus = resolved
                }
                send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
            }
            method == "POST" && path == "/api/dash/refresh" -> {
                weatherFetchAt = 0L
                refreshWeatherIfDue()
                RemoteConfig.refreshIfDue()
                Diag.add("대시보드 수동 새로고침 요청")
                thread(name = "dash-ha-refresh", isDaemon = true) {
                    runCatching {
                        val conn = (URL("http://192.168.0.45/api/webhook/chodang_dash_refresh").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 2000
                            readTimeout = 2000
                        }
                        try { conn.responseCode } finally { conn.disconnect() }
                    }
                }
                send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
            }
            method == "POST" && path == "/api/call_owner" -> {
                val now = System.currentTimeMillis()
                val left = ((30_000L - (now - lastCallOwnerAt)) / 1000L).toInt()
                if (left > 0) {
                    send(sock, 200, "application/json", "{\"ok\":false,\"cooldownSec\":$left}".toByteArray())
                } else {
                    lastCallOwnerAt = now
                    Diag.add("주방 → 사장님 호출")
                    announcer.say("주방에서 사장님을 호출했습니다. 빨리 내려오세요.", mini = false, phones = true, target = "owner", kind = "owner")
                    send(sock, 200, "application/json", "{\"ok\":true,\"cooldownSec\":30}".toByteArray())
                }
            }
            method == "POST" && path == "/api/cook" && id != null -> {
                val latch = java.util.concurrent.CountDownLatch(1)
                main.post {
                    val table = kitchen.cook(id, System.currentTimeMillis())
                    Diag.add("주방 조리완료: $id${if (table != null) " ($table)" else ""}")
                    if (table != null) {
                        val msg = formatTableReadyMsg(table)
                        announcer.say(msg, mini = false, phones = true, target = "server", kind = "ready")
                    }
                    onChange()
                    latch.countDown()
                }
                runCatching { latch.await(1000, java.util.concurrent.TimeUnit.MILLISECONDS) }
                send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
            }
            method == "POST" && path == "/api/cook_voice" -> {
                val raw = q("data").orEmpty()
                val reqObj = runCatching { org.json.JSONObject(raw) }.getOrNull()
                val table = reqObj?.optString("table", "")?.trim().orEmpty()
                val mode = reqObj?.optString("mode", "all")?.trim().orEmpty().ifEmpty { "all" }
                val menusArr = reqObj?.optJSONArray("menus")
                val menus = mutableListOf<String>()
                if (menusArr != null) {
                    for (i in 0 until menusArr.length()) {
                        menusArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { menus += it }
                    }
                }
                if (table.isEmpty()) {
                    send(sock, 200, "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"테이블 번호가 없습니다.\"}".toByteArray())
                } else {
                    var res: Kitchen.CookVoiceResult? = null
                    val latch = java.util.concurrent.CountDownLatch(1)
                    main.post {
                        val r = kitchen.cookByVoice(table, mode, menus, System.currentTimeMillis())
                        res = r
                        if (r.ok) {
                            Diag.add("음성 조리완료($mode): $table 완료=${r.cookedItems} 남음=${r.remainingItems}")
                            val tblPrefix = formatTablePrefix(table)
                            val serverMsg = when {
                                r.remainingItems.isEmpty() -> formatTableReadyMsg(table)
                                mode == "exclude" && menus.isNotEmpty() -> {
                                    val ex = menus.joinToString(", ") { shortVoiceMenu(it) }
                                    "$tblPrefix, $ex 빼고 음식 나왔습니다."
                                }
                                else -> {
                                    val doneTxt = r.cookedItems.entries.joinToString(", ") { (k, v) ->
                                        if (v > 1) "${shortVoiceMenu(k)} $v" else shortVoiceMenu(k)
                                    }
                                    "$tblPrefix, $doneTxt 나왔습니다."
                                }
                            }
                            announcer.say(serverMsg, mini = false, phones = true, target = "server", kind = "ready")
                            onChange()
                        } else {
                            Diag.add("음성 조리완료 실패($table): ${r.error}")
                        }
                        latch.countDown()
                    }
                    runCatching { latch.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS) }
                    val r = res
                    val out = if (r != null && r.ok) {
                        val rem = r.remainingItems.keys.joinToString(", ") { shortVoiceMenu(it) }
                        org.json.JSONObject()
                            .put("ok", true)
                            .put("partial", r.remainingItems.isNotEmpty())
                            .put("remaining", rem)
                    } else {
                        org.json.JSONObject()
                            .put("ok", false)
                            .put("error", r?.error ?: "처리 시간 초과")
                    }
                    send(sock, 200, "application/json; charset=utf-8", out.toString().toByteArray())
                }
            }
            method == "POST" && path == "/api/undo" && id != null -> {
                val latch = java.util.concurrent.CountDownLatch(1)
                main.post { kitchen.undo(id); Diag.add("주방 되돌리기: $id"); onChange(); latch.countDown() }
                runCatching { latch.await(1000, java.util.concurrent.TimeUnit.MILLISECONDS) }
                send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
            }
            method == "GET" && path == "/api/announce" -> {
                sock.soTimeout = 40_000
                val since = q("since")?.toLongOrNull() ?: -1L
                val ip = sock.inetAddress?.hostAddress ?: "?"
                val res = announcer.poll(since, ip, 25_000, q("dev").orEmpty(), q("role").orEmpty(), q("model").orEmpty(), q("mode").orEmpty(), q("probe") == "1")
                res.put("rate", getTtsRate().toDouble())
                send(sock, 200, "application/json; charset=utf-8", res.toString().toByteArray())
            }
            method == "GET" && path == "/api/diag" -> {
                val appFilter = q("app")
                val limit = q("n")?.toIntOrNull()?.coerceIn(1, 3000) ?: 500
                send(sock, 200, "text/plain; charset=utf-8", (Diag.readLogs(appFilter, limit) +
                    "\n\n마지막 화면 읽기: " + Diag.lastScan).toByteArray())
            }
            method == "POST" && path == "/api/log" -> {
                val appName = q("app")?.trim().orEmpty().ifEmpty { "etc" }.take(20)
                val msgText = q("msg")?.trim().orEmpty().take(500)
                if (msgText.isNotEmpty()) Diag.add(appName, msgText)
                send(sock, 200, "application/json", "{\"ok\":${msgText.isNotEmpty()}}".toByteArray())
            }
            method == "GET" && path == "/api/soup" ->
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().toByteArray())
            method == "GET" && path == "/api/busy" ->
                send(sock, 200, "application/json; charset=utf-8", busy.json().toByteArray())
            method == "GET" && path == "/api/backup/export" -> {
                val json = BackupManager.exportJson(app).toString()
                send(sock, 200, "application/json; charset=utf-8", json.toByteArray())
            }
            method == "POST" && path == "/api/backup/import" -> {
                val bodyStr = if (contentLength in 2..512_000) readExactBytes(bis, contentLength)?.toString(Charsets.UTF_8).orEmpty() else ""
                val (ok, msg) = BackupManager.importJson(app, bodyStr)
                val out = org.json.JSONObject().put("ok", ok).put("message", msg).toString()
                send(sock, 200, "application/json; charset=utf-8", out.toByteArray())
            }
            method == "POST" && path == "/api/soup/open" -> {
                val manual = q("manual") == "1" || q("manual") == "true"
                val ok = q("key")?.let { soup.open(it, manual) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/miyeok_timer" -> {
                val action = q("action") ?: "start"
                val ok = if (action == "cancel") soup.cancelMiyeokTimer() else soup.startMiyeokTimer()
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/rice_done" -> {
                val manual = q("manual") == "1" || q("manual") == "true"
                val ok = soup.finishRiceCook(manual)
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/undo" -> {
                val ok = q("key")?.let { soup.undo(it) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/set" -> {
                val ok = run {
                    val k = q("key"); val i = q("i")?.toIntOrNull()
                    val serv = q("serv")?.toDoubleOrNull(); val p = q("pct")?.toIntOrNull()
                    when {
                        k == null || i == null -> false
                        serv != null -> soup.setServings(k, i, serv)
                        p != null -> soup.set(k, i, p)
                        else -> false
                    }
                }
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/step" -> {
                val ok = run {
                    val k = q("key"); val i = q("i")?.toIntOrNull(); val d = q("delta")?.toIntOrNull()
                    if (k == null || i == null || d == null) false else soup.step(k, i, d)
                }
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/rice_delete" -> {
                val ok = q("i")?.toIntOrNull()?.let { soup.deleteRicePot(it) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/rice/start" -> {
                val ok = q("pots")?.toDoubleOrNull()?.let { soup.riceStart(it) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soupJsonWithStats().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "GET" && path == "/say" ->
                send(sock, 200, "text/html; charset=utf-8", sayPage().toByteArray())
            method == "GET" && path == "/api/pin/status" -> {
                val o = org.json.JSONObject().put("set", pinStore.isSet()).put("lock", pinStore.lockedSeconds())
                send(sock, 200, "application/json; charset=utf-8", o.toString().toByteArray())
            }
            method == "POST" && path == "/api/pin/verify" -> {
                val ok = pinStore.verify(q("pin").orEmpty())
                val o = org.json.JSONObject().put("ok", ok).put("set", pinStore.isSet()).put("lock", pinStore.lockedSeconds())
                send(sock, 200, "application/json; charset=utf-8", o.toString().toByteArray())
            }
            method == "POST" && path == "/api/pin/set" -> {
                val err = pinStore.set(q("pin").orEmpty(), q("old").orEmpty())
                val o = org.json.JSONObject().put("ok", err == null).put("error", err ?: "")
                send(sock, 200, "application/json; charset=utf-8", o.toString().toByteArray())
            }
            method == "POST" && path == "/api/say" -> {
                val t = q("text")?.trim().orEmpty().take(200)
                val to = q("to") ?: "both"   // both / mini / phones / owner / server
                if (t.isNotEmpty()) {
                    when (to) {
                        "owner" -> announcer.say(t, mini = false, phones = true, target = "owner", kind = "owner")
                        "server" -> announcer.say(t, mini = false, phones = true, target = "server", kind = "cast")
                        "phones" -> announcer.say(t, mini = false, phones = true, target = "phones", kind = "cast")
                        "mini" -> announcer.say(t, mini = true, phones = false, target = "mini")
                        else -> announcer.say(t, mini = true, phones = true, target = "all", kind = "cast")
                    }
                }
                send(sock, 200, "application/json", "{\"ok\":${t.isNotEmpty()}}".toByteArray())
            }
            path == "/api/announce/menu" -> {
                if (method == "POST") {
                    val v = q("on")
                    val next = when (v) { "1", "true" -> true; "0", "false" -> false; else -> !getMenu() }
                    main.post { setMenu(next) }
                    send(sock, 200, "application/json", "{\"ok\":true,\"on\":$next}".toByteArray())
                } else {
                    send(sock, 200, "application/json", "{\"on\":${getMenu()}}".toByteArray())
                }
            }
            path == "/api/announce/shorts" -> {
                if (method == "POST") {
                    val ok = q("data")?.let { setShorts(it) } ?: false
                    send(sock, 200, "application/json; charset=utf-8", "{\"ok\":$ok,\"shorts\":${getShorts()}}".toByteArray())
                } else {
                    send(sock, 200, "application/json; charset=utf-8", "{\"shorts\":${getShorts()}}".toByteArray())
                }
            }
            path == "/api/tts/rate" -> {
                if (method == "POST") {
                    val v = q("rate")?.toFloatOrNull()
                    if (v != null) {
                        val clamped = v.coerceIn(0.5f, 2.0f)
                        main.post { setTtsRate(clamped) }
                        send(sock, 200, "application/json", "{\"ok\":true,\"rate\":${"%.2f".format(java.util.Locale.US, clamped)}}".toByteArray())
                    } else {
                        send(sock, 200, "application/json", "{\"ok\":false,\"rate\":${"%.2f".format(java.util.Locale.US, getTtsRate())}}".toByteArray())
                    }
                } else {
                    send(sock, 200, "application/json", "{\"rate\":${"%.2f".format(java.util.Locale.US, getTtsRate())}}".toByteArray())
                }
            }
            method == "GET" && path == "/api/tts" -> {
                val text = q("text")?.trim().orEmpty().take(200)
                val voice = q("voice")?.trim().orEmpty().ifEmpty { "F4" }.take(20)
                val audio = if (text.isNotEmpty()) fetchOrCachedTts(voice, text) else null
                if (audio != null) send(sock, 200, audio.contentType, audio.bytes)
                else send(sock, 404, "text/plain", "tts unavailable".toByteArray())
            }
            method == "POST" && path == "/api/walkie/upload" -> {
                if (contentLength !in 64..WALKIE_MAX_BYTES) {
                    send(sock, 400, "application/json", "{\"ok\":false,\"error\":\"invalid size\"}".toByteArray())
                } else {
                    val bytes = readExactBytes(bis, contentLength)
                    if (bytes == null) {
                        send(sock, 400, "application/json", "{\"ok\":false,\"error\":\"incomplete body\"}".toByteArray())
                    } else {
                        val reqId = q("id")?.trim()?.replace(Regex("[^a-zA-Z0-9_-]"), "").orEmpty().take(32)
                        val clipId = reqId.ifEmpty { "w${System.currentTimeMillis()}" }
                        val to = when (q("to")?.trim()) {
                            "server" -> "server"
                            "owner" -> "owner"
                            "all" -> "all"
                            else -> "phones"
                        }
                        val from = q("from")?.trim().orEmpty()
                        val label = when (from) {
                            "server" -> "홀 워키토키"
                            "staff" -> "주방 워키토키"
                            "owner" -> "사장님 워키토키"
                            else -> "워키토키"
                        }
                        synchronized(walkieClips) {
                            walkieClips.remove(clipId)
                            walkieClips[clipId] = bytes
                            while (walkieClips.size > WALKIE_MAX_CLIPS) {
                                val oldestKey = walkieClips.entries.iterator().next().key
                                walkieClips.remove(oldestKey)
                            }
                        }
                        Diag.add("워키토키 생음성($label → $to, ${bytes.size / 1024}KB)")
                        announcer.sayAudio(clipId, label, to)
                        send(sock, 200, "application/json; charset=utf-8", "{\"ok\":true,\"id\":\"$clipId\",\"size\":${bytes.size}}".toByteArray())
                    }
                }
            }
            method == "POST" && path == "/api/walkie/live/start" -> {
                val lid = q("id")?.trim()?.replace(Regex("[^a-zA-Z0-9_-]"), "").orEmpty().take(32)
                if (lid.isEmpty()) {
                    send(sock, 400, "application/json", "{\"ok\":false}".toByteArray())
                } else {
                    val to = when (q("to")?.trim()) {
                        "server" -> "server"
                        "owner" -> "owner"
                        "all" -> "all"
                        else -> "phones"
                    }
                    val label = when (q("from")?.trim()) {
                        "server" -> "홀 워키토키"
                        "staff" -> "주방 워키토키"
                        "owner" -> "사장님 워키토키"
                        else -> "워키토키"
                    }
                    synchronized(liveLock) {
                        val now = System.currentTimeMillis()
                        liveStreams.entries.removeAll { now - it.value.created > 10 * 60_000L }
                        while (liveStreams.size >= 6) liveStreams.remove(liveStreams.keys.first())
                        liveStreams[lid] = LiveStream(lid)
                    }
                    Diag.add("워키토키 온에어 시작($label → $to) [$lid]")
                    announcer.sayAudio(lid, label, to, live = true)
                    send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
                }
            }
            method == "POST" && path == "/api/walkie/live/chunk" -> {
                if (contentLength !in 2..65_536) {
                    send(sock, 400, "application/json", "{\"ok\":false}".toByteArray())
                } else {
                    val bytes = readExactBytes(bis, contentLength)
                    val lid = q("id")?.trim().orEmpty()
                    val seq = q("seq")?.toIntOrNull() ?: -1
                    var ok = false
                    if (bytes != null) synchronized(liveLock) {
                        val st = liveStreams[lid]
                        if (st != null && !st.ended && st.chunks.size < 1200) {
                            if (seq == st.chunks.size) st.chunks.add(bytes)   // 같은 조각이 다시 오면(재시도) 무시
                            ok = true
                            liveLock.notifyAll()
                        }
                    }
                    send(sock, if (ok) 200 else 400, "application/json", "{\"ok\":$ok}".toByteArray())
                }
            }
            method == "POST" && path == "/api/walkie/live/end" -> {
                val lid = q("id")?.trim().orEmpty()
                val cancelled = q("cancelled") == "1"
                var n = -1
                synchronized(liveLock) {
                    liveStreams[lid]?.let {
                        if (cancelled) it.cancelled = true
                        it.ended = true
                        n = it.chunks.size
                        liveLock.notifyAll()
                    }
                }
                if (n >= 0) Diag.add("워키토키 온에어 ${if (cancelled) "취소" else "끝"} [$lid] 조각 $n 개 (약 ${n * 160 / 1000.0}초)")
                send(sock, 200, "application/json", "{\"ok\":${n >= 0}}".toByteArray())
            }
            method == "GET" && path == "/api/walkie/live/pull" -> {
                sock.soTimeout = 10_000
                val lid = q("id")?.trim().orEmpty()
                val from = (q("from")?.toIntOrNull() ?: 0).coerceAtLeast(0)
                val out = java.io.ByteArrayOutputStream()
                var found = false
                synchronized(liveLock) {
                    val st = liveStreams[lid]
                    if (st != null) {
                        found = true
                        val until = System.currentTimeMillis() + 1200L
                        while (st.chunks.size <= from && !st.ended) {
                            val left = until - System.currentTimeMillis()
                            if (left <= 0) break
                            liveLock.wait(left)
                        }
                        val next = st.chunks.size
                        out.write(byteArrayOf((next ushr 24).toByte(), (next ushr 16).toByte(), (next ushr 8).toByte(), next.toByte()))
                        val flag = when {
                            st.cancelled -> 2
                            st.ended && from >= next -> 1
                            else -> 0
                        }
                        out.write(flag)
                        for (i in from until next) out.write(st.chunks[i])
                    }
                }
                if (found) send(sock, 200, "application/octet-stream", out.toByteArray())
                else send(sock, 404, "text/plain", "live not found".toByteArray())
            }
            method == "GET" && path == "/api/phones" ->
            send(sock, 200, "application/json; charset=utf-8", org.json.JSONObject().put("phones", announcer.phonesJson()).toString().toByteArray())
        method == "POST" && path == "/api/phones/ping" -> {
            announcer.pingPhone(q("dev").orEmpty())
            send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
        }
        method == "POST" && path == "/api/phones/delete" -> {
            announcer.forgetPhone(q("dev").orEmpty())
            Diag.add("직원 폰 목록에서 지움")
            send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
        }
        method == "POST" && path == "/api/phones/name" -> {
            announcer.setPhoneName(q("dev").orEmpty(), q("name").orEmpty())
            Diag.add("직원 폰 이름 설정: ${q("name").orEmpty().take(20)}")
            send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
        }
        method == "GET" && path == "/api/walkie/clip" -> {
                val clipId = q("id")?.trim().orEmpty()
                val bytes = if (clipId.isNotEmpty()) synchronized(walkieClips) { walkieClips[clipId] } else null
                if (bytes != null) send(sock, 200, "audio/wav", bytes)
                else send(sock, 404, "text/plain", "clip not found".toByteArray())
            }
            method == "GET" && path == "/api/todos" ->
                send(sock, 200, "application/json; charset=utf-8", todos.listJson().toByteArray())
            method == "POST" && path == "/api/todos/add" -> {
                val text = q("text")?.trim().orEmpty()
                val json = todos.add(text)
                // 새 할 일이 올라오면 직원·사장님·KDS 폰에 음성으로 알림 (홈미니는 제외)
                if (text.isNotEmpty()) {
                    announcer.say("새 할 일, ${text.take(80)}", mini = false, phones = true, target = "phones", kind = "todo")
                }
                send(sock, 200, "application/json; charset=utf-8", json.toByteArray())
            }
            method == "GET" && path == "/api/todos/schedules" ->
                send(sock, 200, "application/json; charset=utf-8", todos.scheduleListJson().toByteArray())
            method == "POST" && path == "/api/todos/schedule" -> {
                val days = q("days").orEmpty().split(",").mapNotNull { it.trim().toIntOrNull() }
                val json = todos.addSchedule(q("text").orEmpty(), q("kind").orEmpty(), q("date").orEmpty(), q("time").orEmpty(), days)
                send(sock, 200, "application/json; charset=utf-8", json.toByteArray())
            }
            method == "POST" && path == "/api/todos/schedule/delete" ->
                send(sock, 200, "application/json; charset=utf-8", todos.deleteSchedule(q("id").orEmpty()).toByteArray())
            method == "POST" && path == "/api/todos/state" -> {
                val id = q("id").orEmpty()
                val st = q("status").orEmpty()
                send(sock, 200, "application/json; charset=utf-8", todos.setState(id, st).toByteArray())
            }
            method == "POST" && path == "/api/todos/delete" -> {
                val id = q("id").orEmpty()
                send(sock, 200, "application/json; charset=utf-8", todos.delete(id).toByteArray())
            }
            method == "POST" && path == "/api/voice_order" -> {
                val runner = voiceOrder
                val data = q("data").orEmpty()
                if (runner == null) {
                    send(sock, 200, "application/json; charset=utf-8", "{\"ok\":false,\"error\":\"음성주문 기능 비활성\"}".toByteArray())
                } else {
                    val (ok, idleNow, err) = runner.enqueueJson(data)
                    val out = org.json.JSONObject().put("ok", ok).put("idle", idleNow).put("error", err)
                    send(sock, 200, "application/json; charset=utf-8", out.toString().toByteArray())
                }
            }
            method == "POST" && path == "/api/voice_checkout" -> {
                val runner = voiceOrder
                val table = runCatching { org.json.JSONObject(q("data").orEmpty()).optString("table", "") }.getOrDefault("")
                val out = if (runner == null) {
                    org.json.JSONObject().put("ok", false).put("error", "음성주문 기능 비활성")
                } else {
                    val (ok, err) = runner.enqueueCheckout(table)
                    org.json.JSONObject().put("ok", ok).put("error", err)
                }
                send(sock, 200, "application/json; charset=utf-8", out.toString().toByteArray())
            }
            method == "POST" && path == "/api/voice_ai" -> {
                // 직원 앱의 규칙 파서가 못 읽은 음성 → PC 음성 서버(/parse, Gemini)에 해석을 부탁하고 결과 JSON 을 그대로 돌려줌
                val data = q("data").orEmpty()
                var body: ByteArray? = null
                if (data.isNotEmpty() && data.length < 4000) {
                    val enc = URLEncoder.encode(data, "UTF-8")
                    for (base in TTS_UPSTREAMS) {
                        body = runCatching {
                            val conn = (URL(base.removeSuffix("/tts") + "/parse?data=$enc").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"; connectTimeout = 1500; readTimeout = 7000; useCaches = false
                            }
                            try { if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null } finally { conn.disconnect() }
                        }.getOrNull()
                        if (body != null) break
                    }
                }
                if (body != null) send(sock, 200, "application/json; charset=utf-8", body)
                else send(sock, 502, "application/json; charset=utf-8", "{\"type\":\"none\",\"error\":\"AI 해석 서버 연결 안 됨\"}".toByteArray())
            }
            path == "/api/receipt_skip" -> {
                val svc = ServeService.instance
                q("sec")?.toIntOrNull()?.let { s -> svc?.receiptSkipSec = s.coerceIn(0, 30) }
                send(sock, 200, "application/json; charset=utf-8",
                    "{\"sec\":${svc?.receiptSkipSec ?: -1}}".toByteArray())
            }
            method == "GET" && path == "/api/voice_order/status" -> {
                val body = voiceOrder?.statusJson() ?: "{\"executing\":false,\"queueSize\":0,\"idle\":false}"
                send(sock, 200, "application/json; charset=utf-8", body.toByteArray())
            }
            method == "POST" && path == "/api/voice_order/cancel" -> {
                voiceOrder?.cancelAll()
                send(sock, 200, "application/json; charset=utf-8", "{\"ok\":true}".toByteArray())
            }
            method == "GET" && (path == "/tablet" || path == "/tablet.html") -> {
                RemoteConfig.refreshIfDue()
                send(sock, 200, "text/html; charset=utf-8", RemoteConfig.tabletHtml())
            }
            method == "POST" && path == "/api/tablet/refresh" -> {
                RemoteConfig.refreshNow()
                send(sock, 200, "application/json; charset=utf-8", "{\"ok\":true}".toByteArray())
            }
            method == "GET" && path == "/api/ha/state" ->
                send(sock, 200, "application/json; charset=utf-8", haControl.stateJson(q("role").orEmpty()).toByteArray())
            method == "POST" && path == "/api/ha/cmd" -> {
                val body = if (contentLength in 1..65_536) readExactBytes(bis, contentLength)?.toString(Charsets.UTF_8).orEmpty() else ""
                val res = haControl.execute(q("role").orEmpty(), body)
                send(sock, 200, "application/json; charset=utf-8", res.toString().toByteArray())
            }
            method == "POST" && path == "/api/ha/token" -> {
                val body = if (contentLength in 1..4096) readExactBytes(bis, contentLength)?.toString(Charsets.UTF_8).orEmpty() else ""
                val tok = q("token") ?: runCatching { org.json.JSONObject(body).optString("token") }.getOrDefault(body)
                haControl.setToken(tok)
                send(sock, 200, "application/json; charset=utf-8", org.json.JSONObject().put("ok", true).put("tokenReady", haControl.hasToken()).toString().toByteArray())
            }
            path.startsWith("/api/tablet/") -> handleTablet(sock, bis, method, path, contentLength) { q(it) }
            method == "GET" && path.startsWith("/tablet-assets/") -> {
                // 메뉴 사진·매실청 GIF 등 (config/tablet-assets/ 가 앱 안에 들어감). 파일 이름만 허용
                val name = path.removePrefix("/tablet-assets/")
                val type = when (name.substringAfterLast('.', "").lowercase()) {
                    "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"
                    "webp" -> "image/webp"; "svg" -> "image/svg+xml"; "mp4" -> "video/mp4"; else -> ""
                }
                val bytes = if (type.isNotEmpty() && Regex("^[A-Za-z0-9_.-]{1,80}$").matches(name) && !name.contains(".."))
                    runCatching { app.assets.open("tablet-assets/$name").use { it.readBytes() } }.getOrNull() else null
                if (bytes != null) send(sock, 200, type, bytes) else send(sock, 404, "text/plain", "not found".toByteArray())
            }
            else -> send(sock, 404, "text/plain", "not found".toByteArray())
        }
    }

    /**
     * 태블릿 메뉴판 API (매장 와이파이 안에서만).
     * 본문은 text/plain 으로 받음(브라우저 사전 확인 요청 없이 보내도록).
     */
    private fun handleTablet(sock: Socket, bis: BufferedInputStream, method: String, path: String, len: Int, q: (String) -> String?) {
        val json = "application/json; charset=utf-8"
        val hub = tablet
        if (hub == null) {
            send(sock, 200, json, "{\"ok\":false,\"error\":\"태블릿 기능 준비 중\"}".toByteArray())
            return
        }
        fun body(): String = if (len in 1..65_536) readExactBytes(bis, len)?.toString(Charsets.UTF_8).orEmpty() else ""
        fun ok(o: Any) = send(sock, 200, json, o.toString().toByteArray())
        val device = q("device").orEmpty().take(64)
        val slot = q("slot")?.toIntOrNull() ?: 0
        when {
            method == "GET" && path == "/api/tablet/menu" -> send(sock, 200, json, RemoteConfig.tabletMenuJson())
            method == "GET" && path == "/api/tablet/boot" -> {
                RemoteConfig.refreshIfDue()
                ok(org.json.JSONObject().put("ok", true).put("now", System.currentTimeMillis())
                    .put("slots", hub.slotsJson(device)).put("soldOut", hub.soldOutJson()).put("rank", hub.weeklyRank())
                    .put("settings", hub.publicSettings()).put("wait", hub.waitJson())
                    .put("menuHash", RemoteConfig.tabletMenuJson().contentHashCode())
                    .put("htmlHash", RemoteConfig.tabletHtml().contentHashCode()))
            }
            method == "POST" && path == "/api/tablet/claim" -> {
                val (claimed, e) = hub.claim(slot, device)
                ok(org.json.JSONObject().put("ok", claimed).put("error", e).put("slots", hub.slotsJson(device)))
            }
            method == "POST" && path == "/api/tablet/release" -> {
                val (released, e) = hub.releaseMine(slot, device)
                ok(org.json.JSONObject().put("ok", released).put("error", e).put("slots", hub.slotsJson(device)))
            }
            method == "POST" && path == "/api/tablet/heartbeat" ->
                ok(org.json.JSONObject().put("ok", hub.heartbeat(slot, device)).put("soldOut", hub.soldOutJson())
                    .put("wait", hub.waitJson()).put("settings", hub.publicSettings())
                    .put("htmlHash", RemoteConfig.tabletHtml().contentHashCode())
                    .put("menuHash", RemoteConfig.tabletMenuJson().contentHashCode()))
            method == "POST" && path == "/api/tablet/order" -> ok(hub.submit(body()))
            method == "GET" && path == "/api/tablet/order" -> ok(hub.status(q("id").orEmpty()))
            method == "GET" && path == "/api/tablet/wait" -> ok(hub.waitJson())
            // ---- 사장님 앱 '태블릿메뉴판 관리' ----
            method == "GET" && path == "/api/tablet/admin" -> ok(hub.adminJson().put("menu", org.json.JSONObject(String(RemoteConfig.tabletMenuJson(), Charsets.UTF_8))))
            method == "POST" && path == "/api/tablet/admin/soldout" -> {
                hub.setSoldOut(q("name").orEmpty().take(30), q("on") == "1")
                ok(hub.adminJson())
            }
            method == "POST" && path == "/api/tablet/admin/release" -> {
                hub.release(slot)
                ok(hub.adminJson())
            }
            method == "POST" && path == "/api/tablet/admin/settings" -> {
                val saved = hub.saveSettings(body())
                ok(hub.adminJson().put("saved", saved))
            }
            else -> send(sock, 404, "text/plain", "not found".toByteArray())
        }
    }

    /** 메모리 LRU 캐시(최대 40건 / 8MB)에서 TTS 오디오를 찾고, 없으면 로컬 TTS 서버에 요청 (동시 동일 문장 1회 합성) */
    private fun fetchOrCachedTts(voice: String, text: String): CachedAudio? {
        val key = "$voice|$text"
        synchronized(ttsCache) {
            ttsCache[key]?.let { return it }
        }
        val mine = java.util.concurrent.CompletableFuture<CachedAudio?>()
        val existing = ttsInFlight.putIfAbsent(key, mine)
        if (existing != null) {
            return runCatching { existing.get(TTS_TOTAL_BUDGET_MS + 1000L, TimeUnit.MILLISECONDS) }.getOrNull()
        }
        try {
            val res = fetchOrSynthesizeTts(key, voice, text)
            mine.complete(res)
            return res
        } catch (t: Throwable) {
            mine.complete(null)
            return null
        } finally {
            ttsInFlight.remove(key, mine)
        }
    }

    private fun fetchOrSynthesizeTts(key: String, voice: String, text: String): CachedAudio? {
        val encText = URLEncoder.encode(text, "UTF-8")
        val encVoice = URLEncoder.encode(voice, "UTF-8")
        // 전체 제한 시간: 직원 폰(8.5초)보다 먼저 응답해야 폰이 기다리지 않고 내장 음성으로 넘어간다
        val deadline = System.currentTimeMillis() + TTS_TOTAL_BUDGET_MS
        // 1순위: PC 음성 서버(F4 목소리)
        for (base in TTS_UPSTREAMS) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left < 300) break
            val fetched = runCatching {
                val conn = (URL("$base?text=$encText&voice=$encVoice").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = minOf(1200, left)
                    readTimeout = left
                    useCaches = false
                }
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isEmpty() || bytes.size > TTS_ITEM_MAX_BYTES) return@runCatching null
                    val rawType = conn.contentType?.substringBefore(';')?.trim().orEmpty()
                    val contentType = if (rawType.startsWith("audio/")) rawType else "audio/wav"
                    CachedAudio(contentType, bytes)
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            if (fetched != null) {
                storeTts(key, fetched)
                return fetched
            }
        }
        // 2순위: 포스기 자체 구글 음성 (PC 음성 서버가 꺼졌을 때 대신 읽음)
        val own = runCatching { posTts.synthesize(text, TTS_OWN_BUDGET_MS) }.getOrNull()
        if (own != null) {
            val audio = CachedAudio("audio/wav", own)
            storeTts(key, audio)
            return audio
        }
        return null
    }

    private fun storeTts(key: String, fetched: CachedAudio) {
        synchronized(ttsCache) {
            ttsCache.remove(key)?.let { ttsCacheBytes -= it.bytes.size }
            ttsCache[key] = fetched
            ttsCacheBytes += fetched.bytes.size
            val it = ttsCache.entries.iterator()
            while (it.hasNext() && (ttsCache.size > TTS_CACHE_MAX_ITEMS || ttsCacheBytes > TTS_CACHE_MAX_BYTES)) {
                val oldest = it.next()
                ttsCacheBytes -= oldest.value.bytes.size
                it.remove()
            }
        }
    }

    /** 사장님 폰 크롬용: 문구 입력 */
    private fun sayPage(): String {
        return """<!doctype html><html lang=ko><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>직접 방송</title><style>
body{margin:0;font-family:-apple-system,"Noto Sans KR",sans-serif;background:#F4F6F9;color:#0F172A;padding:18px;max-width:560px;margin-left:auto;margin-right:auto}
.card{background:#FFFFFF;border:1px solid #E2E8F0;border-radius:18px;padding:16px;box-shadow:0 2px 10px rgba(15,23,42,.04)}
h1{font-size:21px;margin:0 0 4px}p{color:#475569;font-size:13.5px;margin:0 0 14px}
textarea{width:100%;box-sizing:border-box;height:120px;font-size:18px;border-radius:14px;border:1px solid #CBD5E1;background:#F8FAFC;color:#0F172A;padding:12px}
.targets{display:flex;flex-wrap:wrap;gap:8px;margin-top:12px}
.chk{display:inline-flex;align-items:center;gap:8px;min-height:48px;padding:0 14px;border-radius:12px;border:1px solid #E2E8F0;background:#F8FAFC;font-size:15px;font-weight:700}
.chk input{width:20px;height:20px;accent-color:#0D9488}
#go{width:100%;min-height:54px;margin-top:14px;border:none;border-radius:14px;background:#0D9488;color:#fff;font-size:18px;font-weight:800}
#m{margin-top:12px;color:#0F766E;font-size:14px;font-weight:700;min-height:22px}</style></head><body>
<div class=card><h1>직접 방송</h1><p>주방 스피커와 직원 폰으로 안내 방송을 보냅니다. 매장 와이파이에서만 됩니다.</p>
<textarea id=t placeholder="보낼 문구를 입력해 주세요"></textarea>
<div class=targets>
<label class=chk><input type=checkbox id=cm checked> 주방 스피커</label>
<label class=chk><input type=checkbox id=cp checked> 주방 폰</label>
<label class=chk><input type=checkbox id=cs> 홀 폰</label>
<label class=chk><input type=checkbox id=co> 사장님</label>
</div>
<button id=go>보내기</button><div id=m></div></div>
<script>
async function send(x){x=x.trim();if(!x)return;
const list=[];if(cm.checked&&cp.checked){list.push('both')}else{if(cm.checked)list.push('mini');if(cp.checked)list.push('phones')}
if(cs.checked)list.push('server');if(co.checked)list.push('owner');
if(!list.length){m.textContent='보낼 곳을 하나 이상 골라 주세요';return}
go.disabled=true;m.textContent='보내는 중…';
try{let ok=true;for(const to of list){const r=await fetch('/api/say?text='+encodeURIComponent(x)+'&to='+to,{method:'POST'});if(!r.ok)ok=false}
if(ok){m.textContent='보냄: '+x;t.value=''}else{m.textContent='실패'}}catch(e){m.textContent='실패 (매장 와이파이인지 확인)'}finally{go.disabled=false}}
go.onclick=()=>send(t.value);
</script></body></html>"""
    }

    private fun formatTablePrefix(table: String): String = when {
        table.startsWith("포장") -> {
            val num = table.removePrefix("포장").trim()
            if (num.isNotEmpty()) "포장 ${num}번" else "포장"
        }
        table.all { it.isDigit() } -> "${table}번 테이블"
        else -> "${table} 테이블"
    }

    private fun unnamedNote(n: Int): String = if (n > 0) "이름 없는 폰 ${n}대 (사장님 폰에서 이름 정하기)" else ""

    private fun formatTableReadyMsg(table: String): String = when {
        table.startsWith("포장") -> "${formatTablePrefix(table)} 음식 나왔습니다."
        else -> "${formatTablePrefix(table)} 음식 나왔습니다."
    }

    private fun shortVoiceMenu(name: String): String {
        val clean = name.trim()
        return when {
            clean.contains("초당순두부") -> "초당"
            clean.contains("짬뽕순두부") -> "짬뽕"
            clean.contains("제육") -> "제육"
            clean.contains("열무") -> "열무"
            clean.contains("한우미역국") -> "한미"
            clean.contains("전복미역국") -> "전미"
            clean.contains("황태") -> "황태"
            clean.contains("손두부김치") -> "손두부김치"
            clean.contains("지평막걸리") -> "막걸리"
            else -> clean
        }
    }

    private fun readHttpLine(bis: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = bis.read()
            if (b == -1) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code && out.size() < 8192) out.write(b)
        }
        return out.toString("UTF-8")
    }

    private fun readExactBytes(bis: BufferedInputStream, length: Int): ByteArray? {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = bis.read(buf, off, length - off)
            if (n <= 0) return null
            off += n
        }
        return buf
    }

    private fun send(sock: Socket, code: Int, type: String, body: ByteArray) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            503 -> "Service Unavailable"
            else -> "Not Found"
        }
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
    }
}

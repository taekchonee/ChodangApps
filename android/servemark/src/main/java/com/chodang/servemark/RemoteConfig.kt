package com.chodang.servemark

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 설치 없이 바꾸는 설정: GitHub 릴리스의 settings.json, 주방 화면(kds.html), 직원 앱(staff.html)을 몇 분마다 받아 씁니다.
 * 못 받으면 마지막으로 받은 것, 그것도 없으면 앱 안에 들어 있는 기본값(config/ 폴더)을 씁니다.
 */
object RemoteConfig {

    private const val REFRESH_MS = 5 * 60_000L

    @Volatile var serveCheckMs = 60_000L; private set
    @Volatile var autoServeMs = 180_000L; private set
    @Volatile var mergeMs = 1500L; private set
    @Volatile var amberSec = 300; private set
    @Volatile var redSec = 600; private set
    @Volatile var extra = listOf("소주", "맥주", "막걸리", "모주", "음료", "공기밥", "할인"); private set
    @Volatile var low = listOf("초당순두부"); private set
    @Volatile var batch = listOf("제육불고기"); private set
    /** 국·공기밥 남은 양 설정 */
    @Volatile var soups: List<Soup.Pot> = listOf(
        Soup.Pot("hwangtae", "황태해장국", listOf("황태해장국"), 23, 50, "인분", "황태해장국 끓이세요", "조리완료"),
        Soup.Pot("miyeok", "미역국", listOf("한우미역국", "전복미역국"), 23, 50, "인분", "미역국 끓이세요", "조리완료"),
    ); private set
    /** 공기밥 (시간대 자료는 settings.json 의 rice.weekday / rice.weekend) */
    @Volatile var rice = Soup.Rice(listOf("초당순두부", "짬뽕순두부", "한우미역국", "전복미역국", "황태해장국", "공기밥"),
        17, 40, 3, "14:30", "밥 지으세요", 15, emptyMap(), emptyMap()); private set
    /** 포스 혼잡 알림 설정 */
    @Volatile var busy = BusyMonitor.Config(); private set
    /** 방송 문구 (빈 문구면 방송 안 함) */
    @Volatile private var phrases = mapOf("new" to "신규주문", "change" to "메뉴변경 발생", "add" to "추가주문, {table}번 테이블, {items}", "void" to "", "move" to "")
    /** 묶음 조리 안내: "{name} 총 {n}개 입니다", name 은 줄임말 */
    @Volatile private var batchFormat = "{name} 총 {n}개 입니다"
    @Volatile private var batchNames = mapOf("제육불고기" to "제육")
    @Volatile private var menuShorts = mapOf("초당순두부" to "초당", "짬뽕순두부" to "짬뽕", "제육불고기" to "제육", "한우미역국" to "한우", "전복미역국" to "전복", "황태해장국" to "황태", "열무비빔국수" to "열무", "손두부김치" to "손두부김치")
    fun phrase(key: String) = phrases[key].orEmpty()
    fun batchPhrase(item: String, n: Int) = batchFormat.replace("{name}", batchNames[item] ?: item).replace("{n}", n.toString())
    fun menuShort(name: String, custom: Map<String, String> = emptyMap()): String {
        val merged = LinkedHashMap(menuShorts).apply { putAll(custom) }
        return merged.entries.sortedByDescending { it.key.length }.firstOrNull { name.contains(it.key) }?.value
            ?: name.trim().firstOrNull()?.toString().orEmpty()
    }
    fun defaultMenuShorts(): Map<String, String> = LinkedHashMap(menuShorts)
    @Volatile var status = "앱 기본값"; private set

    @Volatile private var html: ByteArray? = null
    @Volatile private var staff: ByteArray? = null
    @Volatile private var recipes: ByteArray? = null
    @Volatile private var tablet: ByteArray? = null
    @Volatile private var tabletMenu: ByteArray? = null
    @Volatile private var lastTry = 0L
    private lateinit var dir: File
    private lateinit var app: Context

    fun init(ctx: Context) {
        app = ctx.applicationContext
        dir = File(app.filesDir, "remote").apply { mkdirs() }
        runCatching { apply(app.assets.open("settings.json").use { it.readBytes() }.toString(Charsets.UTF_8)) }
        File(dir, "settings.json").takeIf { it.exists() }?.let { f ->
            runCatching { apply(f.readText()); status = "저장된 설정 (" + stamp(f.lastModified()) + ")" }
        }
        File(dir, "kds.html").takeIf { it.exists() }?.let { html = it.readBytes() }
        File(dir, "staff.html").takeIf { it.exists() }?.let { staff = it.readBytes() }
        File(dir, "recipes.json").takeIf { it.exists() }?.let { recipes = it.readBytes() }
        File(dir, "tablet.html").takeIf { it.exists() }?.let { tablet = it.readBytes() }
        File(dir, "tablet-menu.json").takeIf { it.exists() }?.let { tabletMenu = it.readBytes() }
        refreshIfDue()
    }

    /** 주방 화면 HTML (받은 것 → 앱 기본값) */
    fun kdsHtml(): ByteArray = html ?: app.assets.open("kds.html").use { it.readBytes() }

    /** 직원 앱 하이브리드 WebView HTML (받은 것 → 앱 기본값) */
    fun staffHtml(): ByteArray = staff ?: runCatching {
        app.assets.open("staff.html").use { it.readBytes() }
    }.getOrElse { "<!doctype html><html lang=ko><head><meta charset=utf-8></head><body>staff.html 없음</body></html>".toByteArray() }

    /** 레시피 JSON (받은 것 → 앱 기본값) */
    fun recipesJson(): ByteArray = recipes ?: runCatching {
        app.assets.open("recipes.json").use { it.readBytes() }
    }.getOrElse { "{\"recipes\":[]}".toByteArray() }

    /** 태블릿 메뉴판 화면 HTML (받은 것 → 앱 기본값) */
    fun tabletHtml(): ByteArray = tablet ?: runCatching {
        app.assets.open("tablet.html").use { it.readBytes() }
    }.getOrElse { "<!doctype html><html lang=ko><head><meta charset=utf-8></head><body>tablet.html 없음</body></html>".toByteArray() }

    /** 태블릿 메뉴·가격·문구 (받은 것 → 앱 기본값) */
    fun tabletMenuJson(): ByteArray = tabletMenu ?: runCatching {
        app.assets.open("tablet-menu.json").use { it.readBytes() }
    }.getOrElse { "{\"categories\":[],\"items\":[]}".toByteArray() }

    /** 주방 화면에 넘길 설정 */
    fun forKds(): JSONObject = JSONObject().put("amber", amberSec).put("red", redSec)
        .put("low", JSONArray(low)).put("extra", JSONArray(extra)).put("batch", JSONArray(batch))
        .put("html", kdsHtml().contentHashCode())

    /** 5분마다 한 번 새로 받기 (자주 불러도 됨) */
    fun refreshIfDue() {
        val now = System.currentTimeMillis()
        if (now - lastTry < REFRESH_MS) return
        lastTry = now
        thread(isDaemon = true) {
            runCatching {
                val t = System.currentTimeMillis()
                val text = Updater.get(Updater.BASE + "settings.json?t=$t").toString(Charsets.UTF_8)
                apply(text)
                File(dir, "settings.json").writeText(text)
                status = "GitHub (" + stamp(System.currentTimeMillis()) + ")"
            }.onFailure { Diag.add("설정 받기 실패: ${it.message}") }
            runCatching {
                val h = Updater.get(Updater.BASE + "kds.html?t=" + System.currentTimeMillis())
                if (String(h, Charsets.UTF_8).contains("</html>")) { File(dir, "kds.html").writeBytes(h); html = h }
            }
            runCatching {
                val sh = Updater.get(Updater.BASE + "staff.html?t=" + System.currentTimeMillis())
                if (String(sh, Charsets.UTF_8).contains("</html>")) { File(dir, "staff.html").writeBytes(sh); staff = sh }
            }
            runCatching {
                val rc = Updater.get(Updater.BASE + "recipes.json?t=" + System.currentTimeMillis())
                if (String(rc, Charsets.UTF_8).contains("\"recipes\"")) { File(dir, "recipes.json").writeBytes(rc); recipes = rc }
            }
            runCatching {
                val th = Updater.get(Updater.BASE + "tablet.html?t=" + System.currentTimeMillis())
                if (String(th, Charsets.UTF_8).contains("</html>")) { File(dir, "tablet.html").writeBytes(th); tablet = th }
            }
            runCatching {
                val tm = Updater.get(Updater.BASE + "tablet-menu.json?t=" + System.currentTimeMillis())
                if (String(tm, Charsets.UTF_8).contains("\"items\"")) { File(dir, "tablet-menu.json").writeBytes(tm); tabletMenu = tm }
            }
        }
    }

    /** 5분 대기 없이 지금 바로 새로 받기 (태블릿 직원 화면의 '메뉴판 업데이트' 버튼) */
    fun refreshNow() {
        lastTry = 0L
        refreshIfDue()
    }

    private fun apply(text: String) {
        val j = JSONObject(text)
        fun list(k: String, d: List<String>) = j.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: d
        serveCheckMs = (j.optDouble("serveCheckMin", serveCheckMs / 60_000.0) * 60_000).toLong()
        autoServeMs = (j.optDouble("autoServeMin", autoServeMs / 60_000.0) * 60_000).toLong()
        mergeMs = (j.optDouble("announceMergeSec", mergeMs / 1000.0) * 1000).toLong()
        amberSec = (j.optDouble("amberMin", amberSec / 60.0) * 60).toInt()
        redSec = (j.optDouble("redMin", redSec / 60.0) * 60).toInt()
        extra = list("extra", extra); low = list("low", low); batch = list("batch", batch)
        j.optJSONArray("soups")?.let { a ->
            soups = (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                val ms = o.optJSONArray("menus")
                Soup.Pot(o.getString("key"), o.optString("name", o.getString("key")),
                    if (ms == null) emptyList() else (0 until ms.length()).map { ms.getString(it) },
                    o.optInt("pot", 0), o.optInt("alertPct", 50), o.optString("unit", "인분"),
                    o.optString("say", ""), o.optString("action", "조리완료"))
            }.filter { it.key != Soup.RICE }
        }
        j.optJSONObject("rice")?.let { o ->
            fun prof(k: String) = o.optJSONObject(k)?.let { p -> p.keys().asSequence().associate { hm ->
                hm.split(":").let { it[0].toInt() * 60 + it[1].toInt() } to p.getDouble(hm) } } ?: emptyMap()
            val ms = o.optJSONArray("menus")
            rice = Soup.Rice(if (ms == null) rice.menus else (0 until ms.length()).map { ms.getString(it) },
                o.optInt("perPot", rice.perPot), o.optInt("cookMin", rice.cookMin), o.optInt("margin", rice.margin),
                o.optString("close", rice.close), o.optString("say", rice.say), o.optInt("slotMin", rice.slotMin),
                prof("weekday"), prof("weekend"))
        }
        fun map(k: String, d: Map<String, String>) = j.optJSONObject(k)?.let { o -> o.keys().asSequence().associateWith { o.getString(it) } } ?: d
        phrases = map("phrases", phrases)
        batchNames = map("batchNames", batchNames)
        menuShorts = map("menuShorts", menuShorts)
        batchFormat = j.optString("batchFormat", batchFormat)
        j.optJSONObject("busy")?.let { b ->
            fun strList(k: String, d: List<String>) = b.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: d
            busy = BusyMonitor.Config(
                enabled = b.optBoolean("enabled", busy.enabled),
                dishLightMin = b.optInt("dishLightMin", busy.dishLightMin),
                dishRecentMin = b.optInt("dishRecentMin", busy.dishRecentMin),
                lightSec = b.optInt("lightSec", busy.lightSec),
                recentSec = b.optInt("recentSec", busy.recentSec),
                stableN = b.optInt("stableN", busy.stableN),
                clearSec = b.optInt("clearSec", busy.clearSec),
                cooldownSec = b.optInt("cooldownSec", busy.cooldownSec),
                webhookUrl = b.optString("webhookUrl", busy.webhookUrl),
                notDish = strList("notDish", busy.notDish),
                setMinus = strList("setMinus", busy.setMinus),
            )
        }
    }

    private fun stamp(t: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(Date(t))
}

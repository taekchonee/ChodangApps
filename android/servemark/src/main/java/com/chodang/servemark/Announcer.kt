package com.chodang.servemark

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 주방 방송: 직원 폰은 문장을 받아 읽고, 사무실 PC 는 음성 서버(/speak)가 F4 목소리로 스피커에 읽어 줍니다.
 * 같은 테이블의 변화가 1.5초 안에 여러 번 오면 한 문장으로 묶습니다.
 */
class Announcer(context: Context) {

    companion object {
        /** 사무실 PC 음성 서버 (PC 스피커로 읽어 주기) */
        private val PC_SPEAK_BASES = listOf("http://192.168.0.95:8880", "http://127.0.0.1:8880")
        private val MERGE_MS get() = RemoteConfig.mergeMs
    }

    private val prefs = context.applicationContext.getSharedPreferences("announce", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val pending = LinkedHashMap<String, MutableList<Pair<String, Boolean>>>()   // 방송 종류(kind) → 모은 문구

    var enabled: Boolean
        get() = prefs.getBoolean("on", true)
        set(v) { prefs.edit().putBoolean("on", v).apply() }

    /** 이벤트 문구를 잠깐 모아 한 문장으로 (같은 문구가 겹치면 한 번만): "신규주문, 제육 2개 추가" */
    fun event(part: String, isMenuShort: Boolean = false, kind: String = "order") = main.post {
        val list = pending.getOrPut(kind) { mutableListOf() }
        if (list.isEmpty()) main.postDelayed({ flush(kind) }, MERGE_MS)
        if (list.none { it.first == part && it.second == isMenuShort }) list += (part to isMenuShort)
    }

    private fun flush(kind: String) {
        val parts = pending.remove(kind) ?: return
        if (parts.isEmpty()) return
        val baseText = parts.filter { !it.second }.map { it.first }.joinToString(", ")
        val fullText = parts.map { it.first }.joinToString(", ")
        val primary = baseText.ifEmpty { fullText }
        val withMenu = if (fullText != primary) fullText else ""
        if (primary.isNotEmpty()) say(primary, textWithMenu = withMenu, kind = kind)
    }

    // ---------------- 직원 폰 (매장 와이파이로 문장만 받아 폰 자체 음성으로 읽음) ----------------

    private data class LogEntry(
        val seq: Long,
        val text: String,
        val target: String = "all",
        val textWithMenu: String = "",
        val audioId: String = "",
        /** 방송 종류: order(주문)·rice(밥국)·ready(음식 나왔습니다)·auto(포스 자동입력)·tabletfail(태블릿주문 확인오류)·cast(직원 방송·워키토키). 비어 있으면 항상 재생 */
        val kind: String = "",
        /** true 면 audioId 는 완성된 클립이 아니라 '지금 말하는 중인 실시간 방송(온에어)' 번호 */
        val live: Boolean = false
    )
    private val lock = Object()
    private var seq = 0L
    private val log = ArrayDeque<LogEntry>()
    /** 직원 폰 기록: 폰 고유번호(dev, 없으면 IP) → 마지막 확인 시각·역할·IP. 이름은 사장님 폰이 정해서 따로 저장 */
    private class PhoneSeen(val ip: String, val role: String, var at: Long, val model: String = "", val mode: String = "")
    private val seenPhones = LinkedHashMap<String, PhoneSeen>()
    private val namePrefs = context.applicationContext.getSharedPreferences("phone_names", Context.MODE_PRIVATE)
    private val ONLINE_MS = 90_000L

    /** 직원 폰이 기다리는 요청: since 이후 문장을 돌려주고, 없으면 최대 waitMs 동안 기다림 */
    fun poll(since: Long, ip: String, waitMs: Long, dev: String = "", role: String = "", model: String = "", mode: String = ""): JSONObject = synchronized(lock) {
        touchPhone(dev, ip, role, model, mode)
        // 처음 붙었거나 포스기 앱이 다시 시작돼 번호가 줄었으면 → 지금 번호만 알려 줌(지난 방송은 다시 안 읽음)
        if (since < 0 || since > seq) return JSONObject().put("seq", seq).put("items", JSONArray())
        val end = System.currentTimeMillis() + waitMs
        while (log.none { it.seq > since }) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        touchPhone(dev, ip, role, model, mode)
        val items = JSONArray()
        log.filter { it.seq > since }.forEach {
            val obj = JSONObject().put("seq", it.seq).put("text", it.text).put("target", it.target)
            if (it.textWithMenu.isNotEmpty()) obj.put("textWithMenu", it.textWithMenu)
            if (it.audioId.isNotEmpty()) obj.put("audioId", it.audioId)
            if (it.kind.isNotEmpty()) obj.put("kind", it.kind)
            if (it.live) obj.put("live", true)
            items.put(obj)
        }
        JSONObject().put("seq", seq).put("items", items)
    }

    private fun touchPhone(dev: String, ip: String, role: String, model: String, mode: String) {
        val key = dev.ifEmpty { ip }
        if (key.isEmpty()) return
        val now = System.currentTimeMillis()
        val cur = seenPhones[key]
        if (cur != null) { seenPhones.remove(key); seenPhones[key] = PhoneSeen(ip, role.ifEmpty { cur.role }, now, model.ifEmpty { cur.model }, mode.ifEmpty { cur.mode }) }
        else seenPhones[key] = PhoneSeen(ip, role, now, model, mode)
        while (seenPhones.size > 60) seenPhones.remove(seenPhones.keys.first())
    }

    /** 최근 1분 30초 안에 붙어 있던 직원 폰 수 */
    fun phonesOnline(): Int = synchronized(lock) {
        val now = System.currentTimeMillis()
        seenPhones.values.count { now - it.at < ONLINE_MS }
    }

    /** 사장님 폰 화면용 목록: 온라인 먼저, 이름 없는 폰 표시 */
    fun phonesJson(): JSONArray = synchronized(lock) {
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        seenPhones.entries.sortedWith(compareBy({ now - it.value.at >= ONLINE_MS }, { nameOf(it.key).isEmpty() })).forEach { (dev, v) ->
            arr.put(JSONObject()
                .put("dev", dev)
                .put("name", nameOf(dev))
                .put("role", v.role)
                .put("model", v.model)
                .put("mode", v.mode)
                .put("ip", v.ip)
                .put("online", now - v.at < ONLINE_MS)
                .put("secAgo", (now - v.at) / 1000))
        }
        arr
    }

    fun nameOf(dev: String): String = namePrefs.getString(dev, "") ?: ""

    /** 이 폰만 소리 내기: 목록의 "찾기" 버튼. 그 폰 하나만 "이 폰입니다"라고 말한다 (다른 폰·PC 에는 안 나감) */
    fun pingPhone(dev: String) {
        if (dev.isEmpty()) return
        synchronized(lock) {
            seq++
            log.addLast(LogEntry(seq, "이 폰입니다", "dev:$dev", kind = "ping"))
            while (log.size > 50) log.removeFirst()
            lock.notifyAll()
        }
        Diag.add("폰 찾기: ${nameOf(dev).ifEmpty { dev.take(6) }}")
    }

    /** 폰을 목록에서 지움 (이름도 함께 지움). 그 폰이 다시 연결되면 '이름 없음'으로 다시 나타난다 */
    fun forgetPhone(dev: String) {
        if (dev.isEmpty()) return
        synchronized(lock) {
            namePrefs.edit().remove(dev).apply()
            seenPhones.remove(dev)
        }
    }

    /** 서빙 매니저 화면용 요약 줄 (이름 · 온라인 · 역할) */
    fun phoneLines(): List<String> {
        val arr = phonesJson()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val name = o.optString("name").ifEmpty { "이름 없음" }
            val role = if (o.optString("mode") == "kds") "KDS 화면" else when (o.optString("role")) { "owner" -> "사장님"; "server" -> "홀"; "staff" -> "주방"; else -> "" }
            val state = if (o.optBoolean("online")) "온라인" else "오프라인 · ${o.optLong("secAgo") / 60}분 전"
            listOf(name, role, o.optString("model"), state).filter { it.isNotEmpty() }.joinToString(" · ")
        }
    }

    fun setPhoneName(dev: String, name: String) {
        if (dev.isEmpty()) return
        val clean = name.trim().take(20)
        if (clean.isEmpty()) namePrefs.edit().remove(dev).apply()
        else namePrefs.edit().putString(dev, clean).apply()
    }

    /** 온라인인데 이름이 없는 폰 수 (이름 정해 줘야 할 폰) */
    fun unnamedOnline(): Int = synchronized(lock) {
        val now = System.currentTimeMillis()
        seenPhones.entries.count { now - it.value.at < ONLINE_MS && nameOf(it.key).isEmpty() }
    }

    /** 문장 그대로 방송: phones=직원 폰, mini=홈미니(KDS 태블릿 BT + HA 웹훅), target=all|mini|phones|owner|server */
    fun say(text: String, mini: Boolean = true, phones: Boolean = true, target: String = "all", textWithMenu: String = "", kind: String = "") {
        val effectiveTarget = when {
            target == "owner" -> "owner"
            target == "server" -> "server"
            mini && phones -> "all"
            mini && !phones -> "mini"
            !mini && phones -> "phones"
            else -> target
        }
        if (phones || mini) synchronized(lock) {
            seq++
            log.addLast(LogEntry(seq, text, effectiveTarget, textWithMenu, kind = kind))
            while (log.size > 50) log.removeFirst()
            lock.notifyAll()
        }
        // PC 스피커: 주문·공기밥 같은 일반 방송(mini)과 사장님 호출·보고, 새 할 일은 PC 에서도 읽어 준다
        val toPc = enabled && (mini || target == "owner" || kind == "todo")
        if (!toPc) {
            val label = when (effectiveTarget) {
                "owner" -> "사장님만"
                "server" -> "서버(홀)만"
                "mini" -> "PC만"
                "phones" -> "폰만"
                else -> "전체(PC·폰)"
            }
            Diag.add("주방 방송($label): \"$text\"")
            return
        }
        net.execute {
            var r = ""
            val q = java.net.URLEncoder.encode(text, "UTF-8")
            for (attempt in 1..2) {
                for (base in PC_SPEAK_BASES) {
                    r = try {
                        (URL("$base/speak?text=$q").openConnection() as HttpURLConnection).run {
                            requestMethod = "GET"; connectTimeout = 2500; readTimeout = 4000
                            val c = responseCode; disconnect(); if (c in 200..299) "응답 $c" else "오류 $c"
                        }
                    } catch (e: Exception) { "실패 ${e.message}" }
                    if (r.startsWith("응답")) break
                }
                if (r.startsWith("응답")) break
                if (attempt < 2) runCatching { Thread.sleep(1500) }
            }
            Diag.add("PC 방송: \"$text\" ($r)")
        }
    }

    /** 생음성 워키토키 클립 브로드캐스트 (TTS 생성 없이 WAV 직전송) */
    fun sayAudio(audioId: String, label: String, target: String, kind: String = "cast", live: Boolean = false) {
        val effectiveTarget = when (target) {
            "server", "owner", "phones" -> target
            else -> "phones"
        }
        synchronized(lock) {
            seq++
            log.addLast(LogEntry(seq, label, effectiveTarget, "", audioId, kind, live))
            while (log.size > 50) log.removeFirst()
            lock.notifyAll()
        }
        val destLabel = when (effectiveTarget) {
            "server" -> "서버(홀)만"
            "owner" -> "사장님만"
            else -> "주방(폰·태블릿)"
        }
        Diag.add("워키토키($destLabel): $label [$audioId]")
    }
}

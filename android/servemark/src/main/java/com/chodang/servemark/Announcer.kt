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
 * 주방 방송: 홈어시스턴트 웹훅으로 문장을 보내면, HA 자동화가 매장주방홈미니에서 읽어 줍니다.
 * 같은 테이블의 변화가 1.5초 안에 여러 번 오면 한 문장으로 묶습니다.
 */
class Announcer(context: Context) {

    companion object {
        const val DEFAULT_URL = "http://192.168.0.45/api/webhook/chodang_kds_announce"
        private val MERGE_MS get() = RemoteConfig.mergeMs
    }

    private val prefs = context.applicationContext.getSharedPreferences("announce", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val pending = LinkedHashMap<String, MutableList<Pair<String, Boolean>>>()   // 방송 종류(kind) → 모은 문구

    var enabled: Boolean
        get() = prefs.getBoolean("on", true)
        set(v) { prefs.edit().putBoolean("on", v).apply() }
    var url: String
        get() = prefs.getString("url", DEFAULT_URL) ?: DEFAULT_URL
        set(v) { prefs.edit().putString("url", v).apply() }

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
        val kind: String = ""
    )
    private val lock = Object()
    private var seq = 0L
    private val log = ArrayDeque<LogEntry>()
    private val phones = mutableMapOf<String, Long>()

    /** 직원 폰이 기다리는 요청: since 이후 문장을 돌려주고, 없으면 최대 waitMs 동안 기다림 */
    fun poll(since: Long, ip: String, waitMs: Long): JSONObject = synchronized(lock) {
        phones[ip] = System.currentTimeMillis()
        // 처음 붙었거나 포스기 앱이 다시 시작돼 번호가 줄었으면 → 지금 번호만 알려 줌(지난 방송은 다시 안 읽음)
        if (since < 0 || since > seq) return JSONObject().put("seq", seq).put("items", JSONArray())
        val end = System.currentTimeMillis() + waitMs
        while (log.none { it.seq > since }) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        phones[ip] = System.currentTimeMillis()
        val items = JSONArray()
        log.filter { it.seq > since }.forEach {
            val obj = JSONObject().put("seq", it.seq).put("text", it.text).put("target", it.target)
            if (it.textWithMenu.isNotEmpty()) obj.put("textWithMenu", it.textWithMenu)
            if (it.audioId.isNotEmpty()) obj.put("audioId", it.audioId)
            if (it.kind.isNotEmpty()) obj.put("kind", it.kind)
            items.put(obj)
        }
        JSONObject().put("seq", seq).put("items", items)
    }

    /** 최근 1분 30초 안에 붙어 있던 직원 폰 수 */
    fun phonesOnline(): Int = synchronized(lock) {
        val now = System.currentTimeMillis()
        phones.values.count { now - it < 90_000 }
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
        if (!mini || !enabled) {
            val label = when (effectiveTarget) {
                "owner" -> "사장님만"
                "server" -> "서버(홀)만"
                "mini" -> "홈미니만(KDS)"
                "phones" -> "폰만"
                else -> "전체(KDS·폰)"
            }
            Diag.add("주방 방송($label): \"$text\"")
            return
        }
        val webhookUrl = url
        net.execute {
            var r = ""
            for (attempt in 1..3) {
                r = try {
                    (URL(webhookUrl).openConnection() as HttpURLConnection).run {
                        requestMethod = "POST"; connectTimeout = 4000; readTimeout = 6000; doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        outputStream.use { it.write(JSONObject().put("message", text).toString().toByteArray()) }
                        val c = responseCode; disconnect(); if (c in 200..299) "응답 $c" else "오류 $c"
                    }
                } catch (e: Exception) { "실패 ${e.message}" }
                if (r.startsWith("응답")) break
                if (attempt < 3) runCatching { Thread.sleep(1500) }
            }
            Diag.add("주방 방송: \"$text\" ($r)")
        }
    }

    /** 생음성 워키토키 클립 브로드캐스트 (TTS 생성 없이 WAV 직전송) */
    fun sayAudio(audioId: String, label: String, target: String, kind: String = "cast") {
        val effectiveTarget = when (target) {
            "server", "owner", "phones" -> target
            else -> "phones"
        }
        synchronized(lock) {
            seq++
            log.addLast(LogEntry(seq, label, effectiveTarget, "", audioId, kind))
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

package com.chodang.unified.pos

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.chodang.unified.core.PosLedgerDb
import org.json.JSONArray
import org.json.JSONObject

/**
 * 주방·홀 음성 알림 & 실시간 무전 허브.
 * - 같은 테이블의 짧은 변화를 1.5초 묶어서 한 문장으로 방송합니다.
 * - 롱폴링(/api/announce)과 SSE 실시간 푸시(/api/events)를 동시에 지원합니다.
 * - 특정 매장 PC 스피커 주소는 포함하지 않는 순수 공용 엔진입니다.
 */
class Announcer(context: Context) {
    private val db = PosLedgerDb.get(context)
    private val main = Handler(Looper.getMainLooper())
    private val pending = LinkedHashMap<String, MutableList<Pair<String, Boolean>>>()

    @Volatile
    var enabled: Boolean = db.getKv("announce_on", "true") != "false"
        set(value) {
            field = value
            db.putKv("announce_on", value.toString())
        }

    var onEventEmitted: ((JSONObject) -> Unit)? = null

    private data class LogEntry(
        val seq: Long,
        val text: String,
        val target: String = "all",
        val textWithMenu: String = "",
        val audioId: String = "",
        val kind: String = "",
        val live: Boolean = false,
        val at: Long = System.currentTimeMillis()
    )

    private val lock = Object()
    private var seq = 0L
    private val log = ArrayDeque<LogEntry>()

    private data class AudioClip(val id: String, val mime: String, val bytes: ByteArray, val at: Long)
    private val clips = LinkedHashMap<String, AudioClip>()

    private class LiveStream(val id: String, val sender: String) {
        val chunks = ArrayList<ByteArray>()
        var totalBytes = 0
        var ended = false
        var lastChunkAt = System.currentTimeMillis()
    }
    private val liveStreams = LinkedHashMap<String, LiveStream>()

    fun event(part: String, isMenuShort: Boolean = false, kind: String = "order") {
        main.post {
            val list = pending.getOrPut(kind) { mutableListOf() }
            if (list.isEmpty()) main.postDelayed({ flush(kind) }, 1500L)
            if (list.none { it.first == part }) list += (part to isMenuShort)
        }
    }

    private fun flush(kind: String) {
        val parts = pending.remove(kind) ?: return
        if (parts.isEmpty()) return
        val baseText = parts.filter { !it.second }.map { it.first }.distinct().joinToString(", ")
        val fullText = parts.map { it.first }.distinct().joinToString(", ")
        val primary = baseText.ifEmpty { fullText }
        val withMenu = if (fullText != primary) fullText else ""
        if (primary.isNotEmpty()) say(primary, target = "all", textWithMenu = withMenu, kind = kind)
    }

    fun currentSeq(): Long = synchronized(lock) { seq }

    fun say(
        text: String,
        target: String = "all",
        textWithMenu: String = "",
        audioId: String = "",
        kind: String = "",
        live: Boolean = false
    ): Long {
        if (!enabled && kind != "ping" && kind != "cast") return currentSeq()
        val entry: LogEntry
        synchronized(lock) {
            seq += 1L
            entry = LogEntry(
                seq = seq,
                text = text,
                target = target.ifBlank { "all" },
                textWithMenu = textWithMenu,
                audioId = audioId,
                kind = kind,
                live = live
            )
            log.addLast(entry)
            while (log.size > 120) log.removeFirst()
            lock.notifyAll()
        }
        val json = entryToJson(entry)
        runCatching { onEventEmitted?.invoke(json) }
        return entry.seq
    }

    private fun entryToJson(e: LogEntry): JSONObject = JSONObject()
        .put("seq", e.seq)
        .put("text", e.text)
        .put("target", e.target)
        .apply {
            if (e.textWithMenu.isNotEmpty()) put("textWithMenu", e.textWithMenu)
            if (e.audioId.isNotEmpty()) put("audioId", e.audioId)
            if (e.kind.isNotEmpty()) put("kind", e.kind)
            if (e.live) put("live", true)
        }

    fun poll(
        since: Long,
        ip: String,
        waitMs: Long,
        dev: String = "",
        role: String = "",
        model: String = "",
        mode: String = "",
        probe: Boolean = false
    ): JSONObject {
        val isProbe = probe || (since < 0 && dev.isEmpty())
        if (!isProbe && dev.isNotBlank()) {
            val savedName = db.listDevices(Long.MAX_VALUE / 2).let { arr ->
                var found = ""
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.optString("dev") == dev) { found = o.optString("name"); break }
                }
                found
            }
            val display = savedName.ifBlank { model.ifBlank { role.ifBlank { "직원" } } }
            db.upsertDevice(dev, display, role, mode, ip)
        }
        synchronized(lock) {
            if (since < 0 || since > seq) {
                return JSONObject().put("seq", seq).put("items", JSONArray())
            }
            val end = System.currentTimeMillis() + waitMs
            while (log.none { it.seq > since }) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            val now = System.currentTimeMillis()
            val items = JSONArray()
            log.filter { it.seq > since && !(it.kind == "ping" && now - it.at > 10_000L) }
                .forEach { items.put(entryToJson(it)) }
            return JSONObject().put("seq", seq).put("items", items)
        }
    }

    fun putClip(mime: String, bytes: ByteArray): String {
        val id = "clip-" + System.currentTimeMillis().toString(36)
        synchronized(clips) {
            clips[id] = AudioClip(id, mime.ifBlank { "audio/mp4" }, bytes, System.currentTimeMillis())
            val cutoff = System.currentTimeMillis() - 10 * 60_000L
            clips.entries.removeIf { it.value.at < cutoff || clips.size > 40 }
        }
        return id
    }

    fun getClip(id: String): Pair<String, ByteArray>? = synchronized(clips) {
        clips[id]?.let { it.mime to it.bytes }
    }

    fun startLiveWalkie(sender: String, target: String = "all"): String {
        val id = "live-" + System.currentTimeMillis().toString(36)
        synchronized(liveStreams) {
            liveStreams[id] = LiveStream(id, sender)
            if (liveStreams.size > 16) {
                val oldest = liveStreams.keys.firstOrNull()
                if (oldest != null) liveStreams.remove(oldest)
            }
        }
        say(
            text = "${sender.ifBlank { "직원" }} 무전",
            target = target,
            audioId = id,
            kind = "cast",
            live = true
        )
        return id
    }

    fun pushLiveChunk(id: String, pcmBytes: ByteArray): Boolean = synchronized(liveStreams) {
        val s = liveStreams[id] ?: return false
        if (s.ended || pcmBytes.isEmpty()) return false
        s.chunks.add(pcmBytes)
        s.totalBytes += pcmBytes.size
        s.lastChunkAt = System.currentTimeMillis()
        liveStreamsLockNotify()
        true
    }

    fun endLiveWalkie(id: String): Boolean = synchronized(liveStreams) {
        val s = liveStreams[id] ?: return false
        s.ended = true
        liveStreamsLockNotify()
        true
    }

    private fun liveStreamsLockNotify() {
        (liveStreams as Object).notifyAll()
    }

    fun pullLiveChunks(id: String, fromIndex: Int, waitMs: Long = 10_000L): JSONObject {
        synchronized(liveStreams) {
            val s = liveStreams[id] ?: return JSONObject().put("ended", true).put("chunks", JSONArray()).put("next", fromIndex)
            val end = System.currentTimeMillis() + waitMs
            while (!s.ended && fromIndex >= s.chunks.size) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                (liveStreams as Object).wait(left)
            }
            val arr = JSONArray()
            for (i in fromIndex until s.chunks.size) {
                arr.put(android.util.Base64.encodeToString(s.chunks[i], android.util.Base64.NO_WRAP))
            }
            return JSONObject()
                .put("ended", s.ended && fromIndex >= s.chunks.size)
                .put("next", s.chunks.size)
                .put("chunks", arr)
        }
    }
}

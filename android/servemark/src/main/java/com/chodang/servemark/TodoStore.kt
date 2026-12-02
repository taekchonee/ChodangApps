package com.chodang.servemark

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * 주방 '오늘 할 일' 공유 저장소 (포스기 SharedPreferences 보관).
 * - status: "today" | "doing" | "tomorrow" | "done"
 * - "tomorrow": 다음 날 09:00가 지나면 자동으로 "today"로 복귀
 * - "done": 완료 후 48시간이 지나면 자동 삭제
 */
class TodoStore(context: Context) {

    private val prefs = context.getSharedPreferences("todos", Context.MODE_PRIVATE)

    companion object {
        private const val DONE_TTL_MS = 48L * 3600_000L
        private val VALID_STATUS = setOf("today", "doing", "tomorrow", "done")

        fun nextMorningNine(now: Long): Long {
            val c = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_YEAR, 1)
                set(Calendar.HOUR_OF_DAY, 9)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return c.timeInMillis
        }
    }

    private fun loadRaw(): MutableList<JSONObject> {
        val raw = prefs.getString("items", "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return mutableListOf()
        val list = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { list += it }
        }
        return list
    }

    private fun saveRaw(list: List<JSONObject>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString("items", arr.toString()).apply()
    }

    private fun pruneAndPromote(list: MutableList<JSONObject>, now: Long): Boolean {
        var changed = false
        val it = list.iterator()
        while (it.hasNext()) {
            val o = it.next()
            val st = o.optString("status", "today")
            if (st == "done") {
                val upd = o.optLong("updatedAt", now)
                if (now - upd >= DONE_TTL_MS) {
                    it.remove()
                    changed = true
                }
            } else if (st == "tomorrow") {
                val until = o.optLong("tomorrowUntil", 0L)
                if (until > 0L && now >= until) {
                    o.put("status", "today")
                    o.put("updatedAt", now)
                    o.put("tomorrowUntil", 0L)
                    changed = true
                }
            }
        }
        return changed
    }

    @Synchronized
    fun listJson(now: Long = System.currentTimeMillis()): String {
        val list = loadRaw()
        if (pruneAndPromote(list, now)) saveRaw(list)
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        return JSONObject().put("ok", true).put("items", arr).toString()
    }

    @Synchronized
    fun add(text: String, now: Long = System.currentTimeMillis()): String {
        val clean = text.trim().take(80)
        if (clean.isEmpty()) return listJson(now)
        val list = loadRaw()
        pruneAndPromote(list, now)
        val id = System.nanoTime().toString(36)
        list.add(
            0,
            JSONObject()
                .put("id", id)
                .put("text", clean)
                .put("status", "today")
                .put("createdAt", now)
                .put("updatedAt", now)
                .put("tomorrowUntil", 0L)
        )
        saveRaw(list)
        Diag.add("할 일 추가: $clean")
        return listJson(now)
    }

    @Synchronized
    fun setState(id: String, status: String, now: Long = System.currentTimeMillis()): String {
        if (status !in VALID_STATUS) return listJson(now)
        val list = loadRaw()
        pruneAndPromote(list, now)
        val item = list.firstOrNull { it.optString("id") == id }
        if (item != null) {
            item.put("status", status)
            item.put("updatedAt", now)
            item.put("tomorrowUntil", if (status == "tomorrow") nextMorningNine(now) else 0L)
            saveRaw(list)
            Diag.add("할 일 상태 변경: ${item.optString("text")} → $status")
        }
        return listJson(now)
    }

    @Synchronized
    fun delete(id: String, now: Long = System.currentTimeMillis()): String {
        val list = loadRaw()
        val removed = list.removeAll { it.optString("id") == id }
        if (removed) saveRaw(list)
        return listJson(now)
    }

    @Synchronized
    fun getNotice(): String = prefs.getString("notice", "").orEmpty()

    @Synchronized
    fun getNoticeJson(): String = JSONObject()
        .put("ok", true)
        .put("text", getNotice())
        .put("updatedAt", prefs.getLong("notice_at", 0L))
        .toString()

    @Synchronized
    fun setNotice(text: String, now: Long = System.currentTimeMillis()): String {
        val clean = text.trim().take(300)
        prefs.edit().putString("notice", clean).putLong("notice_at", now).apply()
        Diag.add(if (clean.isEmpty()) "공지사항 지움" else "공지사항 변경: $clean")
        return getNoticeJson()
    }
}

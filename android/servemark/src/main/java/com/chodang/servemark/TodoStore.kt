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

    // ---------------- 예약·반복 할 일 ----------------
    // schedules: [{id,text,kind:"once"|"weekly",date:"yyyy-MM-dd",time:"HH:mm",days:[1..7(일=1)],lastFired:"yyyy-MM-dd"}]

    private fun loadSchedules(): MutableList<JSONObject> {
        val arr = runCatching { JSONArray(prefs.getString("schedules", "[]") ?: "[]") }.getOrNull() ?: return mutableListOf()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out += it }
        return out
    }

    private fun saveSchedules(list: List<JSONObject>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString("schedules", arr.toString()).apply()
    }

    private fun ymd(c: Calendar) = "%04d-%02d-%02d".format(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))

    @Synchronized
    fun scheduleListJson(): String {
        val arr = JSONArray()
        loadSchedules().forEach { arr.put(it) }
        return JSONObject().put("ok", true).put("schedules", arr).toString()
    }

    /** kind: "once"(date+time) | "weekly"(days+time) */
    @Synchronized
    fun addSchedule(text: String, kind: String, date: String, time: String, days: List<Int>): String {
        val clean = text.trim().take(80)
        val timeOk = Regex("""\d{2}:\d{2}""").matches(time)
        val dateOk = Regex("""\d{4}-\d{2}-\d{2}""").matches(date)
        val dayList = days.filter { it in 1..7 }.distinct().sorted()
        val valid = clean.isNotEmpty() && timeOk &&
            ((kind == "once" && dateOk) || (kind == "weekly" && dayList.isNotEmpty()))
        if (!valid) return JSONObject().put("ok", false).toString()
        val list = loadSchedules()
        // 반복은 '오늘 이미 지난 시각'이면 오늘은 건너뛰고 다음 해당 요일부터 올린다
        val nowC = Calendar.getInstance()
        val tp = time.split(":")
        val passedToday = nowC.get(Calendar.HOUR_OF_DAY) * 60 + nowC.get(Calendar.MINUTE) >= (tp[0].toInt() * 60 + tp[1].toInt())
        list.add(
            JSONObject().put("id", System.nanoTime().toString(36)).put("text", clean).put("kind", kind)
                .put("date", if (kind == "once") date else "").put("time", time)
                .put("days", JSONArray(dayList))
                .put("lastFired", if (kind == "weekly" && passedToday) ymd(nowC) else "")
        )
        saveSchedules(list)
        Diag.add("할 일 예약: $clean ($kind $date $time $dayList)")
        return scheduleListJson()
    }

    @Synchronized
    fun deleteSchedule(id: String): String {
        val list = loadSchedules()
        if (list.removeAll { it.optString("id") == id }) saveSchedules(list)
        return scheduleListJson()
    }

    /** 때가 된 예약을 '오늘 할 일'로 올리고, 올라온 문구 목록을 돌려준다 (포스기가 30초마다 호출) */
    @Synchronized
    fun tickSchedules(now: Long = System.currentTimeMillis()): List<String> {
        val sch = loadSchedules()
        if (sch.isEmpty()) return emptyList()
        val c = Calendar.getInstance().apply { timeInMillis = now }
        val today = ymd(c)
        val dow = c.get(Calendar.DAY_OF_WEEK)
        val nowMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val fired = mutableListOf<String>()
        val todos = loadRaw()
        pruneAndPromote(todos, now)
        val iter = sch.iterator()
        var changed = false
        while (iter.hasNext()) {
            val s = iter.next()
            val t = s.optString("time", "09:00").split(":")
            val min = (t.getOrNull(0)?.toIntOrNull() ?: 9) * 60 + (t.getOrNull(1)?.toIntOrNull() ?: 0)
            val due: Boolean
            if (s.optString("kind") == "once") {
                val d = s.optString("date")
                due = d < today || (d == today && nowMin >= min)
            } else {
                val ds = s.optJSONArray("days")
                val has = (0 until (ds?.length() ?: 0)).any { ds!!.optInt(it) == dow }
                due = has && nowMin >= min && s.optString("lastFired") != today
            }
            if (!due) continue
            val text = s.optString("text")
            todos.add(
                0,
                JSONObject().put("id", System.nanoTime().toString(36)).put("text", text).put("status", "today")
                    .put("createdAt", now).put("updatedAt", now).put("tomorrowUntil", 0L)
                    .put("repeat", s.optString("kind") == "weekly")
            )
            fired += text
            changed = true
            if (s.optString("kind") == "once") iter.remove() else s.put("lastFired", today)
        }
        if (changed) {
            saveRaw(todos)
            saveSchedules(sch)
            Diag.add("예약 할 일 올림: ${fired.joinToString()}")
        }
        return fired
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

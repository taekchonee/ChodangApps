package com.chodang.staff.balju

import org.json.JSONArray
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern

/** 발주 품목 모델, 과거 이력 자동완성(초성 검색 포함), 날짜/카테고리 유틸 (API 24+ 호환) */
object BaljuCatalog {
    data class Row(
        var name: String,
        var line: String,
        var status: String? = null,
        var sub: String? = null,
        var category: String = "신선",
        var group: Int = 0, // 0 추천, 1 곧 필요, 2 직접 추가
        var checked: Boolean = false
    )

    data class Cat(
        var line: String = "",
        var cho: String = "",
        var last: String = "",
        var count: Int = 0,
        var day: Long = -1L
    )

    private val CHO = charArrayOf(
        'ㄱ', 'ㄲ', 'ㄴ', 'ㄷ', 'ㄸ', 'ㄹ', 'ㅁ', 'ㅂ', 'ㅃ',
        'ㅅ', 'ㅆ', 'ㅇ', 'ㅈ', 'ㅉ', 'ㅊ', 'ㅋ', 'ㅌ', 'ㅍ', 'ㅎ'
    )
    private val DATE_PATTERN = Pattern.compile("(\\d{4})\\D+(\\d{1,2})\\D+(\\d{1,2})")
    private val GOODS_KEYWORDS = arrayOf(
        "종이컵", "참기름", "들기름", "간장", "식초", "핸드타올", "점보롤", "식용유",
        "다시다", "설탕", "중화면", "궁채", "물티슈", "비닐", "랩", "호일", "세제", "소금", "고춧가루", "참깨"
    )

    fun choseong(s: String): String = buildString {
        for (c in s) {
            if (c in '\uAC00'..'\uD7A3') append(CHO[(c.code - 0xAC00) / 588])
            else if (!c.isWhitespace()) append(c)
        }
    }

    fun splitItems(text: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        val cur = StringBuilder()
        for (ch in text) {
            if (ch == '(') depth++
            if (ch == ')') depth = maxOf(0, depth - 1)
            if (ch == ',' && depth == 0) {
                val t = cur.toString().trim()
                if (t.isNotEmpty()) out.add(t)
                cur.setLength(0)
                continue
            }
            cur.append(ch)
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    fun parseHistory(values: JSONArray?): List<Cat> {
        if (values == null) return emptyList()
        val map = HashMap<String, Cat>()
        for (i in 1 until values.length()) {
            val row = values.optJSONArray(i) ?: continue
            if (row.length() < 2) continue
            val mt = DATE_PATTERN.matcher(row.optString(0))
            if (!mt.find()) continue
            val yr = mt.group(1)?.toIntOrNull() ?: continue
            val mo = mt.group(2)?.toIntOrNull() ?: continue
            val da = mt.group(3)?.toIntOrNull() ?: continue
            val day = epochDay(yr, mo, da) ?: continue
            for (raw in splitItems(row.optString(1))) {
                val line = raw.replace(Regex("\\((조건부|대체[^)]*|없으면[^)]*)\\)"), "")
                    .replace(Regex("\\s{2,}"), " ").trim()
                if (line.length < 2) continue
                val key = line.replace(Regex("\\s"), "")
                val c = map.getOrPut(key) { Cat(cho = choseong(line)) }
                c.count++
                if (day >= c.day) {
                    c.day = day
                    c.line = line
                    c.last = "$mo/$da"
                }
            }
        }
        return map.values.sortedByDescending { it.day }
    }

    fun suggest(catalog: List<Cat>, query: String, max: Int): List<Cat> {
        val head = mutableListOf<Cat>()
        val rest = mutableListOf<Cat>()
        val nq = query.replace(Regex("\\s"), "")
        val jamo = nq.matches(Regex("[ㄱ-ㅎ]+"))
        for (c in catalog) {
            val target = if (jamo) c.cho else c.line.replace(Regex("\\s"), "")
            val at = target.indexOf(nq)
            if (at == 0) head.add(c) else if (at > 0) rest.add(c)
        }
        head.addAll(rest)
        return if (head.size > max) head.subList(0, max) else head
    }

    fun frequentNotRecent(catalog: List<Cat>, rows: List<Row>, max: Int): List<Cat> {
        val today = todayEpochDay()
        val out = mutableListOf<Cat>()
        for (c in catalog) {
            val diff = today - c.day
            if (diff < 3 || diff > 365) continue
            val inRows = rows.any { c.line.contains(it.name) || it.line == c.line }
            if (!inRows) out.add(c)
        }
        out.sortByDescending { it.count }
        return if (out.size > max) out.subList(0, max) else out
    }

    fun guessCategory(line: String): String =
        if (GOODS_KEYWORDS.any { line.contains(it) }) "공산품" else "신선"

    fun todayIso(): String {
        val c = Calendar.getInstance()
        return String.format(
            Locale.KOREA,
            "%04d-%02d-%02d",
            c.get(Calendar.YEAR),
            c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun todayLabel(): String {
        val c = Calendar.getInstance()
        val w = arrayOf("일", "월", "화", "수", "목", "금", "토")
        return "${c.get(Calendar.MONTH) + 1}월 ${c.get(Calendar.DAY_OF_MONTH)}일 ${w[c.get(Calendar.DAY_OF_WEEK) - 1]}요일"
    }

    fun formatNum(d: Double): String =
        if (d == kotlin.math.floor(d)) d.toInt().toString() else d.toString()

    fun initial(name: String): String {
        for (ch in name) {
            if (ch.isLetterOrDigit()) return ch.toString()
        }
        return "?"
    }

    fun emptyItems(msg: String): Boolean {
        var star = false
        for (ln in msg.split("\n")) {
            val t = ln.trim()
            if (!t.startsWith("*")) continue
            star = true
            if (t.substring(1).trim().isNotEmpty()) return false
        }
        return star
    }

    private fun epochDay(year: Int, month1Based: Int, day: Int): Long? = runCatching {
        if (month1Based !in 1..12 || day !in 1..31) return null
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            isLenient = false
            clear()
            set(year, month1Based - 1, day, 0, 0, 0)
        }
        cal.timeInMillis / 86_400_000L
    }.getOrNull()

    private fun todayEpochDay(): Long {
        val now = Calendar.getInstance()
        return epochDay(
            now.get(Calendar.YEAR),
            now.get(Calendar.MONTH) + 1,
            now.get(Calendar.DAY_OF_MONTH)
        ) ?: (System.currentTimeMillis() / 86_400_000L)
    }
}

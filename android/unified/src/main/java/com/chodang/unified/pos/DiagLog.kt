package com.chodang.unified.pos

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 포스·오버레이·자동입력 진단 로그 버퍼 (메모리 내 최근 120건 보관).
 */
object DiagLog {
    private const val MAX = 120
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun add(msg: String) {
        val line = "${fmt.format(Date())} $msg"
        if (lines.size >= MAX) lines.removeFirst()
        lines.addLast(line)
    }

    @Synchronized
    fun recent(limit: Int = 60): List<String> {
        if (lines.isEmpty()) return emptyList()
        return lines.toList().takeLast(limit.coerceAtLeast(1))
    }

    @Synchronized
    fun clear() {
        lines.clear()
    }
}

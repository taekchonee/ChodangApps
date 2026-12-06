package com.chodang.unified.client

import com.chodang.unified.core.MenuItemSpec

/**
 * 한국어 음성 명령 파서 (동적 메뉴 카탈로그 기반, 순수 Kotlin으로 단위 테스트 가능).
 * - 주문: "5번 불고기 덮밥 2개, 공기밥 1개" / "포장 1번 돈까스 하나"
 * - 계산: "5번 계산" / "5번 카드 결제"
 * - 조리완료(부분): "5번 불고기 덮밥 1개 완료"
 */
object VoiceOrderParser {

    sealed class ParsedCommand {
        data class Order(val table: String, val items: List<Pair<String, Int>>, val raw: String) : ParsedCommand()
        data class Checkout(val table: String, val raw: String) : ParsedCommand()
        data class PartialCook(val table: String, val itemName: String, val qty: Int, val raw: String) : ParsedCommand()
        data class Unknown(val reason: String, val raw: String) : ParsedCommand()
    }

    private val PACK_TABLE_RE = Regex("(포장)\\s*(\\d{1,3})?\\s*번?")
    private val TABLE_RE = Regex("(\\d{1,3})\\s*번(\\s*테이블)?")
    private val CHECKOUT_KW = listOf("계산", "결제", "카드")
    private val COOK_DONE_KW = listOf("조리완료", "조리 완료", "나왔", "완료")

    private val KOREAN_QTY_MAP = listOf(
        "열" to 10, "아홉" to 9, "여덟" to 8, "일곱" to 7, "여섯" to 6,
        "다섯" to 5, "네" to 4, "넷" to 4, "세" to 3, "셋" to 3,
        "두" to 2, "둘" to 2, "한" to 1, "하나" to 1
    )

    fun parse(rawInput: String, menuItems: List<MenuItemSpec>): ParsedCommand {
        val raw = rawInput.trim()
        if (raw.isEmpty()) return ParsedCommand.Unknown("음성이 비어 있습니다.", raw)

        val (table, restText) = extractTable(raw)
        if (table.isEmpty()) {
            return ParsedCommand.Unknown("테이블 번호를 알아듣지 못했습니다.", raw)
        }

        if (CHECKOUT_KW.any { restText.contains(it) }) {
            return ParsedCommand.Checkout(table, raw)
        }

        val items = extractMenuItems(restText, menuItems)
        if (items.isEmpty()) {
            return ParsedCommand.Unknown("메뉴를 찾지 못했습니다.", raw)
        }

        if (COOK_DONE_KW.any { restText.contains(it) }) {
            val first = items.first()
            return ParsedCommand.PartialCook(table, first.first, first.second, raw)
        }

        return ParsedCommand.Order(table, items, raw)
    }

    private fun extractTable(text: String): Pair<String, String> {
        PACK_TABLE_RE.find(text)?.let { m ->
            val num = m.groupValues[2]
            val tbl = if (num.isNotEmpty()) "포장$num" else "포장"
            return tbl to text.removeRange(m.range).trim()
        }
        TABLE_RE.find(text)?.let { m ->
            val tbl = m.groupValues[1]
            return tbl to text.removeRange(m.range).trim()
        }
        return "" to text
    }

    private fun extractMenuItems(text: String, menuItems: List<MenuItemSpec>): List<Pair<String, Int>> {
        if (menuItems.isEmpty()) return emptyList()
        // 긴 별칭/이름부터 매칭해 짧은 부분 일치 충돌 방지
        val candidates = menuItems.flatMap { spec ->
            (listOf(spec.name) + spec.aliases)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .map { alias -> alias to spec.posName }
        }.sortedByDescending { it.first.length }

        val counts = LinkedHashMap<String, Int>()
        var cursor = 0
        val normalized = text.replace(",", " ")

        while (cursor < normalized.length) {
            var matchedAt = -1
            var matchedAlias = ""
            var matchedPosName = ""
            for ((alias, posName) in candidates) {
                val idx = normalized.indexOf(alias, startIndex = cursor, ignoreCase = true)
                if (idx >= 0 && (matchedAt < 0 || idx < matchedAt || (idx == matchedAt && alias.length > matchedAlias.length))) {
                    matchedAt = idx
                    matchedAlias = alias
                    matchedPosName = posName
                }
            }
            if (matchedAt < 0) break
            val afterIdx = matchedAt + matchedAlias.length
            val tail = normalized.substring(afterIdx).take(14)
            val (qty, consumed) = parseLeadingQty(tail)
            counts[matchedPosName] = (counts[matchedPosName] ?: 0) + qty
            cursor = afterIdx + consumed
        }
        return counts.entries.map { it.key to it.value }
    }

    private fun parseLeadingQty(tail: String): Pair<Int, Int> {
        val numMatch = Regex("^\\s*(\\d{1,2})\\s*(개|그릇|인분|병|잔)?").find(tail)
        if (numMatch != null) {
            val q = numMatch.groupValues[1].toIntOrNull()?.coerceIn(1, 30) ?: 1
            return q to numMatch.range.last + 1
        }
        val trimmed = tail.trimStart()
        val leadingSpaces = tail.length - trimmed.length
        for ((word, q) in KOREAN_QTY_MAP) {
            if (trimmed.startsWith(word)) {
                val after = trimmed.substring(word.length)
                val unit = Regex("^\\s*(개|그릇|인분|병|잔)?").find(after)
                val extra = unit?.value?.length ?: 0
                return q to (leadingSpaces + word.length + extra)
            }
        }
        return 1 to 0
    }
}

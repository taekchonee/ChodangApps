package com.chodang.unified

import com.chodang.unified.client.VoiceOrderParser
import com.chodang.unified.core.MenuItemSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOrderParserTest {

    private val sampleMenu = listOf(
        MenuItemSpec(id = "m1", name = "대표 정식", posName = "대표 정식", price = 12000, aliases = listOf("정식")),
        MenuItemSpec(id = "m2", name = "불고기 덮밥", posName = "불고기 덮밥", price = 11000, aliases = listOf("불고기", "덮밥")),
        MenuItemSpec(id = "m3", name = "돈까스", posName = "돈까스", price = 12000, aliases = listOf("돈가스")),
        MenuItemSpec(id = "s1", name = "공기밥", posName = "공기밥", price = 1000, extra = true, aliases = listOf("공기"))
    )

    @Test
    fun parsesMultiItemKoreanOrder() {
        val cmd = VoiceOrderParser.parse("5번 불고기 덮밥 2개, 공기밥 하나 주문", sampleMenu)
        assertTrue(cmd is VoiceOrderParser.ParsedCommand.Order)
        val order = cmd as VoiceOrderParser.ParsedCommand.Order
        assertEquals("5", order.table)
        assertEquals(listOf("불고기 덮밥" to 2, "공기밥" to 1), order.items)
    }

    @Test
    fun parsesPackingOrderAndCheckout() {
        val pack = VoiceOrderParser.parse("포장 3번 돈가스 두 개", sampleMenu)
        assertTrue(pack is VoiceOrderParser.ParsedCommand.Order)
        val packOrder = pack as VoiceOrderParser.ParsedCommand.Order
        assertEquals("포장3", packOrder.table)
        assertEquals(listOf("돈까스" to 2), packOrder.items)

        val checkout = VoiceOrderParser.parse("7번 카드 계산", sampleMenu)
        assertTrue(checkout is VoiceOrderParser.ParsedCommand.Checkout)
        assertEquals("7", (checkout as VoiceOrderParser.ParsedCommand.Checkout).table)
    }

    @Test
    fun parsesPartialCookCommand() {
        val part = VoiceOrderParser.parse("4번 대표 정식 1개 조리완료", sampleMenu)
        assertTrue(part is VoiceOrderParser.ParsedCommand.PartialCook)
        val p = part as VoiceOrderParser.ParsedCommand.PartialCook
        assertEquals("4", p.table)
        assertEquals("대표 정식", p.itemName)
        assertEquals(1, p.qty)
    }

    @Test
    fun rejectsUnknownMenuGracefully() {
        val unk = VoiceOrderParser.parse("2번 없는메뉴 1개", sampleMenu)
        assertTrue(unk is VoiceOrderParser.ParsedCommand.Unknown)
    }
}

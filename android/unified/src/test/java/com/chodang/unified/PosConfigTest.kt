package com.chodang.unified

import com.chodang.unified.core.PosConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PosConfigTest {

    @Test
    fun zeroKnowledgeDefaultsStartUnconfigured() {
        val cfg = PosConfig.EMPTY
        assertFalse(cfg.configured)
        assertFalse(cfg.matchesPackage("com.kicc.easypos.tablet"))
        assertFalse(cfg.matchesPackage("com.any.pos"))
        assertFalse(cfg.isSaleWindow("com.any.pos.SaleActivity"))
        assertFalse(cfg.isTableLabel("5"))
        assertNull(cfg.parseAmount("34,000원"))
        assertFalse(cfg.receiptSkip.enabled)
    }

    @Test
    fun loadedPosConfigMatchesInjectedRulesOnly() {
        val injectedJson = """
            {
              "id": "custom-pos-v2",
              "displayName": "테스트 포스",
              "explicitPackage": "com.example.custompos",
              "windows": { "saleClassSuffix": "OrderDetailActivity", "dialogClassContains": "AlertDialog" },
              "regexRules": {
                "tableLabel": "^(\\d{1,3}|포장\\s*\\d{0,3})$",
                "amount": "[\\d,]{3,}\\s*원",
                "itemQty": "^(.*\\D)\\s+(\\d{1,3})$",
                "saleTableHeader": "(테이블|포장)\\s*/\\s*(\\d+)",
                "priceSuffix": "\\s*-?[0-9][0-9,]*원$"
              },
              "selectors": { "closeBtnIdSuffix": "ivClose", "discountBtnText": "할인적용", "serviceBtnText": "서비스추가" },
              "dialogRules": { "cancelRegex": "취소\\s*하시겠", "payRegex": "결제(가)?\\s*완료" },
              "receiptSkip": { "enabled": true, "delaySec": 3, "triggerTexts": ["영수증발행"], "skipBtnText": "건너뛰기" }
            }
        """.trimIndent()

        val cfg = PosConfig.fromJsonString(injectedJson)
        assertTrue(cfg.configured)
        assertEquals("custom-pos-v2", cfg.id)
        assertTrue(cfg.matchesPackage("com.example.custompos"))
        assertFalse(cfg.matchesPackage("com.other.pos"))
        assertTrue(cfg.isSaleWindow("com.example.custompos.OrderDetailActivity"))
        assertTrue(cfg.isTableLabel("5"))
        assertEquals(34000L, cfg.parseAmount("총 34,000원"))
        assertEquals("불고기 덮밥" to 2, cfg.parseItemQty("불고기 덮밥 2"))
        assertEquals("5", cfg.parseSaleTable("테이블 / 5"))
        assertTrue(cfg.isPayText("카드 결제가 완료되었습니다"))
        assertEquals("com.example.custompos:id/ivClose", cfg.closeBtnViewId("com.example.custompos"))
        assertEquals(3, cfg.receiptSkip.delaySec)
        assertEquals("건너뛰기", cfg.receiptSkip.skipBtnText)
    }
}

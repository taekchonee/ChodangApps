package com.chodang.unified

import com.chodang.unified.core.PosConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PosConfigTest {

    @Test
    fun easyPosDefaultsMatchExpectedScreensAndText() {
        val cfg = PosConfig()

        assertTrue(cfg.matchesPackage("com.kicc.easypos.tablet"))
        assertFalse(cfg.matchesPackage("com.other.unrelated.app"))
        assertTrue(cfg.isSaleWindow("com.kicc.easypos.tablet.EasySale"))
        assertTrue(cfg.isAlertDialog("android.app.AlertDialog"))

        assertTrue(cfg.isTableLabel("5"))
        assertTrue(cfg.isTableLabel("포장 2"))
        assertFalse(cfg.isTableLabel("합계 금액"))

        assertEquals(34000L, cfg.parseAmount("총 34,000원"))
        assertEquals("불고기 덮밥" to 2, cfg.parseItemQty("불고기 덮밥 2"))
        assertEquals("5", cfg.parseSaleTable("테이블 / 5"))
        assertEquals("포장2", cfg.parseSaleTable("포장 / 2"))
        assertNull(cfg.parseSaleTable("메뉴 목록"))

        assertTrue(cfg.isCancelText("전체 취소하시겠습니까?"))
        assertTrue(cfg.isPayText("카드 결제가 완료되었습니다"))
        assertFalse(cfg.isPayText("메뉴 추가됨"))
    }

    @Test
    fun customPosConfigHotReloadOverridesRules() {
        val customJson = """
            {
              "id": "custom-pos-v2",
              "displayName": "테스트 포스",
              "explicitPackage": "com.example.custompos",
              "windows": { "saleClassSuffix": "OrderDetailActivity" },
              "selectors": { "closeBtnIdSuffix": "ivClose", "discountBtnText": "할인적용", "serviceBtnText": "서비스추가" },
              "receiptSkip": { "enabled": true, "delaySec": 3, "triggerTexts": ["영수증발행"], "skipBtnText": "건너뛰기" }
            }
        """.trimIndent()

        val cfg = PosConfig.fromJsonString(customJson)
        assertEquals("custom-pos-v2", cfg.id)
        assertTrue(cfg.matchesPackage("com.example.custompos"))
        assertFalse(cfg.matchesPackage("com.kicc.easypos.tablet"))
        assertTrue(cfg.isSaleWindow("com.example.custompos.OrderDetailActivity"))
        assertEquals("com.example.custompos:id/ivClose", cfg.closeBtnViewId("com.example.custompos"))
        assertEquals(3, cfg.receiptSkip.delaySec)
        assertEquals("건너뛰기", cfg.receiptSkip.skipBtnText)
    }
}

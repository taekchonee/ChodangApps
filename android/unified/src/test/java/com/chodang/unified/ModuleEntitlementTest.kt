package com.chodang.unified

import com.chodang.unified.core.ModuleEntitlement
import com.chodang.unified.pos.UiTreeScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleEntitlementTest {

    @Test
    fun defaultsDisablePaidLteAndRoundTrip() {
        val def = ModuleEntitlement()
        assertFalse(def.addonLte)
        assertTrue(def.serving && def.kds && def.voice && def.tablet)

        val custom = ModuleEntitlement(serving = true, kds = false, voice = true, tablet = false, addonLte = true)
        val restored = ModuleEntitlement.fromJson(custom.toJson())
        assertEquals(custom, restored)
    }

    @Test
    fun uiTreeScannerMasksSensitiveNumbers() {
        assertEquals("전화 [PHONE] 확인", UiTreeScanner.maskSensitiveText("전화 010-1234-5678 확인"))
        assertEquals("카드 [CARD] 승인", UiTreeScanner.maskSensitiveText("카드 1234-5678-9012-3456 승인"))
        assertEquals("승인번호 [NUM]", UiTreeScanner.maskSensitiveText("승인번호 987654321"))
    }
}

package com.chodang.unified.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.chodang.unified.client.StaffAlertService
import com.chodang.unified.core.DeviceRole
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.net.PosHubService

/**
 * 단일 APK 진입점. 저장된 기기 역할에 따라 필요한 백그라운드 서비스만 켠 뒤
 * 하이브리드 WebView 액티비티로 즉시 이동합니다.
 */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = RolePrefs(this)
        when (prefs.role) {
            DeviceRole.POS -> runCatching { PosHubService.start(this) }
            DeviceRole.KDS, DeviceRole.STAFF -> if (prefs.alertsEnabled) runCatching { StaffAlertService.start(this) }
            DeviceRole.TABLET, DeviceRole.UNSET -> {}
        }
        startActivity(Intent(this, UnifiedWebActivity::class.java))
        finish()
    }
}

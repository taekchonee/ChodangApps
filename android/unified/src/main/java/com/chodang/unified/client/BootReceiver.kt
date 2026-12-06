package com.chodang.unified.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.chodang.unified.core.DeviceRole
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.net.PosHubService

/**
 * 재부팅·업데이트 후 역할에 따라 포스 허브(POS) 또는 직원 알림 서비스(STAFF/KDS)만 자동 복구합니다.
 * 손님 태블릿(TABLET) 모드에서는 알림 서비스를 시작하지 않습니다.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = RolePrefs(context)
        when (prefs.role) {
            DeviceRole.POS -> runCatching { PosHubService.start(context) }
            DeviceRole.STAFF, DeviceRole.KDS -> if (prefs.alertsEnabled) runCatching { StaffAlertService.start(context) }
            else -> {}
        }
    }
}

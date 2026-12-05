package com.chodang.staff

import android.app.Activity
import android.content.Context
import android.content.Intent

/**
 * 한 앱을 기기별로 '직원 / KDS / 메뉴판' 모드로 쓰기 위한 전환 도우미.
 * - 모드는 기기에 저장되고, 앱을 켤 때 LauncherActivity 가 그 모드 화면으로 보냄
 * - 메뉴판(손님용) 모드에서는 직원용 알림 서비스·부팅 자동 시작을 하지 않음
 * - KDS 모드는 직원 모드와 같은 알림을 받음
 */
object ModeSwitch {
    const val STAFF = "staff"
    const val KDS = "kds"
    const val MENU = "menu"

    fun current(ctx: Context): String = Prefs(ctx).deviceMode

    fun label(mode: String) = when (mode) { KDS -> "KDS(주방 화면)"; MENU -> "메뉴판"; else -> "주방" }

    /** 모드를 바꾸고 그 모드로 앱을 다시 시작한다. (화면 고정 중이면 먼저 풀어야 이동 가능) */
    fun switchTo(act: Activity, mode: String) {
        runCatching { act.stopLockTask() }
        val prefs = Prefs(act)
        val prevMode = prefs.deviceMode
        prefs.deviceMode = mode
        if (mode == MENU || prevMode == MENU) {
            // 손님 메뉴판 진입·해제 시 사장님 권한과 저장된 외부 LTE 주소를 초기화해 정보 유출 방지
            prefs.role = Prefs.ROLE_STAFF
            for (spName in listOf("kds", "tablet")) {
                val sp = act.getSharedPreferences(spName, Context.MODE_PRIVATE)
                if (sp.getString("host", null)?.contains(':') == true) {
                    sp.edit().remove("host").apply()
                }
            }
        }
        if (mode == KDS) {
            prefs.on = true
        }
        if (mode == MENU) runCatching { AlertService.stop(act.applicationContext) }
        else if (prefs.on) runCatching { AlertService.start(act.applicationContext) }
        act.startActivity(Intent(act, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        act.finish()
    }

    fun toStaff(act: Activity) = switchTo(act, STAFF)
}

package com.chodang.staff

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.chodang.staff.kds.KdsActivity
import com.chodang.staff.tablet.TabletActivity

/** 앱 아이콘을 누르면 처음 열리는 화면 없는 분기점: 이 기기에 저장된 모드의 화면으로 보낸다. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // KDS·직원 모드 기기는 여기서 직원 알림 서비스를 켜 둠 (이미 켜져 있으면 그대로)
        val p = Prefs(this)
        if (p.deviceMode == ModeSwitch.KDS) p.on = true
        if (p.on && p.deviceMode != ModeSwitch.MENU) runCatching { AlertService.start(this) }
        val target = when (ModeSwitch.current(this)) {
            ModeSwitch.KDS -> KdsActivity::class.java
            ModeSwitch.MENU -> TabletActivity::class.java
            else -> MainActivity::class.java
        }
        startActivity(Intent(this, target))
        finish()
    }
}

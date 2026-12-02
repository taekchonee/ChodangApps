package com.chodang.staff.balju

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager

/** 기본 SIM의 SmsManager (삼성 기기는 긴 문자 발송 시 READ_PHONE_STATE 포함 필요) */
object BaljuSms {
    val PERMS = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)

    fun granted(ctx: Context): Boolean =
        PERMS.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun manager(ctx: Context): SmsManager {
        val sub = SmsManager.getDefaultSmsSubscriptionId()
        return if (Build.VERSION.SDK_INT >= 31) {
            val base = ctx.getSystemService(SmsManager::class.java)
            if (sub >= 0) base.createForSubscriptionId(sub) else base
        } else {
            @Suppress("DEPRECATION")
            if (sub >= 0) SmsManager.getSmsManagerForSubscriptionId(sub) else SmsManager.getDefault()
        }
    }
}

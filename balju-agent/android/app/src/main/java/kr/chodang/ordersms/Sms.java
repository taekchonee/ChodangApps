package kr.chodang.ordersms;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.telephony.SmsManager;

/** 기본 SIM 의 SmsManager (삼성은 긴 문자 발송 시 READ_PHONE_STATE 도 필요) */
final class Sms {
    static final String[] PERMS = {Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE};

    static boolean granted(Context c) {
        for (String p : PERMS) if (c.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    static SmsManager manager(Context c) {
        int sub = SmsManager.getDefaultSmsSubscriptionId();
        if (Build.VERSION.SDK_INT >= 31) {
            SmsManager base = c.getSystemService(SmsManager.class);
            return sub >= 0 ? base.createForSubscriptionId(sub) : base;
        }
        return sub >= 0 ? SmsManager.getSmsManagerForSubscriptionId(sub) : SmsManager.getDefault();
    }
}

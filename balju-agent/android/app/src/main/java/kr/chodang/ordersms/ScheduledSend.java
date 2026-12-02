package kr.chodang.ordersms;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.telephony.SmsManager;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Locale;

/**
 * 예약 발송 (한 번에 한 건). 정한 시각에 한 번 깨어나 문자를 보내고 시트에 기록합니다.
 * job: {at, to, name, msg, kind:"ordered"|"log", body:{...웹앱에 보낼 내용}, sending, failed}
 */
public final class ScheduledSend {
    static final String FIRE = "kr.chodang.ordersms.SCHED_FIRE";
    static final String SENT = "kr.chodang.ordersms.SCHED_SENT";

    static JSONObject get(Context c) {
        String s = Net.prefs(c).getString("sched", "");
        if (s.isEmpty()) return null;
        try { return new JSONObject(s); } catch (Exception e) { return null; }
    }

    private static void save(Context c, JSONObject j) { Net.prefs(c).edit().putString("sched", j.toString()).apply(); }

    static void set(Context c, JSONObject job) { save(c, job); arm(c); }

    static void cancel(Context c) {
        Net.prefs(c).edit().remove("sched").remove("schedParts").remove("schedFailed").apply();
        am(c).cancel(fireIntent(c));
    }

    /** 알람 등록 (부팅 후에도 호출) */
    static void arm(Context c) {
        JSONObject j = get(c);
        if (j == null || j.optBoolean("sending") || j.optBoolean("failed")) return;
        long at = j.optLong("at");
        if (at < System.currentTimeMillis() - 60_000) {
            DailyAlarm.notify(c, 3, "예약 발송 시간이 지났어요", "휴대폰이 꺼져 있어 보내지 못했어요. 앱에서 [지금 보내기]를 눌러 주세요.");
            return;
        }
        AlarmManager am = am(c);
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fireIntent(c));
        else am.setWindow(AlarmManager.RTC_WAKEUP, at, 3 * 60_000, fireIntent(c));
    }

    /** 지금 바로 보내기 */
    static void fireNow(Context c) {
        am(c).cancel(fireIntent(c));
        JSONObject j = get(c);
        if (j != null) { try { j.put("failed", false); } catch (Exception ignored) { } save(c, j); }
        c.sendBroadcast(new Intent(c, Receiver.class).setAction(FIRE));
    }

    static String timeLabel(long at) {
        Calendar t = Calendar.getInstance();
        t.setTimeInMillis(at);
        Calendar now = Calendar.getInstance();
        boolean today = t.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR) && t.get(Calendar.YEAR) == now.get(Calendar.YEAR);
        return (today ? "오늘 " : "내일 ") + String.format(Locale.KOREA, "%02d:%02d", t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE));
    }

    private static AlarmManager am(Context c) { return c.getSystemService(AlarmManager.class); }

    private static PendingIntent fireIntent(Context c) {
        return PendingIntent.getBroadcast(c, 200, new Intent(c, Receiver.class).setAction(FIRE), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void fail(Context c, String why) {
        JSONObject j = get(c);
        if (j != null) { try { j.put("sending", false); j.put("failed", true); } catch (Exception ignored) { } save(c, j); }
        DailyAlarm.notify(c, 3, "예약 발송 실패", why + "\n앱을 열어 [지금 보내기]를 눌러 주세요.");
        c.sendBroadcast(new Intent(MainActivity.ACTION_CHANGED).setPackage(c.getPackageName()));
    }

    public static class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            Context app = c.getApplicationContext();
            if (FIRE.equals(i.getAction())) fire(app);
            else if (SENT.equals(i.getAction())) onPart(app, getResultCode() == Activity.RESULT_OK, this);
        }

        private static void fire(Context c) {
            JSONObject j = get(c);
            if (j == null || j.optBoolean("sending")) return;
            try {
                if (!Sms.granted(c)) { fail(c, "SMS·전화 권한이 없어요. 앱을 열어 권한을 허용해 주세요."); return; }
                SmsManager sms = Sms.manager(c);
                ArrayList<String> parts = sms.divideMessage(j.optString("msg"));
                ArrayList<PendingIntent> sent = new ArrayList<>();
                for (int k = 0; k < parts.size(); k++)
                    sent.add(PendingIntent.getBroadcast(c, 300 + k, new Intent(c, Receiver.class).setAction(SENT), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
                j.put("sending", true);
                save(c, j);
                Net.prefs(c).edit().putInt("schedParts", parts.size()).putBoolean("schedFailed", false).apply();
                sms.sendMultipartTextMessage(j.optString("to").replaceAll("[^0-9]", ""), null, parts, sent, null);
            } catch (Exception e) {
                fail(c, "발송 오류: " + e.getMessage());
            }
        }

        private static synchronized void onPart(Context c, boolean ok, BroadcastReceiver r) {
            SharedPreferences p = Net.prefs(c);
            int left = p.getInt("schedParts", 1) - 1;
            boolean failed = p.getBoolean("schedFailed", false) || !ok;
            p.edit().putInt("schedParts", left).putBoolean("schedFailed", failed).apply();
            if (left > 0) return;
            if (failed) { fail(c, "문자를 보내지 못했어요 (신호/요금제 확인)."); return; }
            JSONObject j = get(c);
            if (j == null) return;
            PendingResult pr = r.goAsync();
            new Thread(() -> {
                String text = j.optString("name") + "에 " + timeLabel(j.optLong("at")) + " 예약 문자를 보냈어요.";
                try {
                    Net.request(c, j.optString("kind"), null, j.optJSONObject("body"));
                    text += "\n시트에도 기록했어요.";
                } catch (Exception e) {
                    text += "\n시트 기록은 실패했어요: " + e.getMessage();
                }
                Net.prefs(c).edit().remove("sched").remove("schedParts").remove("schedFailed").apply();
                DailyAlarm.notify(c, 2, "예약 발주 완료", text);
                c.sendBroadcast(new Intent(MainActivity.ACTION_CHANGED).setPackage(c.getPackageName()));
                pr.finish();
            }).start();
        }
    }
}

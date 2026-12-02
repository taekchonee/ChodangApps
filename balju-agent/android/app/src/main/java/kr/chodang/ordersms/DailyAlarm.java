package kr.chodang.ordersms;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;

/**
 * 매일 정해진 시각(기본 18:15)에 한 번 깨어나 오늘 추천을 받아 알림을 띄웁니다.
 * 상주하지 않으므로 배터리를 거의 쓰지 않습니다.
 */
public final class DailyAlarm {
    static final String ACTION = "kr.chodang.ordersms.DAILY";
    static final String CHANNEL = "daily";

    static boolean enabled(Context c) { return Net.prefs(c).getBoolean("notify", true); }
    static int hour(Context c) { return Net.prefs(c).getInt("notifyH", 18); }
    static int minute(Context c) { return Net.prefs(c).getInt("notifyM", 15); }

    static void set(Context c, boolean on, int h, int m) {
        Net.prefs(c).edit().putBoolean("notify", on).putInt("notifyH", h).putInt("notifyM", m).apply();
        schedule(c);
    }

    static void schedule(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent pi = pending(c);
        am.cancel(pi);
        if (!enabled(c)) return;
        Calendar t = Calendar.getInstance();
        t.set(Calendar.HOUR_OF_DAY, hour(c));
        t.set(Calendar.MINUTE, minute(c));
        t.set(Calendar.SECOND, 0);
        t.set(Calendar.MILLISECOND, 0);
        if (t.getTimeInMillis() <= System.currentTimeMillis() + 30_000) t.add(Calendar.DAY_OF_MONTH, 1);
        // 정확한 시각에 (USE_EXACT_ALARM 은 설치 시 허용됨). 안 되면 대략적인 알람으로
        if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.getTimeInMillis(), pi);
        else am.setWindow(AlarmManager.RTC_WAKEUP, t.getTimeInMillis(), 5 * 60_000, pi);
    }

    private static PendingIntent pending(Context c) {
        Intent i = new Intent(c, Receiver.class).setAction(ACTION);
        return PendingIntent.getBroadcast(c, 100, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static final String ACTION_PASS = "kr.chodang.ordersms.PASS";

    static void notify(Context c, String title, String text) { notify(c, 1, title, text, null); }

    static void notify(Context c, int id, String title, String text) { notify(c, id, title, text, null); }

    /** passNames 가 있으면 [패스 (재고 있음)] 버튼을 붙임 → 앱을 안 열고 오늘 추천을 며칠 보류 */
    static void notify(Context c, int id, String title, String text, String[] passNames) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "오늘 발주 알림", NotificationManager.IMPORTANCE_HIGH));
        Intent open = new Intent(c, MainActivity.class).putExtra("refresh", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_cart)
                .setColor(0xFF12805C)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true);
        if (passNames != null && passNames.length > 0) {
            Intent pass = new Intent(c, Receiver.class).setAction(ACTION_PASS).putExtra("names", passNames);
            PendingIntent ppi = PendingIntent.getBroadcast(c, 101, pass, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(c, R.drawable.ic_check), "패스 (재고 있음)", ppi).build());
            b.addAction(new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(c, R.drawable.ic_cart), "골라서 발주",
                    PendingIntent.getActivity(c, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
        }
        try { nm.notify(id, b.build()); } catch (SecurityException ignored) { }
    }

    public static class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (ACTION_PASS.equals(a)) { pass(c, i.getStringArrayExtra("names")); return; }
            if (!ACTION.equals(a)) { schedule(c); ScheduledSend.arm(c); return; } // 부팅/업데이트 후 다시 예약
            PendingResult pr = goAsync();
            Context app = c.getApplicationContext();
            new Thread(() -> {
                String title = "오늘 발주 확인", text = "오늘 발주할 품목을 확인해 주세요.";
                String[] names = null;
                try {
                    JSONObject r = Net.request(app, "recommend", null, null);
                    JSONArray list = r.optJSONArray("list");
                    int n = list == null ? 0 : list.length();
                    if (n == 0) {
                        title = "오늘은 발주 추천이 없습니다";
                        text = "주기상 급한 품목이 없어요. 필요하면 앱에서 직접 추가하세요.";
                    } else {
                        StringBuilder sb = new StringBuilder();
                        for (int k = 0; k < Math.min(n, 4); k++) sb.append(k == 0 ? "" : ", ").append(list.optJSONObject(k).optString("name"));
                        if (n > 4) sb.append(" 외 ").append(n - 4).append("개");
                        title = "오늘 발주 추천 " + n + "개";
                        text = sb + "\n재고가 충분하면 [패스], 아니면 눌러서 골라 주세요.";
                        names = new String[n];
                        for (int k = 0; k < n; k++) names[k] = list.optJSONObject(k).optString("name");
                    }
                } catch (Exception ignored) { }
                DailyAlarm.notify(app, 1, title, text, names);
                schedule(app);
                pr.finish();
            }).start();
        }

        /** 알림의 [패스]: 오늘 추천 품목을 며칠 보류 (문자는 보내지 않음) */
        private void pass(Context c, String[] names) {
            if (names == null || names.length == 0) return;
            PendingResult pr = goAsync();
            Context app = c.getApplicationContext();
            DailyAlarm.notify(app, 1, "패스 처리 중…", "오늘 추천 " + names.length + "개를 보류하고 있어요.");
            new Thread(() -> {
                try {
                    JSONArray a = new JSONArray();
                    for (String n : names) a.put(n);
                    JSONObject r = Net.request(app, "skip", null, new JSONObject().put("names", a));
                    JSONArray s = r.optJSONArray("snoozed");
                    StringBuilder sb = new StringBuilder();
                    if (s != null) for (int k = 0; k < Math.min(s.length(), 4); k++)
                        sb.append(k == 0 ? "" : ", ").append(s.optJSONObject(k).optString("name")).append("(~").append(s.optJSONObject(k).optString("until")).append(")");
                    if (s != null && s.length() > 4) sb.append(" 외 ").append(s.length() - 4).append("개");
                    DailyAlarm.notify(app, 1, "오늘은 패스했어요", "추천 " + names.length + "개는 내일 다시 알려드릴게요.");
                } catch (Exception e) {
                    DailyAlarm.notify(app, 1, "패스하지 못했어요", "연결을 확인하고 앱에서 다시 시도해 주세요. (" + e.getMessage() + ")");
                }
                pr.finish();
            }).start();
        }
    }
}

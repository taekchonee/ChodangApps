package com.chodang.staff.balju

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import com.chodang.staff.MainActivity
import com.chodang.staff.Prefs
import com.chodang.staff.R
import com.chodang.staff.UiColors
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.concurrent.thread

/**
 * 매일 정해진 시각(기본 18:15)에 한 번 깨어나 오늘 발주 추천을 받아 알림을 띄운다.
 * 사장님 전용 모드가 켜져 있고 웹앱 주소가 설정되어 있을 때만 예약된다.
 */
object BaljuDailyAlarm {
    const val ACTION = "com.chodang.staff.BALJU_DAILY"
    const val ACTION_PASS = "com.chodang.staff.BALJU_PASS"
    const val CHANNEL = "balju_daily"
    const val NOTIF_DAILY = 201
    const val NOTIF_SCHED_OK = 202
    const val NOTIF_SCHED_ERR = 203

    fun enabled(ctx: Context): Boolean {
        val p = BaljuNet.prefs(ctx)
        // 웹앱이 처음부터 빌드 설정에 들어 있으면 기본 켜짐, 아니면 사용자가 켤 때까지 꺼짐(직원 폰 방해 방지)
        return p.getBoolean("notify", BaljuNet.hasConfig(ctx))
    }

    fun hour(ctx: Context): Int = BaljuNet.prefs(ctx).getInt("notifyH", 18)
    fun minute(ctx: Context): Int = BaljuNet.prefs(ctx).getInt("notifyM", 15)

    fun set(ctx: Context, on: Boolean, h: Int, m: Int) {
        BaljuNet.prefs(ctx).edit()
            .putBoolean("notify", on)
            .putInt("notifyH", h)
            .putInt("notifyM", m)
            .apply()
        schedule(ctx)
    }

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = pending(ctx)
        am.cancel(pi)
        if (!Prefs(ctx).ownerMode || !enabled(ctx) || !BaljuNet.hasConfig(ctx)) return

        val t = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour(ctx))
            set(Calendar.MINUTE, minute(ctx))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 30_000L) add(Calendar.DAY_OF_MONTH, 1)
        }
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.timeInMillis, pi)
        } else {
            am.setWindow(AlarmManager.RTC_WAKEUP, t.timeInMillis, 5 * 60_000L, pi)
        }
    }

    private fun pending(ctx: Context): PendingIntent {
        val i = Intent(ctx, Receiver::class.java).setAction(ACTION)
        return PendingIntent.getBroadcast(
            ctx, 4100, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun notify(ctx: Context, id: Int = NOTIF_DAILY, title: String, text: String, passNames: Array<String>? = null) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "오늘 발주 알림", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = Intent(ctx, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_BALJU)
            .putExtra(MainActivity.EXTRA_BALJU_REFRESH, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPi = PendingIntent.getActivity(
            ctx, 4102, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx)
        }
        b.setSmallIcon(R.drawable.ic_cart)
            .setColor(UiColors.PRIMARY)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openPi)
            .setAutoCancel(true)

        if (!passNames.isNullOrEmpty()) {
            val passIntent = Intent(ctx, Receiver::class.java)
                .setAction(ACTION_PASS)
                .putExtra("names", passNames)
            val passPi = PendingIntent.getBroadcast(
                ctx, 4101, passIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, R.drawable.ic_check),
                    "패스 (재고 있음)",
                    passPi
                ).build()
            )
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, R.drawable.ic_cart),
                    "골라서 발주",
                    openPi
                ).build()
            )
        }
        runCatching { nm.notify(id, b.build()) }
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PASS -> pass(ctx, intent.getStringArrayExtra("names"))
                ACTION -> fetchAndNotify(ctx)
                else -> {
                    schedule(ctx)
                    BaljuScheduledSend.arm(ctx)
                }
            }
        }

        private fun fetchAndNotify(ctx: Context) {
            val pr = goAsync()
            val app = ctx.applicationContext
            thread(name = "balju-daily", isDaemon = true) {
                var title = "오늘 발주 확인"
                var text = "오늘 발주할 품목을 확인해 주세요."
                var names: Array<String>? = null
                runCatching {
                    val r = BaljuNet.request(app, "recommend")
                    val list = r.optJSONArray("list")
                    val n = list?.length() ?: 0
                    if (n == 0) {
                        title = "오늘은 발주 추천이 없습니다"
                        text = "주기상 급한 품목이 없어요. 필요하면 앱에서 직접 추가하세요."
                    } else {
                        val preview = (0 until minOf(n, 4)).joinToString(", ") {
                            list!!.optJSONObject(it).optString("name")
                        } + if (n > 4) " 외 ${n - 4}개" else ""
                        title = "오늘 발주 추천 ${n}개"
                        text = "$preview\n재고가 충분하면 [패스], 아니면 눌러서 골라 주세요."
                        names = Array(n) { list!!.optJSONObject(it).optString("name") }
                    }
                }.onFailure { e ->
                    title = "오늘 발주 추천을 불러오지 못했어요"
                    text = "연결을 확인하고 앱에서 직접 확인해 주세요. (${e.message ?: "연결 오류"})"
                }
                notify(app, NOTIF_DAILY, title, text, names)
                schedule(app)
                pr.finish()
            }
        }

        private fun pass(ctx: Context, names: Array<String>?) {
            if (names.isNullOrEmpty()) return
            val pr = goAsync()
            val app = ctx.applicationContext
            notify(app, NOTIF_DAILY, "패스 처리 중…", "오늘 추천 ${names.size}개를 보류하고 있어요.")
            thread(name = "balju-pass", isDaemon = true) {
                try {
                    val arr = JSONArray()
                    names.forEach { arr.put(it) }
                    BaljuNet.request(app, "skip", body = JSONObject().put("names", arr))
                    notify(app, NOTIF_DAILY, "오늘은 패스했어요", "추천 ${names.size}개는 내일 다시 알려드릴게요.")
                } catch (e: Exception) {
                    notify(app, NOTIF_DAILY, "패스하지 못했어요", "연결을 확인하고 앱에서 다시 시도해 주세요. (${e.message})")
                }
                pr.finish()
            }
        }
    }
}

package com.chodang.staff.balju

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 예약 발송 (한 번에 한 건). 정한 시각에 깨어나 문자를 보내고 시트에 기록한다.
 * job JSON: {at, to, name, msg, kind:"ordered"|"log", body:{...}, sending, failed}
 */
object BaljuScheduledSend {
    const val FIRE = "com.chodang.staff.BALJU_SCHED_FIRE"
    const val SENT = "com.chodang.staff.BALJU_SCHED_SENT"
    const val ACTION_CHANGED = "com.chodang.staff.BALJU_CHANGED"

    fun get(ctx: Context): JSONObject? {
        val s = BaljuNet.prefs(ctx).getString("sched", "") ?: ""
        if (s.isEmpty()) return null
        return runCatching { JSONObject(s) }.getOrNull()
    }

    private fun save(ctx: Context, j: JSONObject) {
        BaljuNet.prefs(ctx).edit().putString("sched", j.toString()).apply()
    }

    fun set(ctx: Context, job: JSONObject) {
        save(ctx, job)
        arm(ctx)
    }

    fun cancel(ctx: Context) {
        BaljuNet.prefs(ctx).edit().remove("sched").remove("schedParts").remove("schedFailed").apply()
        am(ctx).cancel(fireIntent(ctx))
    }

    /** 알람 등록 (부팅 후에도 호출). sending 상태가 2분 이상 고착되었으면 실패 복구 */
    fun arm(ctx: Context) {
        val j = get(ctx) ?: return
        if (j.optBoolean("sending")) {
            val sendingAt = j.optLong("sendingAt", 0L)
            if (sendingAt == 0L || System.currentTimeMillis() - sendingAt > 2 * 60_000L) {
                fail(ctx, "예약 문자 발송 응답 시간이 초과(2분)되었습니다.")
            }
            return
        }
        if (j.optBoolean("failed") || j.optBoolean("sheetFailed")) return
        val at = j.optLong("at")
        if (at < System.currentTimeMillis() - 60_000L) {
            BaljuDailyAlarm.notify(
                ctx,
                BaljuDailyAlarm.NOTIF_SCHED_ERR,
                "예약 발송 시간이 지났어요",
                "휴대폰이 꺼져 있어 보내지 못했어요. 앱의 발주 탭에서 [지금 보내기]를 눌러 주세요."
            )
            return
        }
        val alarm = am(ctx)
        if (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()) {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, fireIntent(ctx))
        } else {
            alarm.setWindow(AlarmManager.RTC_WAKEUP, at, 3 * 60_000L, fireIntent(ctx))
        }
    }

    /** 지금 바로 보내기 */
    fun fireNow(ctx: Context) {
        am(ctx).cancel(fireIntent(ctx))
        val j = get(ctx)
        if (j != null) {
            runCatching { j.put("failed", false) }
            save(ctx, j)
        }
        ctx.sendBroadcast(Intent(ctx, Receiver::class.java).setAction(FIRE))
    }

    fun timeLabel(at: Long): String {
        val t = Calendar.getInstance().apply { timeInMillis = at }
        val now = Calendar.getInstance()
        val today = t.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR) &&
            t.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        return (if (today) "오늘 " else "내일 ") +
            String.format(Locale.KOREA, "%02d:%02d", t.get(Calendar.HOUR_OF_DAY), t.get(Calendar.MINUTE))
    }

    private fun am(ctx: Context): AlarmManager = ctx.getSystemService(AlarmManager::class.java)

    private fun fireIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        4200,
        Intent(ctx, Receiver::class.java).setAction(FIRE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun fail(ctx: Context, why: String) {
        val j = get(ctx)
        if (j != null) {
            runCatching {
                j.put("sending", false)
                j.put("failed", true)
            }
            save(ctx, j)
        }
        BaljuDailyAlarm.notify(
            ctx,
            BaljuDailyAlarm.NOTIF_SCHED_ERR,
            "예약 발송 실패",
            "$why\n앱의 발주 탭을 열어 [지금 보내기]를 눌러 주세요."
        )
        ctx.sendBroadcast(Intent(ACTION_CHANGED).setPackage(ctx.packageName))
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val app = ctx.applicationContext
            when (intent.action) {
                FIRE -> fire(app)
                SENT -> onPart(app, resultCode == Activity.RESULT_OK, this)
            }
        }

        private fun fire(ctx: Context) {
            val j = get(ctx) ?: return
            if (j.optBoolean("sending")) {
                val sendingAt = j.optLong("sendingAt", 0L)
                if (sendingAt > 0L && System.currentTimeMillis() - sendingAt <= 2 * 60_000L) return
                j.put("sending", false)
            }
            if (j.optBoolean("smsSent") && j.optBoolean("sheetFailed")) {
                retrySheetOnly(ctx, j)
                return
            }
            try {
                if (!BaljuSms.granted(ctx)) {
                    fail(ctx, "SMS·전화 권한이 없어요. 앱을 열어 권한을 허용해 주세요.")
                    return
                }
                val sms = BaljuSms.manager(ctx)
                val parts = sms.divideMessage(j.optString("msg"))
                val sent = ArrayList<PendingIntent>(parts.size)
                for (k in parts.indices) {
                    sent.add(
                        PendingIntent.getBroadcast(
                            ctx,
                            4300 + k,
                            Intent(ctx, Receiver::class.java).setAction(SENT),
                            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                        )
                    )
                }
                j.put("sending", true)
                j.put("sendingAt", System.currentTimeMillis())
                save(ctx, j)
                BaljuNet.prefs(ctx).edit().putInt("schedParts", parts.size).putBoolean("schedFailed", false).apply()
                sms.sendMultipartTextMessage(j.optString("to").replace(Regex("[^0-9]"), ""), null, parts, sent, null)
            } catch (e: Exception) {
                fail(ctx, "발송 오류: ${e.message}")
            }
        }

        private fun retrySheetOnly(ctx: Context, j: JSONObject) {
            j.put("sending", true)
            j.put("sendingAt", System.currentTimeMillis())
            save(ctx, j)
            thread(name = "balju-sheet-retry", isDaemon = true) {
                try {
                    BaljuNet.request(ctx, j.optString("kind"), body = j.optJSONObject("body"))
                    BaljuNet.prefs(ctx).edit().remove("sched").remove("schedParts").remove("schedFailed").apply()
                    BaljuDailyAlarm.notify(ctx, BaljuDailyAlarm.NOTIF_SCHED_OK, "예약 발주 완료", "${j.optString("name")} 시트 기록을 완료했어요.")
                } catch (e: Exception) {
                    runCatching {
                        j.put("sending", false)
                        j.put("sheetFailed", true)
                        j.put("sheetErr", e.message ?: "시트 기록 실패")
                        save(ctx, j)
                    }
                    BaljuDailyAlarm.notify(ctx, BaljuDailyAlarm.NOTIF_SCHED_ERR, "시트 기록 재시도 실패", "문자는 이미 보냈습니다. 시트 기록만 다시 눌러 주세요: ${e.message}")
                }
                ctx.sendBroadcast(Intent(ACTION_CHANGED).setPackage(ctx.packageName))
            }
        }

        @Synchronized
        private fun onPart(ctx: Context, ok: Boolean, receiver: BroadcastReceiver) {
            val p = BaljuNet.prefs(ctx)
            val left = p.getInt("schedParts", 1) - 1
            val failed = p.getBoolean("schedFailed", false) || !ok
            p.edit().putInt("schedParts", left).putBoolean("schedFailed", failed).apply()
            if (left > 0) return
            if (failed) {
                fail(ctx, "문자를 보내지 못했어요 (신호/요금제 확인).")
                return
            }
            val j = get(ctx) ?: return
            val pr = receiver.goAsync()
            thread(name = "balju-sched-log", isDaemon = true) {
                val baseText = "${j.optString("name")}에 ${timeLabel(j.optLong("at"))} 예약 문자를 보냈어요."
                try {
                    BaljuNet.request(ctx, j.optString("kind"), body = j.optJSONObject("body"))
                    BaljuNet.prefs(ctx).edit().remove("sched").remove("schedParts").remove("schedFailed").apply()
                    BaljuDailyAlarm.notify(ctx, BaljuDailyAlarm.NOTIF_SCHED_OK, "예약 발주 완료", "$baseText\n시트에도 기록했어요.")
                } catch (e: Exception) {
                    runCatching {
                        j.put("sending", false)
                        j.put("failed", false)
                        j.put("smsSent", true)
                        j.put("sheetFailed", true)
                        j.put("sheetErr", e.message ?: "시트 오류")
                        save(ctx, j)
                    }
                    BaljuDailyAlarm.notify(ctx, BaljuDailyAlarm.NOTIF_SCHED_ERR, "예약 문자 완료 · 시트 기록 실패", "$baseText\n시트 기록은 실패했어요: ${e.message}\n앱의 발주 탭에서 [시트만 다시 기록]을 눌러 주세요.")
                }
                ctx.sendBroadcast(Intent(ACTION_CHANGED).setPackage(ctx.packageName))
                pr.finish()
            }
        }
    }
}

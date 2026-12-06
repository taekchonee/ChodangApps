package com.chodang.unified.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.chodang.unified.R
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.ui.LauncherActivity

/**
 * 포스(메인) 역할에서 로컬 HTTP/SSE 허브 서버(8080)와 mDNS 광고를 백그라운드에 상주시킵니다.
 */
class PosHubService : Service() {
    companion object {
        private const val CHANNEL_ID = "unified_pos_hub"
        private const val NOTIF_ID = 2001

        @Volatile
        var activePort: Int = 0
            private set

        @Volatile
        var onPortBound: ((Int) -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, PosHubService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            activePort = 0
            context.stopService(Intent(context, PosHubService::class.java))
        }
    }

    private var server: PosHubServer? = null
    private var advertiser: NsdAdvertiser? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val prefs = RolePrefs(this)
        val requestedPort = prefs.posPort
        val hub = PosHubServer(this, requestedPort)
        val actualPort = hub.start()
        server = hub
        activePort = actualPort
        if (actualPort > 0 && actualPort != requestedPort) {
            prefs.posPort = actualPort
        }
        advertiser = NsdAdvertiser(this).also { it.start(actualPort) }
        onPortBound?.invoke(actualPort)
    }

    override fun onDestroy() {
        activePort = 0
        advertiser?.stop()
        server?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "포스 로컬 허브", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, LauncherActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return b.setContentTitle("매장 스마트 허브 실행 중")
            .setContentText("주방·직원·테이블 기기와 로컬 와이파이로 연결됩니다.")
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

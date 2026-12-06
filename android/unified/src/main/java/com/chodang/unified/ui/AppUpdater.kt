package com.chodang.unified.ui

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * 개발·테스트 기간 동안 포스기에서 크롬을 다시 열지 않고 앱 안에서 버튼 한 번으로
 * 새 APK를 내려받아 덮어쓰기 업데이트하는 도우미 (URL은 기기 설정에서만 입력받아 저장).
 */
object AppUpdater {
    private val main = Handler(Looper.getMainLooper())

    fun normalizeApkUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
        return if (withScheme.endsWith(".apk", ignoreCase = true)) {
            withScheme
        } else {
            "$withScheme/unified-debug.apk"
        }
    }

    fun installFromUrl(activity: Activity, rawUrl: String, onMessage: (String) -> Unit) {
        val apkUrl = normalizeApkUrl(rawUrl)
        if (apkUrl.isBlank()) {
            onMessage("업데이트 서버 주소를 먼저 입력해 주세요.")
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            onMessage("처음 1번만 '이 출처의 앱 허용'을 켠 뒤 다시 눌러 주세요.")
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName))
            )
            return
        }
        onMessage("새 버전 다운로드 중...")
        thread {
            try {
                val sep = if ('?' in apkUrl) '&' else '?'
                val conn = (URL("${apkUrl}${sep}t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 60000
                    instanceFollowRedirects = true
                    useCaches = false
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw IllegalStateException("서버 응답 ${conn.responseCode}")
                    }
                    val total = conn.contentLengthLong
                    val pi = activity.packageManager.packageInstaller
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    val id = pi.createSession(params)
                    pi.openSession(id).use { s ->
                        s.openWrite("unified-update.apk", 0, if (total > 0) total else -1L).use { out ->
                            conn.inputStream.use { it.copyTo(out) }
                            s.fsync(out)
                        }
                        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                        val p = PendingIntent.getBroadcast(
                            activity,
                            id,
                            Intent(activity, InstallResultReceiver::class.java),
                            flags
                        )
                        s.commit(p.intentSender)
                    }
                } finally {
                    conn.disconnect()
                }
                main.post { onMessage("설치 창이 뜨면 '업데이트'를 눌러 주세요.") }
            } catch (e: Exception) {
                main.post { onMessage("업데이트 실패: ${e.message}") }
            }
        }
    }
}

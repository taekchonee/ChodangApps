package com.chodang.servemark

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/** PackageInstaller 설치 결과 수신 (Android 14+ 명시적 PendingIntent 대응) */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -99)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(context, "앱 업데이트가 완료되었습니다", Toast.LENGTH_LONG).show()
            }
            else -> {
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val hint = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "설치가 취소되었어요"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "서명이 달라 기존 앱을 지우고 다시 깔아야 해요"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "기기 저장 공간이 부족해요"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "이 기기와 맞지 않는 설치 파일이에요"
                    else -> raw.ifEmpty { "오류 코드 $status" }
                }
                Toast.makeText(context, "업데이트 실패: $hint", Toast.LENGTH_LONG).show()
            }
        }
    }
}

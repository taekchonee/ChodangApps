package com.chodang.unified.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/**
 * PackageInstaller 설치 결과 수신 (Android 8.1+ 및 14+ 대응).
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -99)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(context, "앱 업데이트가 완료되었습니다.", Toast.LENGTH_LONG).show()
            }
            else -> {
                val raw = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val hint = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "설치가 취소되었습니다."
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "서명이 달라 기존 앱을 먼저 지우고 설치해야 합니다."
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "기기 저장 공간이 부족합니다."
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "이 기기와 맞지 않는 APK입니다."
                    else -> raw.ifEmpty { "오류 코드 $status" }
                }
                Toast.makeText(context, "업데이트 실패: $hint", Toast.LENGTH_LONG).show()
            }
        }
    }
}

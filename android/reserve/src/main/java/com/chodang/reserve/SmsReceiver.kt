package com.chodang.reserve

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager

/** 문자를 받으면 ReplyRules 로 판단해서, 맞을 때만 자동 답장 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull() ?: return
        val rules = ReplyRules(context)
        // 긴 문자는 여러 조각으로 오므로 보낸 번호별로 합침
        msgs.groupBy { it.originatingAddress.orEmpty() }.forEach { (from, parts) ->
            if (from.isEmpty()) return@forEach
            val body = parts.joinToString("") { it.messageBody.orEmpty() }
            val d = rules.decide(from, body)
            if (!d.reply) {
                if (d.reason != "자동 답장 꺼짐" && d.reason != "예약 관련 단어 없음") rules.log(from, "건너뜀: ${d.reason}")
                return@forEach
            }
            // 먼저 '보냄'으로 기록한 뒤 발송 → 실패해도 같은 날 재발송하지 않음 (폭주·중복 방지가 우선)
            rules.markReplied(from)
            val ok = send(context, ReplyRules.normalize(from), rules.replyText())
            rules.log(from, if (ok) "답장 보냄 (${d.reason})" else "답장 실패 (문자 권한·유심 확인)")
        }
    }

    private fun send(ctx: Context, to: String, text: String): Boolean = runCatching {
        if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
        val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
        val parts = sm.divideMessage(text)
        if (parts.size > 1) sm.sendMultipartTextMessage(to, null, parts, null, null) else sm.sendTextMessage(to, null, text, null, null)
        true
    }.getOrDefault(false)
}

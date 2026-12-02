package com.chodang.reserve

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * 예약문자 자동답장 (예약 전용 세컨드 폰에 설치)
 * 손님이 태블릿 QR로 "초당예반 예약안내" 문자를 보내면, 예약 안내 + 네이버 예약 링크로 자동 답장합니다.
 * 기본은 꺼져 있고, 사장님이 이 화면에서 켜야 실제 문자가 나갑니다.
 */
class MainActivity : Activity() {

    private lateinit var rules: ReplyRules
    private lateinit var sw: Switch
    private lateinit var url: EditText
    private lateinit var tpl: EditText
    private lateinit var kw: EditText
    private lateinit var preview: TextView
    private lateinit var logView: TextView
    private lateinit var status: TextView
    private val updater by lazy { Updater(this, "reserve-reply.apk") }
    private val perms = arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)
    private val green = Color.parseColor("#2F7D3A")

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun label(t: String) = TextView(this).apply { text = t; textSize = 13f; setTextColor(Color.parseColor("#5F5E5A")); setPadding(0, dp(14), 0, dp(4)); typeface = Typeface.DEFAULT_BOLD }
    private fun field(lines: Int = 1, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
        inputType = type; if (lines > 1) { minLines = lines; gravity = Gravity.TOP or Gravity.START; isSingleLine = false }
        textSize = 15f
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.parseColor("#F6F4F0")); setStroke(dp(1), Color.parseColor("#E1DCD3")) }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(Color.WHITE); setStroke(dp(1), Color.parseColor("#E6E1D8")) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rules = ReplyRules(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(32)); setBackgroundColor(Color.parseColor("#FAF7F2")) }
        root.addView(TextView(this).apply { text = "예약문자 자동답장"; textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#1F1D1A")) })
        root.addView(TextView(this).apply {
            text = "‘예약’ 또는 ‘초당예반’이 들어간 문자에 같은 번호당 하루 한 번만 자동으로 답장해요. 휴대폰 번호(01…)에만 답장하고, 하루 ${rules.dailyCap}건이 넘으면 멈춰요."
            textSize = 14f; setTextColor(Color.parseColor("#5F5E5A")); setPadding(0, dp(6), 0, dp(14)); setLineSpacing(dp(3).toFloat(), 1f)
        })

        val c1 = card()
        status = TextView(this).apply { textSize = 15f; typeface = Typeface.DEFAULT_BOLD }
        sw = Switch(this).apply { text = "자동 답장 켜기"; textSize = 18f; typeface = Typeface.DEFAULT_BOLD; isChecked = rules.enabled }
        sw.setOnCheckedChangeListener { b, on -> if (on && !rules.enabled) { b.isChecked = false; askEnable() } else if (!on) { rules.enabled = false; refresh() } }
        c1.addView(sw); c1.addView(status)
        root.addView(c1)

        val c2 = card()
        c2.addView(label("네이버 예약 링크"))
        url = field(type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setText(rules.naverUrl); hint = "https://booking.naver.com/…" }
        c2.addView(url)
        c2.addView(label("답장 내용 ({url} 자리에 링크가 들어가요)"))
        tpl = field(lines = 5, type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply { setText(rules.template) }
        c2.addView(tpl)
        c2.addView(label("이 단어가 있을 때만 답장 (쉼표로 구분)"))
        kw = field().apply { setText(rules.keywords.joinToString(", ")) }
        c2.addView(kw)
        c2.addView(Button(this).apply { text = "저장"; setOnClickListener { save(); toast("저장했어요") } }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        c2.addView(label("손님이 받게 될 문자 미리 보기"))
        preview = TextView(this).apply { textSize = 15f; setTextColor(Color.parseColor("#1F1D1A")); setLineSpacing(dp(3).toFloat(), 1f)
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#E8F3E6")) }; setPadding(dp(12), dp(10), dp(12), dp(10)) }
        c2.addView(preview)
        root.addView(c2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val c3 = card()
        c3.addView(label("최근 기록 (번호는 가려서 저장)"))
        logView = TextView(this).apply { textSize = 13f; setTextColor(Color.parseColor("#444441")); setLineSpacing(dp(3).toFloat(), 1f) }
        c3.addView(logView)
        root.addView(c3, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        val upd = Button(this).apply { text = "앱 업데이트 확인"; setOnClickListener { updater.check { latest, cur ->
            if (latest != null && latest > cur) updater.install { m -> text = m } else text = "최신 버전이에요 (${cur})" } } }
        root.addView(upd, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        setContentView(ScrollView(this).apply { addView(root) })
        refresh()
    }

    override fun onResume() { super.onResume(); if (::logView.isInitialized) refresh() }

    private fun hasPerms() = perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askEnable() {
        save()
        if (rules.naverUrl.isBlank()) { toast("네이버 예약 링크를 먼저 넣어 주세요"); return }
        if (!hasPerms()) { requestPermissions(perms, 7); return }
        AlertDialog.Builder(this)
            .setTitle("자동 답장을 켤까요?")
            .setMessage("이제부터 ‘${rules.keywords.joinToString("’·‘")}’이 들어간 문자에 아래 내용으로 실제 문자가 나가요.\n\n${rules.replyText()}")
            .setPositiveButton("켜기") { _, _ -> rules.enabled = true; refresh() }
            .setNegativeButton("취소", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) { if (hasPerms()) askEnable() else toast("문자 권한을 허용해야 자동 답장을 켤 수 있어요") }
    }

    private fun save() {
        rules.naverUrl = url.text.toString()
        rules.template = tpl.text.toString()
        rules.keywords = kw.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        refresh()
    }

    private fun refresh() {
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = rules.enabled
        sw.setOnCheckedChangeListener { b, on -> if (on && !rules.enabled) { b.isChecked = false; askEnable() } else if (!on) { rules.enabled = false; refresh() } }
        status.text = if (rules.enabled) "● 켜져 있어요 — 예약 문의에 자동으로 답장 중" else "○ 꺼져 있어요 — 문자가 나가지 않아요"
        status.setTextColor(if (rules.enabled) green else Color.parseColor("#888780"))
        preview.text = rules.replyText()
        logView.text = rules.logLines().ifEmpty { listOf("아직 기록이 없어요") }.joinToString("\n")
        if (rules.enabled && !hasPerms()) { status.text = "⚠ 문자 권한이 꺼져 있어 답장을 못 보내요. 스위치를 껐다 켜 주세요"; status.setTextColor(Color.RED) }
    }

    private fun toast(m: String) = android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_SHORT).show()
}

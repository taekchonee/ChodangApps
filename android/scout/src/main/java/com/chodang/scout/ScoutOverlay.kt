package com.chodang.scout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class ScoutOverlay(
    private val service: AccessibilityService,
    private val wm: WindowManager,
    private val store: ScoutStore,
    private val lastWindowClassProvider: () -> String
) {
    private var barView: LinearLayout? = null
    private var btnTables: Button? = null
    private var btnOrder: Button? = null
    private var btnPayment: Button? = null
    private val doneStages = hashSetOf<String>()

    fun show() {
        if (barView != null) return
        val ctx = service
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60F172A"))
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        bar.addView(TextView(ctx).apply {
            text = "🕵️ 선발대"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            setPadding(4, 0, 10, 0)
        })

        btnTables = makeBtn(ctx, "1.테이블", "#0F766E") { capture("tables") }.also { bar.addView(it) }
        btnOrder = makeBtn(ctx, "2.메뉴", "#0F766E") { capture("order") }.also { bar.addView(it) }
        btnPayment = makeBtn(ctx, "3.결제", "#334155") { capture("payment") }.also { bar.addView(it) }
        bar.addView(makeBtn(ctx, "결과보기", "#2563EB") { openResult() })
        bar.addView(makeBtn(ctx, "✕", "#991B1B") { hide() })

        refreshButtons()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 20
        }
        runCatching {
            wm.addView(bar, lp)
            barView = bar
            Toast.makeText(ctx, "선발대 바가 켜졌습니다! 포스 앱에서 1·2·3단계를 눌러 주세요.", Toast.LENGTH_LONG).show()
        }
    }

    fun hide() {
        barView?.let { runCatching { wm.removeView(it) } }
        barView = null
        btnTables = null
        btnOrder = null
        btnPayment = null
    }

    private fun makeBtn(ctx: Context, label: String, colorHex: String, onClick: () -> Unit): Button =
        Button(ctx).apply {
            text = label
            textSize = 11f
            setTextColor(Color.WHITE)
            setAllCaps(false)
            setPadding(14, 6, 14, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor(colorHex))
                cornerRadius = 14f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(4, 0, 4, 0) }
            setOnClickListener { onClick() }
        }

    private fun capture(stage: String) {
        val root = findTargetPosRoot()
        if (root == null) {
            Toast.makeText(service, "먼저 포스 앱 화면을 열어 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val snap = ScoutUiScanner.scan(
            root = root,
            windowClass = lastWindowClassProvider(),
            stage = stage,
            screenW = dm.widthPixels,
            screenH = dm.heightPixels
        )
        val report = store.saveStage(snap)
        doneStages.add(stage)
        refreshButtons()
        val msg = when (stage) {
            "tables" -> "1단계 테이블 촬영 완료 (감지: ${report.tableCount}곳)"
            "order" -> "2단계 메뉴 촬영 완료 (버튼: ${report.menuCount}개)"
            else -> "3단계 결제 촬영 완료 (결제버튼: ${report.paymentButtons.size}개)"
        }
        Toast.makeText(service, msg, Toast.LENGTH_SHORT).show()
    }

    private fun findTargetPosRoot(): AccessibilityNodeInfo? {
        val myPkg = service.packageName
        val active = service.rootInActiveWindow
        if (active != null && active.packageName?.toString() != myPkg) return active
        return runCatching {
            service.windows
                .filter { w ->
                    val p = w.root?.packageName?.toString()
                    p != null && p != myPkg && p != "com.android.systemui"
                }
                .maxByOrNull { it.layer }
                ?.root
        }.getOrNull()
    }

    private fun refreshButtons() {
        btnTables?.text = if ("tables" in doneStages) "1.테이블✅" else "1.테이블"
        btnOrder?.text = if ("order" in doneStages) "2.메뉴✅" else "2.메뉴"
        btnPayment?.text = if ("payment" in doneStages) "3.결제✅" else "3.결제"
    }

    private fun openResult() {
        hide()
        val i = Intent(service, ScoutActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        service.startActivity(i)
    }
}

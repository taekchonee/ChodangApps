package com.chodang.unified.scout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.chodang.unified.pos.DiagLog
import com.chodang.unified.pos.UiTreeScanner
import com.chodang.unified.ui.UnifiedWebActivity

/**
 * 포스 화면 위에 작게 떠서 백지 상태 포스의 3단계(테이블 / 메뉴·주문 / 결제)를 촬영하는 플로팅 선발대 바.
 */
class PosScoutOverlay(
    private val service: AccessibilityService,
    private val wm: WindowManager,
    private val lastWindowClassProvider: () -> String,
    private val onCaptured: (ScoutReport) -> Unit
) {
    private var rootBar: LinearLayout? = null
    private var btnTables: Button? = null
    private var btnOrder: Button? = null
    private var btnPayment: Button? = null
    private val doneStages = hashSetOf<String>()

    val isShowing: Boolean get() = rootBar != null

    fun show() {
        if (rootBar != null) return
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

        val title = TextView(ctx).apply {
            text = "🕵️ 선발대"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            setPadding(4, 0, 10, 0)
        }
        bar.addView(title)

        btnTables = makeBtn(ctx, "1.테이블", "#0F766E") { captureStage("tables") }.also { bar.addView(it) }
        btnOrder = makeBtn(ctx, "2.메뉴", "#0F766E") { captureStage("order") }.also { bar.addView(it) }
        btnPayment = makeBtn(ctx, "3.결제", "#334155") { captureStage("payment") }.also { bar.addView(it) }
        bar.addView(makeBtn(ctx, "결과", "#2563EB") { openReportScreen() })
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
            rootBar = bar
            Toast.makeText(ctx, "선발대 바가 켜졌습니다. 포스 앱을 열고 1·2·3단계를 눌러 주세요.", Toast.LENGTH_LONG).show()
        }
    }

    fun hide() {
        rootBar?.let { v -> runCatching { wm.removeView(v) } }
        rootBar = null
        btnTables = null
        btnOrder = null
        btnPayment = null
    }

    private fun makeBtn(ctx: Context, label: String, hexColor: String, onClick: () -> Unit): Button =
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
                setColor(Color.parseColor(hexColor))
                cornerRadius = 14f
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(4, 0, 4, 0) }
            layoutParams = lp
            setOnClickListener { onClick() }
        }

    private fun captureStage(stage: String) {
        val targetRoot = findTargetPosRoot()
        if (targetRoot == null) {
            Toast.makeText(service, "먼저 진단할 포스 앱 화면을 열어 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val snap = UiTreeScanner.scanForScout(
            root = targetRoot,
            windowClass = lastWindowClassProvider(),
            stage = stage,
            screenW = metrics.widthPixels,
            screenH = metrics.heightPixels
        )
        val report = PosScoutStore.saveStage(service, snap)
        doneStages.add(stage)
        refreshButtons()
        onCaptured(report)

        val msg = when (stage) {
            "tables" -> "1단계 테이블 촬영 완료 (감지: ${report.tableCount}곳)"
            "order" -> "2단계 메뉴 촬영 완료 (버튼: ${report.menuCount}개, 기능: ${report.actionButtons.size}개)"
            else -> "3단계 결제 촬영 완료 (결제버튼: ${report.paymentButtons.size}개)"
        }
        DiagLog.add("선발대 촬영[$stage]: pkg=${snap.packageName}, nodes=${snap.nodes.size}")
        Toast.makeText(service, msg, Toast.LENGTH_SHORT).show()
    }

    private fun findTargetPosRoot(): AccessibilityNodeInfo? {
        val myPkg = service.packageName
        val active = service.rootInActiveWindow
        if (active != null && active.packageName?.toString() != myPkg) return active
        return runCatching {
            service.windows
                .filter { w ->
                    val r = w.root
                    r != null && r.packageName?.toString() != myPkg && r.packageName?.toString() != "com.android.systemui"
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

    private fun openReportScreen() {
        hide()
        val intent = Intent(service, UnifiedWebActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        service.startActivity(intent)
    }
}

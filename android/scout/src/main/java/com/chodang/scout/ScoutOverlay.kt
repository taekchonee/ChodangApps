package com.chodang.scout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 백지 상태 포스 앱 자동 감지 · 단계별 말풍선 안내 + 자동 스캔 플로팅 바.
 * - WAIT_POS: 포스 앱이 열리면 자동으로 감지해 "먼저 테이블 배치부터 살펴볼게요" 안내 후 자동 스캔
 * - WAIT_ORDER: 테이블 확인 후 "빈 테이블을 눌러 메뉴 화면을 열어 주세요" 안내 → 창 전환 시 자동 스캔
 * - READY_REPORT: 진단 완료 안내 및 [결과 보기] 유도
 */
class ScoutOverlay(
    private val service: AccessibilityService,
    private val wm: WindowManager,
    private val store: ScoutStore,
    private val lastWindowClassProvider: () -> String
) {
    private enum class Phase {
        WAIT_POS,
        SCANNING_TABLES,
        WAIT_ORDER,
        SCANNING_ORDER,
        READY_REPORT
    }

    private val main = Handler(Looper.getMainLooper())
    private var rootCard: LinearLayout? = null
    private var guideText: TextView? = null
    private var btnManual: Button? = null
    private var btnResult: Button? = null

    private var phase: Phase = Phase.WAIT_POS
    private var detectedPosPkg: String = ""
    private var tableWindowClass: String = ""
    private var autoScanTask: Runnable? = null

    fun show() {
        if (rootCard == null) {
            createOverlayView()
        }
        resetFlowState()
        // 이미 뒤에 포스 앱이 열려 있으면 즉시 감지 시작
        val active = findTargetPosRoot()
        if (active != null) {
            onExternalWindowChanged(active.packageName?.toString().orEmpty(), lastWindowClassProvider())
        }
    }

    fun hide() {
        cancelAutoScan()
        rootCard?.let { runCatching { wm.removeView(it) } }
        rootCard = null
        guideText = null
        btnManual = null
        btnResult = null
    }

    fun onExternalWindowChanged(pkg: String, windowClass: String) {
        if (rootCard == null || isIgnoredPackage(pkg)) return

        when (phase) {
            Phase.WAIT_POS -> {
                detectedPosPkg = pkg
                tableWindowClass = windowClass
                phase = Phase.SCANNING_TABLES
                setGuide("🕵️ 포스 앱을 확인했어요!\n먼저 테이블 배치부터 자동으로 살펴볼게요...")
                scheduleAutoScan(delayMs = 1500L) { performCapture("tables") }
            }
            Phase.WAIT_ORDER -> {
                if (pkg == detectedPosPkg && windowClass.isNotBlank() && windowClass != tableWindowClass) {
                    phase = Phase.SCANNING_ORDER
                    setGuide("🕵️ 메뉴·주문 화면이 열렸네요!\n메뉴와 버튼 위치를 자동으로 읽는 중...")
                    scheduleAutoScan(delayMs = 1200L) { performCapture("order") }
                }
            }
            Phase.READY_REPORT -> {
                // 사용자가 결제 화면까지 열어 보면 보조 스캔 가능 안내만 유지
            }
            Phase.SCANNING_TABLES, Phase.SCANNING_ORDER -> {}
        }
    }

    private fun resetFlowState() {
        cancelAutoScan()
        phase = Phase.WAIT_POS
        detectedPosPkg = ""
        tableWindowClass = ""
        setGuide("🕵️ 진단할 포스 앱을 열어 주세요.\n열리면 자동으로 살펴보기 시작합니다.")
        refreshButtons()
    }

    private fun createOverlayView() {
        val ctx = service
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 14, 20, 14)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F00F172A"))
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#38BDF8"))
            }
        }

        val tv = TextView(ctx).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setLineSpacing(4f, 1.15f)
            text = "🕵️ 진단할 포스 앱을 열어 주세요."
        }
        guideText = tv
        card.addView(tv)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, 10, 0, 0)
        }

        btnManual = makeBtn(ctx, "📸 수동 찍기", "#0F766E") { manualCaptureCurrentPhase() }
            .also { btnRow.addView(it) }
        btnResult = makeBtn(ctx, "📊 결과 보기", "#2563EB") { openResult() }
            .also { btnRow.addView(it) }
        btnRow.addView(makeBtn(ctx, "✕ 닫기", "#475569") { hide() })

        card.addView(btnRow)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 18
        }

        runCatching {
            wm.addView(card, lp)
            rootCard = card
        }
    }

    private fun makeBtn(ctx: Context, label: String, colorHex: String, onClick: () -> Unit): Button =
        Button(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            setAllCaps(false)
            setPadding(16, 6, 16, 6)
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
            ).apply { setMargins(6, 0, 0, 0) }
            setOnClickListener { onClick() }
        }

    private fun manualCaptureCurrentPhase() {
        cancelAutoScan()
        when (phase) {
            Phase.WAIT_POS, Phase.SCANNING_TABLES -> performCapture("tables")
            Phase.WAIT_ORDER, Phase.SCANNING_ORDER -> performCapture("order")
            Phase.READY_REPORT -> performCapture("payment")
        }
    }

    private fun performCapture(stage: String) {
        val root = findTargetPosRoot()
        if (root == null) {
            phase = Phase.WAIT_POS
            setGuide("⚠️ 포스 앱을 찾지 못했어요.\n포스 앱을 화면에 띄워 주세요.")
            return
        }
        val pkg = root.packageName?.toString().orEmpty()
        if (detectedPosPkg.isBlank()) detectedPosPkg = pkg
        if (stage == "tables" && tableWindowClass.isBlank()) {
            tableWindowClass = lastWindowClassProvider()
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

        when (stage) {
            "tables" -> {
                phase = Phase.WAIT_ORDER
                setGuide(
                    "✅ 테이블 ${report.tableCount}곳 확인 완료!\n" +
                        "이제 빈 테이블 아무거나 1곳을 눌러 메뉴 화면을 열어 주세요."
                )
            }
            "order" -> {
                phase = Phase.READY_REPORT
                setGuide(
                    "🎉 메뉴 ${report.menuCount}개 · 기능버튼 ${report.actionButtons.size}개 확인 완료!\n" +
                        "아래 [📊 결과 보기]를 누르면 진단 리포트가 뜹니다. (결제창 촬영도 가능)"
                )
            }
            else -> {
                phase = Phase.READY_REPORT
                setGuide(
                    "✅ 결제 화면까지 확인 완료! (결제 버튼 ${report.paymentButtons.size}개)\n" +
                        "[📊 결과 보기]를 눌러 전체 결과를 확인하세요."
                )
            }
        }
        refreshButtons()
    }

    private fun refreshButtons() {
        main.post {
            btnManual?.text = when (phase) {
                Phase.WAIT_POS, Phase.SCANNING_TABLES -> "📸 테이블 찍기"
                Phase.WAIT_ORDER, Phase.SCANNING_ORDER -> "📸 메뉴 찍기"
                Phase.READY_REPORT -> "📸 결제화면 찍기"
            }
        }
    }

    private fun setGuide(msg: String) {
        main.post { guideText?.text = msg }
    }

    private fun scheduleAutoScan(delayMs: Long, action: () -> Unit) {
        cancelAutoScan()
        val r = Runnable { action() }
        autoScanTask = r
        main.postDelayed(r, delayMs)
    }

    private fun cancelAutoScan() {
        autoScanTask?.let { main.removeCallbacks(it) }
        autoScanTask = null
    }

    private fun findTargetPosRoot(): AccessibilityNodeInfo? {
        val active = service.rootInActiveWindow
        val activePkg = active?.packageName?.toString().orEmpty()
        if (active != null && !isIgnoredPackage(activePkg)) return active
        return runCatching {
            service.windows
                .filter { w ->
                    val p = w.root?.packageName?.toString().orEmpty()
                    !isIgnoredPackage(p)
                }
                .maxByOrNull { it.layer }
                ?.root
        }.getOrNull()
    }

    private fun isIgnoredPackage(pkg: String): Boolean {
        if (pkg.isBlank()) return true
        if (pkg == service.packageName) return true
        if (pkg == "com.android.systemui" || pkg == "com.android.settings") return true
        if (pkg.contains("launcher", ignoreCase = true)) return true
        if (pkg.contains("packageinstaller", ignoreCase = true)) return true
        if (pkg.contains("inputmethod", ignoreCase = true)) return true
        return false
    }

    private fun openResult() {
        hide()
        val i = Intent(service, ScoutActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        service.startActivity(i)
    }
}

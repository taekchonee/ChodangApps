package com.chodang.scout

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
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
import kotlin.math.abs

/**
 * 완전 무인 원터치 포스 선발대 오버레이.
 * 1) 포스 앱 감지 → 테이블 배치 자동 스캔
 * 2) 빈 테이블 1곳 자동 선택 및 클릭 (ACTION_CLICK 실패 시 제스처 좌표 직접 탭)
 * 3) 메뉴·주문 화면 자동 스캔 → 창 닫기(원복) → 진단 결과 화면 자동 이동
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
        CLICKING_EMPTY_TABLE,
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
    private var lastCapturedTables: List<HitboxItem> = emptyList()
    private var orderRetryDone: Boolean = false
    private val zoneQueue = ArrayDeque<HitboxItem>()
    private val categoryQueue = ArrayDeque<HitboxItem>()
    private var autoTask: Runnable? = null

    fun show() {
        if (rootCard == null) {
            createOverlayView()
        }
        resetFlowState()
        val active = findTargetPosRoot()
        if (active != null) {
            onExternalWindowChanged(active.packageName?.toString().orEmpty(), lastWindowClassProvider())
        }
    }

    fun hide() {
        cancelAutoTask()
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
                scheduleAutoTask(1400L) { performCapture("tables") }
            }
            Phase.CLICKING_EMPTY_TABLE, Phase.WAIT_ORDER -> {
                if (pkg == detectedPosPkg && windowClass.isNotBlank() && windowClass != tableWindowClass) {
                    phase = Phase.SCANNING_ORDER
                    setGuide("🕵️ 메뉴·주문 화면이 열렸어요!\n메뉴와 버튼 위치를 자동으로 읽는 중...")
                    scheduleAutoTask(1100L) { performCapture("order") }
                }
            }
            else -> {}
        }
    }

    private fun resetFlowState() {
        cancelAutoTask()
        phase = Phase.WAIT_POS
        detectedPosPkg = ""
        tableWindowClass = ""
        lastCapturedTables = emptyList()
        orderRetryDone = false
        zoneQueue.clear()
        categoryQueue.clear()
        setGuide("🕵️ 진단할 포스 앱을 열어 주세요.\n열리면 끝까지 자동으로 진행합니다.")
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
        cancelAutoTask()
        when (phase) {
            Phase.WAIT_POS, Phase.SCANNING_TABLES -> performCapture("tables")
            Phase.CLICKING_EMPTY_TABLE, Phase.WAIT_ORDER, Phase.SCANNING_ORDER -> performCapture("order")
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
        val winCls = lastWindowClassProvider()
        if (stage == "tables" && tableWindowClass.isBlank()) {
            tableWindowClass = winCls
        }

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val snap = ScoutUiScanner.scan(
            root = root,
            windowClass = winCls,
            stage = stage,
            screenW = dm.widthPixels,
            screenH = dm.heightPixels
        )

        if (stage == "order" && winCls == tableWindowClass && lastCapturedTables.size >= 3) {
            val stillTables = ScoutAnalyzer.extractTableHitboxes(snap)
            if (stillTables.size >= 3) {
                phase = Phase.WAIT_ORDER
                setGuide(
                    "⚠️ 아직 테이블 화면이에요.\n빈 테이블 1곳을 직접 눌러 메뉴 화면을 열어 주세요."
                )
                refreshButtons()
                return
            }
        }

        val report = store.saveStage(snap)

        when {
            stage == "tables" -> {
                val currentZoneTables = ScoutAnalyzer.extractTableHitboxes(snap)
                lastCapturedTables = currentZoneTables
                val tabs = report.zoneTabs.take(ScoutAnalyzer.MAX_ZONE_TABS)
                if (tabs.size >= 2 && zoneQueue.isEmpty()) {
                    store.saveStage(snap.copy(stage = "tables:${tabs.first().label}"))
                    tabs.drop(1).forEach { zoneQueue.addLast(it) }
                    advanceZoneOrClickTable(report, currentZoneTables)
                    return
                }
                proceedEmptyTableOrWait(report, currentZoneTables)
            }
            stage.startsWith("tables:") -> {
                val currentZoneTables = ScoutAnalyzer.extractTableHitboxes(snap)
                lastCapturedTables = currentZoneTables
                advanceZoneOrClickTable(report, currentZoneTables)
            }
            stage == "order" -> {
                if (report.menuCount == 0 && !orderRetryDone) {
                    orderRetryDone = true
                    phase = Phase.SCANNING_ORDER
                    setGuide("🕵️ 메뉴판을 불러오는 중이에요...\n잠시만 기다려 주세요...")
                    refreshButtons()
                    scheduleAutoTask(1200L) { performCapture("order") }
                    return
                }
                val cats = report.menuCategoryTabs.take(ScoutAnalyzer.MAX_MENU_CATEGORY_TABS)
                if (cats.size >= 2 && categoryQueue.isEmpty()) {
                    store.saveStage(snap.copy(stage = "order:${cats.first().label}"))
                    cats.drop(1).forEach { categoryQueue.addLast(it) }
                    advanceCategoryOrFinish(report)
                    return
                }
                finishOrderAndShowResult(report)
            }
            stage.startsWith("order:") -> {
                advanceCategoryOrFinish(report)
            }
            else -> {
                phase = Phase.READY_REPORT
                setGuide(
                    "✅ 결제 화면까지 확인 완료! (결제 버튼 ${report.paymentButtons.size}개)\n" +
                        "[📊 결과 보기]를 눌러 전체 결과를 확인하세요."
                )
                refreshButtons()
            }
        }
    }

    private fun advanceZoneOrClickTable(report: ScoutReport, currentZoneTables: List<HitboxItem>) {
        val nextZone = zoneQueue.removeFirstOrNull()
        if (nextZone != null) {
            setGuide(
                "🕵️ 누적 테이블 ${report.tableCount}곳 확인!\n" +
                    "다른 구역(${nextZone.label}) 테이블 배치도 살펴볼게요..."
            )
            refreshButtons()
            scheduleAutoTask(800L) {
                tapHitbox(nextZone)
                scheduleAutoTask(1000L) { performCapture("tables:${nextZone.label}") }
            }
            return
        }
        proceedEmptyTableOrWait(report, currentZoneTables)
    }

    private fun proceedEmptyTableOrWait(report: ScoutReport, currentZoneTables: List<HitboxItem>) {
        val emptyTable = currentZoneTables.firstOrNull { it.detail.isBlank() }
            ?: report.tableHitboxes.firstOrNull { it.detail.isBlank() }
        if (emptyTable != null) {
            phase = Phase.CLICKING_EMPTY_TABLE
            setGuide(
                "✅ 총 테이블 ${report.tableCount}곳 확인!\n" +
                    "이제 빈 테이블(${emptyTable.label})을 눌러 메뉴 화면을 확인하겠습니다..."
            )
            refreshButtons()
            scheduleAutoTask(1000L) { clickEmptyTableAndProceed(emptyTable) }
        } else {
            phase = Phase.WAIT_ORDER
            setGuide(
                "✅ 총 테이블 ${report.tableCount}곳 확인 완료!\n" +
                    "빈 테이블 1곳을 직접 눌러 메뉴 화면을 열어 주세요."
            )
            refreshButtons()
        }
    }

    private fun advanceCategoryOrFinish(report: ScoutReport) {
        val nextCat = categoryQueue.removeFirstOrNull()
        if (nextCat != null) {
            setGuide(
                "🕵️ 누적 메뉴 ${report.menuCount}개 확인!\n" +
                    "다음 대분류 [${nextCat.label}] 탭을 살펴볼게요..."
            )
            refreshButtons()
            scheduleAutoTask(700L) {
                tapHitbox(nextCat)
                scheduleAutoTask(900L) { performCapture("order:${nextCat.label}") }
            }
            return
        }
        finishOrderAndShowResult(report)
    }

    private fun finishOrderAndShowResult(report: ScoutReport) {
        phase = Phase.READY_REPORT
        val catInfo = if (report.menuCategoryTabs.size >= 2) "(${report.menuCategoryTabs.size}개 분류)" else ""
        setGuide(
            "🎉 메뉴 ${report.menuCount}개${catInfo} · 기능버튼 ${report.actionButtons.size}개 확인 완료!\n" +
                "잠시 뒤 포스 창을 닫고 진단 결과를 보여 드릴게요..."
        )
        refreshButtons()
        scheduleAutoTask(1000L) { closePosOrderWindowAndShowResult() }
    }

    private fun tapHitbox(target: HitboxItem): Boolean {
        val root = findTargetPosRoot()
        if (root != null) {
            val node = findClickableNodeNearHitbox(root, target)
            if (node != null && node.isClickable && performClick(node)) return true
        }
        val cx = (target.left + target.right) / 2f
        val cy = (target.top + target.bottom) / 2f
        return dispatchTapGesture(cx, cy)
    }

    private fun clickEmptyTableAndProceed(target: HitboxItem) {
        val triggered = tapHitbox(target)

        if (!triggered) {
            phase = Phase.WAIT_ORDER
            setGuide("👆 빈 테이블(${target.label})을 직접 눌러 메뉴 화면을 열어 주세요.")
            refreshButtons()
            return
        }

        phase = Phase.WAIT_ORDER
        refreshButtons()
        scheduleAutoTask(2400L) {
            if (phase == Phase.WAIT_ORDER) {
                phase = Phase.SCANNING_ORDER
                performCapture("order")
            }
        }
    }

    private fun dispatchTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        return runCatching { service.dispatchGesture(desc, null, null) }.getOrDefault(false)
    }

    private fun closePosOrderWindowAndShowResult() {
        val root = findTargetPosRoot()
        var closed = false
        if (root != null) {
            val closeNode = findGenericCloseButton(root)
            if (closeNode != null) {
                closed = performClick(closeNode)
            }
        }
        if (!closed) {
            runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
        }
        scheduleAutoTask(700L) { openResult() }
    }

    private fun findClickableNodeNearHitbox(root: AccessibilityNodeInfo, target: HitboxItem): AccessibilityNodeInfo? {
        val cx = (target.left + target.right) / 2
        val cy = (target.top + target.bottom) / 2
        var best: AccessibilityNodeInfo? = null
        var bestDist = Int.MAX_VALUE

        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            if (n.isClickable || n.parent?.isClickable == true) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.contains(cx, cy)) {
                    val dist = abs(r.centerX() - cx) + abs(r.centerY() - cy)
                    if (dist < bestDist) {
                        bestDist = dist
                        best = n
                    }
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return best
    }

    private fun findGenericCloseButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        fun walk(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!n.isVisibleToUser) return null
            val vid = n.viewIdResourceName.orEmpty().lowercase()
            val txt = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            val isCloseLabel = txt == "닫기" || txt.equals("X", true) || desc == "닫기" ||
                vid.contains("close") || vid.contains("cancel")
            if (isCloseLabel && (n.isClickable || n.parent?.isClickable == true)) {
                return n
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { child -> walk(child)?.let { return it } }
            }
            return null
        }
        return walk(root)
    }

    private fun performClick(n: AccessibilityNodeInfo): Boolean {
        if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var p = n.parent
        var d = 0
        while (p != null && d < 3) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            p = p.parent
            d++
        }
        return false
    }

    private fun refreshButtons() {
        main.post {
            btnManual?.text = when (phase) {
                Phase.WAIT_POS, Phase.SCANNING_TABLES -> "📸 테이블 찍기"
                Phase.CLICKING_EMPTY_TABLE, Phase.WAIT_ORDER, Phase.SCANNING_ORDER -> "📸 메뉴 찍기"
                Phase.READY_REPORT -> "📸 결제화면 찍기"
            }
        }
    }

    private fun setGuide(msg: String) {
        main.post { guideText?.text = msg }
    }

    private fun scheduleAutoTask(delayMs: Long, action: () -> Unit) {
        cancelAutoTask()
        val r = Runnable { action() }
        autoTask = r
        main.postDelayed(r, delayMs)
    }

    private fun cancelAutoTask() {
        autoTask?.let { main.removeCallbacks(it) }
        autoTask = null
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
            putExtra(ScoutActivity.EXTRA_AUTO_UPLOAD, true)
        }
        service.startActivity(i)
    }
}

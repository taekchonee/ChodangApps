package com.chodang.unified.pos

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.Toast
import com.chodang.unified.core.DeviceRole
import com.chodang.unified.core.PosConfig
import com.chodang.unified.core.PosConfigStore
import com.chodang.unified.core.PosLedgerDb
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.scout.PosScoutOverlay
import org.json.JSONArray
import org.json.JSONObject

/**
 * 포스(메인) 역할 전용 접근성 서비스.
 * - 모든 포스 화면 식별/버튼/정규식은 pos_config.json (PosConfigStore)에서 동적으로 읽습니다.
 * - [내 포스 화면 스캔] 요청 시 현재 창 UI 트리를 안전하게 캡처해 반환합니다.
 */
class ServeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ServeAccessibilityService? = null
            private set

        private const val BLINK_AFTER_MS = 60_000L
        private const val AUTO_SERVE_MS = 180_000L
    }

    private data class TableCell(
        val name: String,
        val rect: Rect,
        val items: LinkedHashMap<String, Int>,
        val amount: Long
    )

    private data class DrawBadge(
        val rect: Rect,
        val table: String,
        val marked: Boolean,
        val prepaid: Boolean,
        val priorityIdx: Int,
        val elapsedMs: Long
    )

    private val main = Handler(Looper.getMainLooper())
    private lateinit var runtime: PosCoreRuntime
    private lateinit var prefs: RolePrefs
    private lateinit var wm: WindowManager

    private var overlayView: OverlayView? = null
    private var saleButton: Button? = null
    private val extraViews = mutableListOf<View>()

    @Volatile
    private var lastWindowClass: String = ""

    @Volatile
    private var lastPosInteractionAt: Long = 0L

    @Volatile
    private var lastCapturedTree: JSONObject = JSONObject().put("ok", false).put("reason", "아직 스캔하지 않았습니다.")

    private var pendingLongPressTable: String? = null
    private var pendingLongPressAt: Long = 0L
    private var currentBadges: List<DrawBadge> = emptyList()
    private var lastSaleButtonRect: Rect? = null
    private var lastSaleButtonTable: String = ""

    private lateinit var receiptSkipper: ReceiptSkipper
    private lateinit var voiceRunner: VoiceOrderRunner
    private lateinit var scoutOverlay: PosScoutOverlay

    private val periodicScan = object : Runnable {
        override fun run() {
            if (prefs.role == DeviceRole.POS && PosLedgerDb.get(this@ServeAccessibilityService).getEntitlement().serving) {
                runCatching { scanCurrentScreen() }
            }
            main.postDelayed(this, 1000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runtime = PosCoreRuntime.get(this)
        prefs = RolePrefs(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        receiptSkipper = ReceiptSkipper(
            service = this,
            isTargetWindow = { pkg -> PosConfigStore.current(this).matchesPackage(pkg) },
            delaySecOverride = { prefs.receiptSkipSec },
            onVisualChange = { refreshOverlays() }
        )

        voiceRunner = VoiceOrderRunner(
            service = this,
            isPosIdle = { System.currentTimeMillis() - lastPosInteractionAt > 4_000L && !isSaleOpen() },
            isSaleWindowOpen = { isSaleOpen() },
            currentSaleTable = { root -> detectSaleTable(root, PosConfigStore.current(this)) },
            findTableCellNode = { root, tbl -> findTableNode(root, tbl, PosConfigStore.current(this)) },
            isTargetWindow = { pkg -> PosConfigStore.current(this).matchesPackage(pkg) },
            announcer = runtime.announcer,
            onVisualChange = { refreshOverlays() }
        )
        runtime.orderRunner = voiceRunner

        attachOverlayView()
        scoutOverlay = PosScoutOverlay(
            service = this,
            wm = wm,
            lastWindowClassProvider = { lastWindowClass },
            onCaptured = { _ -> runtime.onPushStateChanged?.invoke() }
        )
        receiptSkipper.start()
        main.postDelayed(periodicScan, 800L)
        DiagLog.add("접근성 서비스 연결됨 (${PosConfigStore.current(this).displayName})")
        if (prefs.pendingAutoScout) {
            prefs.pendingAutoScout = false
            main.postDelayed({ scoutOverlay.show() }, 400L)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(periodicScan)
        runCatching { scoutOverlay.hide() }
        runCatching { receiptSkipper.stop() }
        detachAllOverlays()
        runtime.orderRunner = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != packageName) {
            lastWindowClass = event.className?.toString().orEmpty()
        }
        if (prefs.role != DeviceRole.POS) return
        val cfg = PosConfigStore.current(this)
        if (!cfg.matchesPackage(pkg)) return

        val now = System.currentTimeMillis()
        lastPosInteractionAt = now

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastWindowClass = event.className?.toString().orEmpty()
                val dialogText = event.text.joinToString(" ")
                if (cfg.isAlertDialog(lastWindowClass) && dialogText.contains(cfg.dialogRules.cancelDialogKeyword)) {
                    DiagLog.add("포스 취소 확인창 감지")
                }
            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val txt = event.source?.let { extractTableTitleFromNode(it, cfg) }
                    ?: event.text.firstOrNull()?.toString()?.trim()?.takeIf { cfg.isTableLabel(it) }
                if (!txt.isNullOrBlank()) {
                    handleTableLongPress(txt, now)
                }
            }
        }

        // 결제/취소 알림 텍스트 검사
        val joined = event.text.joinToString(" ")
        if (joined.isNotBlank()) {
            if (cfg.isCancelText(joined)) {
                pendingLongPressTable?.let { tbl ->
                    runtime.kitchen.voidTable(tbl, now)
                    runtime.marks.remove(tbl)
                }
            } else if (cfg.isPayText(joined)) {
                val tbl = detectSaleTable(rootInActiveWindow, cfg) ?: lastSaleButtonTable
                if (tbl.isNotBlank()) {
                    val amt = runtime.marks.lastAmount(tbl)
                    if (amt > 0L) runtime.kitchen.recordSale(amt, now)
                    if (!runtime.marks.has(tbl) && runtime.kitchen.knownTable(tbl)) {
                        runtime.marks.addPrepaid(tbl)
                        runtime.kitchen.clearTable(tbl, now, prepaid = true)
                    } else {
                        runtime.marks.remove(tbl)
                        runtime.kitchen.clearTable(tbl, now, prepaid = false)
                    }
                }
            }
        }

        main.post { runCatching { scanCurrentScreen() } }
    }

    fun refreshOverlays() {
        main.post {
            overlayView?.invalidate()
            syncInteractiveViews()
        }
    }

    fun captureCurrentUiTree(): JSONObject {
        val root = rootInActiveWindow
        val scanned = UiTreeScanner.scanWindow(root, lastWindowClass)
        lastCapturedTree = scanned
        return scanned
    }

    fun lastScannedTree(): JSONObject = lastCapturedTree

    fun startScoutOverlay() {
        main.post { scoutOverlay.show() }
    }

    fun stopScoutOverlay() {
        main.post { scoutOverlay.hide() }
    }

    fun isScoutRunning(): Boolean = ::scoutOverlay.isInitialized && scoutOverlay.isShowing

    private fun isSaleOpen(): Boolean = PosConfigStore.current(this).isSaleWindow(lastWindowClass)

    private fun handleTableLongPress(table: String, now: Long) {
        val on = runtime.marks.toggle(table)
        if (on) runtime.kitchen.markServed(table, now) else runtime.kitchen.unmarkServed(table)
        pendingLongPressTable = table
        pendingLongPressAt = now
        DiagLog.add("길게 누름: ${table}번 → ${if (on) "서빙완료" else "서빙해제"}")
        refreshOverlays()
    }

    private fun scanCurrentScreen() {
        val cfg = PosConfigStore.current(this)
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString().orEmpty()
        if (!cfg.matchesPackage(pkg)) {
            clearBadges()
            return
        }

        // 길게 누른 직후 포스 주문창이 떴다면 X 닫기 버튼 자동 클릭
        val lpTable = pendingLongPressTable
        if (lpTable != null && System.currentTimeMillis() - pendingLongPressAt < 1800L && isSaleOpen()) {
            val closeBtn = root.findAccessibilityNodeInfosByViewId(cfg.closeBtnViewId(pkg)).firstOrNull()
            if (closeBtn != null && closeBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                pendingLongPressTable = null
                DiagLog.add("서빙 표시 후 주문창 자동 닫기")
                return
            }
        }

        if (isSaleOpen()) {
            updateSaleButton(root, pkg, cfg)
            return
        } else {
            hideSaleButton()
        }

        val cells = collectTableCells(root, cfg)
        val now = System.currentTimeMillis()
        var activeSales = 0L
        val tableFloor = JSONObject()

        cells.forEach { cell ->
            activeSales += cell.amount
            if (cell.items.isNotEmpty()) {
                if (!runtime.kitchen.knownTable(cell.name)) {
                    runtime.marks.startOrder(cell.name, now, cell.amount)
                    runtime.kitchen.newOrder(cell.name, cell.items, now)
                } else {
                    runtime.marks.setAmount(cell.name, cell.amount)
                    if (runtime.kitchen.update(cell.name, cell.items, now)) {
                        runtime.marks.remove(cell.name)
                    }
                }
            } else if (runtime.kitchen.knownTable(cell.name)) {
                runtime.kitchen.clearTable(cell.name, now, prepaid = false)
                runtime.marks.remove(cell.name)
                runtime.marks.removePrepaid(cell.name)
                runtime.marks.forgetOrder(cell.name)
                runtime.tabletHub.clearMemo(cell.name)
            }

            tableFloor.put(
                cell.name,
                JSONObject()
                    .put("occupied", cell.items.isNotEmpty())
                    .put("served", runtime.marks.has(cell.name))
                    .put("prepaid", runtime.marks.isPrepaid(cell.name))
                    .put("amount", cell.amount)
            )
        }
        runtime.kitchen.setActiveSales(activeSales)
        runtime.kitchen.prune(now)
        runtime.floorStateJson = JSONObject().put("tables", tableFloor).put("at", now).toString()

        // 서빙 순번 및 배지 계산 (180초 경과 시 자동 서빙완료 처리)
        val waitingOrder = cells
            .filter { it.items.isNotEmpty() && !runtime.marks.has(it.name) }
            .sortedBy {
                val p = runtime.marks.priority(it.name)
                if (p > 0L) p else runtime.marks.orderSince(it.name).let { s -> if (s > 0L) s else now }
            }
        val priorityIndexMap = waitingOrder.mapIndexed { idx, c -> c.name to (idx + 1) }.toMap()

        val badges = cells.mapNotNull { cell ->
            val marked = runtime.marks.has(cell.name)
            val prepaid = runtime.marks.isPrepaid(cell.name)
            if (cell.items.isEmpty() && !prepaid && !marked) return@mapNotNull null
            val since = runtime.marks.orderSince(cell.name)
            val elapsed = if (since > 0L) now - since else 0L
            if (!marked && cell.items.isNotEmpty() && elapsed >= AUTO_SERVE_MS) {
                runtime.marks.add(cell.name)
                runtime.kitchen.markServed(cell.name, now)
                DiagLog.add("${cell.name}번 자동 서빙완료 (${AUTO_SERVE_MS / 1000}초 경과)")
            }
            DrawBadge(
                rect = cell.rect,
                table = cell.name,
                marked = runtime.marks.has(cell.name),
                prepaid = prepaid,
                priorityIdx = priorityIndexMap[cell.name] ?: 0,
                elapsedMs = elapsed
            )
        }
        currentBadges = badges
        refreshOverlays()
    }

    private fun clearBadges() {
        if (currentBadges.isNotEmpty()) {
            currentBadges = emptyList()
            hideSaleButton()
            refreshOverlays()
        }
    }

    private fun collectTableCells(root: AccessibilityNodeInfo, cfg: PosConfig): List<TableCell> {
        val out = mutableListOf<TableCell>()
        val seenNames = hashSetOf<String>()

        fun walk(n: AccessibilityNodeInfo) {
            if (!n.isVisibleToUser) return
            val texts = mutableListOf<String>()
            collectTexts(n, texts, depth = 0)
            val tableName = texts.firstOrNull { cfg.isTableLabel(it) }?.trim()
            if (tableName != null && tableName !in seenNames && n.childCount in 1..25) {
                val rect = Rect().also { n.getBoundsInScreen(it) }
                if (rect.width() > 60 && rect.height() > 50) {
                    val items = LinkedHashMap<String, Int>()
                    var amount = 0L
                    texts.forEach { t ->
                        if (t == tableName) return@forEach
                        cfg.parseAmount(t)?.let { a -> amount = maxOf(amount, a) }
                        cfg.parseItemQty(t)?.let { (name, qty) ->
                            items[name] = (items[name] ?: 0) + qty
                        }
                    }
                    seenNames += tableName
                    out += TableCell(tableName, rect, items, amount)
                    return
                }
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { walk(it) }
            }
        }
        walk(root)
        return out
    }

    private fun collectTexts(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int) {
        if (depth > 4) return
        val t = n.text?.toString()?.trim()
        if (!t.isNullOrEmpty()) out += t
        for (i in 0 until n.childCount) {
            n.getChild(i)?.let { collectTexts(it, out, depth + 1) }
        }
    }

    private fun extractTableTitleFromNode(n: AccessibilityNodeInfo, cfg: PosConfig): String? {
        val list = mutableListOf<String>()
        collectTexts(n, list, 0)
        return list.firstOrNull { cfg.isTableLabel(it) }?.trim()
    }

    private fun detectSaleTable(root: AccessibilityNodeInfo?, cfg: PosConfig): String? {
        if (root == null) return null
        fun walk(n: AccessibilityNodeInfo): String? {
            n.text?.toString()?.let { t ->
                cfg.parseSaleTable(t)?.let { return it }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)?.let { return it }
            }
            return null
        }
        return walk(root)
    }

    private fun findTableNode(root: AccessibilityNodeInfo, table: String, cfg: PosConfig): AccessibilityNodeInfo? {
        fun walk(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!n.isVisibleToUser) return null
            val list = mutableListOf<String>()
            collectTexts(n, list, 0)
            if (list.any { it.trim() == table && cfg.isTableLabel(it) } && (n.isClickable || n.parent?.isClickable == true)) {
                return n
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c)?.let { return it }
            }
            return null
        }
        return walk(root)
    }

    private fun updateSaleButton(root: AccessibilityNodeInfo, pkg: String, cfg: PosConfig) {
        val tbl = detectSaleTable(root, cfg) ?: return
        val dNode = findExactVisibleNode(root, cfg.selectors.discountBtnText)
        val sNode = findExactVisibleNode(root, cfg.selectors.serviceBtnText)
        if (dNode == null || sNode == null) {
            hideSaleButton()
            return
        }
        val r1 = Rect().also { dNode.getBoundsInScreen(it) }
        val r2 = Rect().also { sNode.getBoundsInScreen(it) }
        val union = Rect(
            minOf(r1.left, r2.left),
            minOf(r1.top, r2.top),
            maxOf(r1.right, r2.right),
            maxOf(r1.bottom, r2.bottom)
        )
        lastSaleButtonTable = tbl
        if (lastSaleButtonRect == union && saleButton != null) return
        lastSaleButtonRect = union
        showSaleButton(union, tbl, pkg, cfg)
    }

    private fun findExactVisibleNode(root: AccessibilityNodeInfo, text: String): AccessibilityNodeInfo? {
        if (text.isBlank()) return null
        if (root.isVisibleToUser && root.text?.toString()?.trim() == text) return root
        for (i in 0 until root.childCount) {
            val c = root.getChild(i) ?: continue
            findExactVisibleNode(c, text)?.let { return it }
        }
        return null
    }

    private fun showSaleButton(rect: Rect, table: String, pkg: String, cfg: PosConfig) {
        hideSaleButton()
        val btn = Button(this).apply {
            val marked = runtime.marks.has(table)
            text = if (marked) "서빙완료 취소" else "서빙완료"
            setTextColor(Color.WHITE)
            setBackgroundColor(if (marked) Color.parseColor("#DC2626") else Color.parseColor("#0F766E"))
            textSize = 15f
            setOnClickListener {
                val now = System.currentTimeMillis()
                val on = runtime.marks.toggle(table)
                if (on) runtime.kitchen.markServed(table, now) else runtime.kitchen.unmarkServed(table)
                hideSaleButton()
                rootInActiveWindow?.findAccessibilityNodeInfosByViewId(cfg.closeBtnViewId(pkg))
                    ?.firstOrNull()?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                refreshOverlays()
            }
        }
        val lp = WindowManager.LayoutParams(
            rect.width().coerceAtLeast(120),
            rect.height().coerceAtLeast(60),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left
            y = rect.top
        }
        runCatching {
            wm.addView(btn, lp)
            saleButton = btn
        }
    }

    private fun hideSaleButton() {
        saleButton?.let { b ->
            runCatching { wm.removeView(b) }
            saleButton = null
            lastSaleButtonRect = null
        }
    }

    private fun attachOverlayView() {
        if (overlayView != null) return
        val view = OverlayView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        runCatching {
            wm.addView(view, lp)
            overlayView = view
        }
    }

    private fun syncInteractiveViews() {
        extraViews.forEach { v -> runCatching { wm.removeView(v) } }
        extraViews.clear()
        val memos = runtime.tabletHub.memoMap()
        currentBadges.forEach { b ->
            if (b.prepaid) {
                val chip = Button(this).apply {
                    text = "선결제 해제"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#B45309"))
                    setPadding(8, 2, 8, 2)
                    setOnClickListener {
                        runtime.marks.removePrepaid(b.table)
                        refreshOverlays()
                    }
                }
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = b.rect.left + 8
                    y = (b.rect.bottom - 52).coerceAtLeast(b.rect.top)
                }
                if (runCatching { wm.addView(chip, lp) }.isSuccess) extraViews += chip
            }
            val memo = memos[b.table]
            if (memo != null) {
                val icon = Button(this).apply {
                    text = "📝 요청"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#1D4ED8"))
                    setPadding(8, 2, 8, 2)
                    setOnClickListener {
                        Toast.makeText(
                            this@ServeAccessibilityService,
                            "${b.table}번 요청: ${memo.lines.joinToString(", ")}",
                            Toast.LENGTH_LONG
                        ).show()
                        runtime.tabletHub.clearMemo(b.table)
                    }
                }
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = (b.rect.right - 130).coerceAtLeast(b.rect.left)
                    y = b.rect.top + 6
                }
                if (runCatching { wm.addView(icon, lp) }.isSuccess) extraViews += icon
            }
        }
    }

    private fun detachAllOverlays() {
        hideSaleButton()
        extraViews.forEach { v -> runCatching { wm.removeView(v) } }
        extraViews.clear()
        overlayView?.let { v ->
            runCatching { wm.removeView(v) }
            overlayView = null
        }
    }

    @SuppressLint("ViewConstructor")
    private inner class OverlayView(ctx: Context) : View(ctx) {
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            isFakeBoldText = true
        }
        private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = System.currentTimeMillis()
            val blinkOn = (now / 500L) % 2L == 0L

            currentBadges.forEach { b ->
                val rf = RectF(b.rect)
                when {
                    b.marked -> {
                        borderPaint.color = Color.parseColor("#10B981")
                        canvas.drawRoundRect(rf, 10f, 10f, borderPaint)
                        fillPaint.color = Color.parseColor("#CC047857")
                        canvas.drawRoundRect(rf.left + 6, rf.bottom - 44, rf.left + 124, rf.bottom - 6, 8f, 8f, fillPaint)
                        canvas.drawText("서빙완료", rf.left + 16, rf.bottom - 16, smallPaint)
                    }
                    b.prepaid -> {
                        borderPaint.color = Color.parseColor("#F59E0B")
                        canvas.drawRoundRect(rf, 10f, 10f, borderPaint)
                        fillPaint.color = Color.parseColor("#CCD97706")
                        canvas.drawRoundRect(rf.left + 6, rf.top + 6, rf.left + 100, rf.top + 42, 8f, 8f, fillPaint)
                        canvas.drawText("선결제", rf.left + 16, rf.top + 32, smallPaint)
                    }
                    b.priorityIdx > 0 -> {
                        val isBlink = b.elapsedMs >= BLINK_AFTER_MS
                        borderPaint.color = if (isBlink && blinkOn) Color.parseColor("#EF4444") else Color.parseColor("#2563EB")
                        canvas.drawRoundRect(rf, 10f, 10f, borderPaint)
                        fillPaint.color = if (b.priorityIdx == 1) Color.parseColor("#DC2626") else Color.parseColor("#1D4ED8")
                        canvas.drawRoundRect(rf.left + 6, rf.top + 6, rf.left + 72, rf.top + 44, 8f, 8f, fillPaint)
                        canvas.drawText("#${b.priorityIdx}", rf.left + 14, rf.top + 34, smallPaint)
                    }
                }
            }

            // 음성/태블릿 자동입력 진행 배너
            val banner = voiceRunner.bannerText()
            if (banner.isNotEmpty()) {
                fillPaint.color = Color.parseColor("#DD111827")
                canvas.drawRoundRect(20f, 16f, width - 20f, 76f, 14f, 14f, fillPaint)
                canvas.drawText(banner, 44f, 56f, textPaint)
            }

            // 영수증 미출력 카운트다운
            receiptSkipper.countdown()?.let { (left, rect) ->
                fillPaint.color = Color.parseColor("#E60F766E")
                val bx = (rect.right + 10).toFloat()
                val by = rect.top.toFloat()
                canvas.drawRoundRect(bx, by, bx + 150f, by + 54f, 10f, 10f, fillPaint)
                canvas.drawText("${left}초 후 미출력", bx + 14f, by + 35f, smallPaint)
            }

            // 선택적 진단 오버레이
            if (prefs.diagOverlay) {
                val logs = DiagLog.recent(6)
                if (logs.isNotEmpty()) {
                    fillPaint.color = Color.parseColor("#B0000000")
                    val h = logs.size * 26f + 20f
                    canvas.drawRoundRect(16f, 90f, 640f, 90f + h, 10f, 10f, fillPaint)
                    logs.forEachIndexed { idx, line ->
                        canvas.drawText(line, 28f, 118f + idx * 26f, smallPaint)
                    }
                }
            }
        }
    }
}

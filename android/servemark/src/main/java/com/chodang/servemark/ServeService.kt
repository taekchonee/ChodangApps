package com.chodang.servemark

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

/**
 * 이지포스 화면을 읽습니다. 누르는 것은 서빙완료 표시 직후 열린 주문 화면의 X 하나뿐입니다.
 * 주문 화면의 할인·서비스 버튼 자리에 서빙완료 버튼을 덮어 띄웁니다(그 두 버튼은 가려짐).
 * - 테이블을 길게 누르면 그 테이블에 '서빙완료' 표시
 * - 테이블에 금액이 사라지면(결제 완료, 하늘색으로 돌아옴) 표시 삭제
 * 표시는 터치를 통과시키는 투명 창(TYPE_ACCESSIBILITY_OVERLAY)에 그립니다.
 */
class ServeService : AccessibilityService() {

    companion object {
        @Volatile var instance: ServeService? = null
            private set
        private val TABLE_LABEL = Regex("^(\\d{1,3}|포장\\s*\\d{0,3})$")
        private val AMOUNT = Regex("[\\d,]{3,}\\s*원")
        /** 조리완료 후 이 시간이 지나면 홀에 '서빙 확인' 깜빡임 */
        val SERVE_CHECK_MS get() = RemoteConfig.serveCheckMs
        /** 조리완료 후 이 시간이 지나면 자동 서빙완료 */
        val AUTO_SERVE_MS get() = RemoteConfig.autoServeMs
        private val ITEM = Regex("^(.*\\D)\\s+(\\d{1,3})$")
    }

    /** 화면에서 찾은 테이블 하나 */
    data class Table(val label: String, val bounds: Rect, val occupied: Boolean, val texts: List<String>)

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var marks: Marks
    lateinit var kitchen: Kitchen
        private set
    lateinit var announcer: Announcer
        private set
    lateinit var soup: Soup
        private set
    lateinit var busy: BusyMonitor
        private set
    lateinit var voiceOrder: VoiceOrderRunner
        private set
    /** 태블릿 메뉴판 주문·슬롯·요청사항 메모 */
    var tablet: TabletHub? = null
        private set
    private var kds: KdsServer? = null
    private var receiptSkipper: ReceiptSkipper? = null
    /** 영수증 미출력 자동 누르기 대기 초 (0 = 끔). KdsServer 에서 읽고 바꿈 */
    var receiptSkipSec: Int
        get() = marks.receiptSkipSec
        set(v) { marks.receiptSkipSec = v }
    /** 손님 요청사항 메모 아이콘 (테이블 칸 왼쪽 위, 누르면 내용 창) */
    private val memoViews = mutableMapOf<String, TextView>()
    private var memoPopup: View? = null
    private var memoShownVersion = -1L
    private var memoShownLayout = ""
    private lateinit var wm: WindowManager
    private var overlay: OverlayView? = null
    @Volatile private var visibleTables: List<Table> = emptyList()
    @Volatile private var targetVisible = false
    /** 테이블 화면을 마지막으로 제대로 읽은 시각 (자가진단용, 시작 시각으로 초기화) */
    @Volatile private var lastLiveAt = System.currentTimeMillis()
    /** 창이 바뀐 직후 ~ 다음 화면 읽기 전까지: 이전 화면의 표시(서빙완료·대기 순번 등)를 그리지 않음 (잔상 방지) */
    @Volatile private var overlayStale = false
    @Volatile private var lastUserTouchAt = 0L
    private val scanRunnable = Runnable { scan() }
    private val goneCheckRunnable = Runnable { scan() }
    private var soupTicks = 0
    private val ticker = object : Runnable {
        override fun run() {
            if (::kitchen.isInitialized) kitchen.expire(System.currentTimeMillis())
            if (::soup.isInitialized && ++soupTicks % 5 == 0) soup.tick(System.currentTimeMillis())
            RemoteConfig.refreshIfDue()
            scan(); handler.postDelayed(this, 3000)
        }
    }

    override fun onServiceConnected() {
        instance = this
        Diag.init(this)
        marks = Marks(this)
        RemoteConfig.init(this)
        kitchen = Kitchen(this)
        announcer = Announcer(this)
        kitchen.announce = { announcer.event(it) }
        kitchen.announceMenuPart = { announcer.event(it, isMenuShort = true) }
        kitchen.announceMenu = { marks.announceMenu }
        kitchen.menuShort = { name -> RemoteConfig.menuShort(name, customShorts()) }
        soup = Soup(this).also { it.announce = { t -> announcer.event(t, kind = "rice") } }
        busy = BusyMonitor()
        voiceOrder = VoiceOrderRunner(
            service = this,
            isPosIdle = { isPosIdle() },
            isEasySaleOpen = { lastWindowClass.endsWith("EasySale") },
            currentEasySaleTable = { root -> currentEasySaleTable(root) },
            findTableCellNode = { root, tbl -> findTableCellNode(root, tbl) },
            targetPackage = { marks.targetPackage },
            announcer = announcer,
            onVisualChange = { overlay?.invalidate() }
        )
        receiptSkipper = ReceiptSkipper(
            service = this,
            targetPackage = { marks.targetPackage },
            delaySec = { marks.receiptSkipSec },
            onVisualChange = { overlay?.invalidate() }
        ).also { it.start() }
        tablet = TabletHub(this, kitchen, announcer, runner = { voiceOrder }, onVisualChange = {
            overlay?.invalidate()
            handler.post { updateMemoViews() }
        })
        kds = KdsServer(this, kitchen, announcer, soup, busy,
            getMenu = { marks.announceMenu },
            setMenu = { on -> marks.announceMenu = on; Diag.add("신규주문 메뉴 읽기: ${if (on) "켬" else "끔"}") },
            getShorts = {
                val m = LinkedHashMap(RemoteConfig.defaultMenuShorts()).apply { putAll(customShorts()) }
                org.json.JSONObject(m as Map<*, *>).toString()
            },
            setShorts = { raw ->
                runCatching {
                    val o = org.json.JSONObject(raw)
                    marks.menuShortsJson = o.toString()
                    Diag.add("메뉴 축약어 저장 (${o.length()}개)")
                    true
                }.getOrDefault(false)
            },
            getTtsRate = { marks.ttsRate },
            setTtsRate = { r ->
                val clamped = r.coerceIn(0.5f, 2.0f)
                marks.ttsRate = clamped
                Diag.add("공통 음성 속도: ${"%.1f".format(java.util.Locale.US, clamped)}배")
            },
            voiceOrder = voiceOrder,
            tablet = tablet,
        ) { overlay?.invalidate() }.also { it.start() }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        addOverlay()
        Diag.add("서비스 시작")
        handler.post(ticker)
    }

    private fun customShorts(): Map<String, String> = runCatching {
        val raw = marks.menuShortsJson
        if (raw.isBlank()) emptyMap()
        else org.json.JSONObject(raw).let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
    }.getOrDefault(emptyMap())

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::voiceOrder.isInitialized) voiceOrder.stop()
        receiptSkipper?.stop()
        tablet?.stop()
        hideMemoViews()
        kds?.stop()
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
        hideSaleButton()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // ------------------------------------------------------------------
    // 신호
    // ------------------------------------------------------------------

    private var fastScan = false

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui") return
        Diag.countPackage(pkg)
        if (marks.targetPackage.isEmpty() && looksLikePos(pkg)) {
            marks.targetPackage = pkg
            Diag.add("이지포스 패키지 찾음: $pkg")
        }
        // 다른 앱(카톡 등)의 글자는 기록하지 않습니다. 이지포스 신호만, 자주 바뀌는 신호는 빼고.
        if (pkg != marks.targetPackage) { overlay?.invalidate(); return }
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            Diag.add(describe(e))
            overlay?.invalidate()
        }
        val isHumanActivity = e.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            e.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
            e.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
            e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (isHumanActivity && (!::voiceOrder.isInitialized || !voiceOrder.isExecuting)) {
            lastUserTouchAt = System.currentTimeMillis()
        }

        if (e.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) onLongPress(e)
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = e.className?.toString() ?: ""
            // 주문 화면 위에 뜨는 '옵션상품 선택' 팝업(예: 모주 → 잔/병)은 주문 화면의 일부로 봅니다.
            // (팝업을 X 로 닫을 때는 아무 이벤트도 오지 않아서, 여기서 바꿔 버리면 주문 화면이 닫힌 걸로 착각함)
            val optionPopup = lastWindowClass.endsWith("EasySale") && e.text.joinToString(" ").contains("옵션상품")
            val windowChanged = !optionPopup && cls != lastWindowClass
            if (!optionPopup) lastWindowClass = cls
            if (windowChanged) {
                // 화면이 바뀌면 이전 화면 표시를 먼저 지우고, 읽기를 평소(0.25초)보다 빨리(0.08초) 시작
                overlayStale = true
                hideSaleButton()
                hideMemoViews()
                overlay?.invalidate()
                fastScan = true
            }
            // 이지포스의 "주문을 취소하시겠습니까?" 창 → 곧 테이블이 비면 결제가 아니라 취소로 봅니다.
            if (lastWindowClass.contains("AlertDialog") && e.text.joinToString(" ").contains("취소")) {
                cancelPromptAt = System.currentTimeMillis()
            }
            // 창 안 글씨까지 읽어서 취소/결제 신호를 찾습니다(창이 다 그려진 뒤).
            handler.postDelayed(signalCheck, 300)
            if (System.currentTimeMillis() < closeDeadline) handler.post(closeOrderScreen)
        }

        handler.removeCallbacks(scanRunnable)
        handler.postDelayed(scanRunnable, if (fastScan) 80L else 250L)
        fastScan = false
    }

    private fun looksLikePos(pkg: String) =
        pkg.contains("easypos", true) || pkg.contains("kicc", true) || pkg.contains("easy_pos", true)

    private fun describe(e: AccessibilityEvent): String {
        val src = e.source
        val b = Rect().also { src?.getBoundsInScreen(it) }
        val id = src?.viewIdResourceName?.substringAfter(":id/")
        val txt = (e.text.joinToString("/").ifBlank { src?.text?.toString() ?: "" }).take(40)
        val desc = (e.contentDescription ?: src?.contentDescription)?.toString()?.take(30)
        return buildString {
            append(AccessibilityEvent.eventTypeToString(e.eventType).removePrefix("TYPE_"))
            append(" ").append(e.packageName?.toString()?.substringAfterLast('.'))
            append(" ").append(e.className?.toString()?.substringAfterLast('.'))
            if (txt.isNotBlank()) append(" \"").append(txt).append('"')
            if (!desc.isNullOrBlank()) append(" d=").append(desc)
            if (id != null) append(" #").append(id)
            if (src != null) append(" [${b.left},${b.top},${b.right},${b.bottom}]")
        }
    }

    // ------------------------------------------------------------------
    // 길게 누르기 → 표시 켜기/끄기
    // ------------------------------------------------------------------

    private fun onLongPress(e: AccessibilityEvent) {
        val src = e.source
        val label = src?.let { tableLabelIn(it) } ?: run {
            // 누른 자리를 포함하는 테이블을 찾습니다.
            val r = Rect().also { src?.getBoundsInScreen(it) }
            visibleTables.firstOrNull { it.bounds.contains(r.centerX(), r.centerY()) }?.label
        }
        if (label == null) {
            Diag.add("길게 누름: 테이블을 못 찾음")
            return
        }
        val table = visibleTables.firstOrNull { it.label == label }
        if (marks.isPrepaid(label)) {
            // 선결제 해제 (손님이 나간 뒤): 서빙완료 해제와 같은 방식으로 길게 누르기
            marks.removePrepaid(label)
            Diag.add("길게 누름: $label 선결제 해제")
            overlay?.invalidate()
            handler.post(scanRunnable)
            closeTargetTable = label
            closeDeadline = System.currentTimeMillis() + 4000
            return
        }
        if (table != null && !table.occupied && !marks.has(label)) {
            Diag.add("길게 누름: $label 은 빈 테이블이라 표시 안 함")
            return
        }
        val on = marks.toggle(label)
        // 서빙완료 → 주방에서 숨김 & 공기밥 차감, 해제 → 되살림 & 차감 복구
        if (on) kitchen.serve(label, System.currentTimeMillis()) else kitchen.unserve(label)
        soup.setRiceServed(label, on)
        Diag.add("길게 누름: $label 서빙완료 ${if (on) "표시" else "해제"}")
        overlay?.invalidate()
        handler.post(scanRunnable)
        // 손을 떼면 이지포스가 일반 터치로도 받아 주문 화면(매출등록)을 엽니다 → 4초 안에 열리면 X 를 한 번 눌러 닫습니다.
        closeTargetTable = label
        closeDeadline = System.currentTimeMillis() + 4000
    }

    // ------------------------------------------------------------------
    // 길게 누른 직후 열린 주문 화면 닫기 (이 앱이 이지포스를 누르는 유일한 곳)
    // ------------------------------------------------------------------

    @Volatile private var closeDeadline = 0L
    @Volatile private var closeTargetTable: String? = null
    @Volatile private var lastWindowClass = ""

    private val closeOrderScreen = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() >= closeDeadline) return
            // 주문 화면(EasySale)일 때만, 그 화면의 X(btnClose) 하나만 누릅니다.
            if (!lastWindowClass.endsWith("EasySale")) return
            val root = rootInActiveWindow ?: return run { handler.postDelayed(this, 200) }
            if (root.packageName?.toString() != marks.targetPackage) return
            val openedTable = currentEasySaleTable(root)
            if (closeTargetTable != null && openedTable != null && openedTable != closeTargetTable) return
            val btn = root.findAccessibilityNodeInfosByViewId("${marks.targetPackage}:id/btnClose")
                .firstOrNull { it.isVisibleToUser && (it.isClickable || it.parent?.isClickable == true) }
            if (btn == null) { handler.postDelayed(this, 200); return }
            closeDeadline = 0L  // 한 번만
            closeTargetTable = null
            val target = if (btn.isClickable) btn else btn.parent
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Diag.add("주문 화면 자동 닫기: ${if (ok) "성공" else "실패"}")
        }
    }

    private fun tableLabelIn(n: AccessibilityNodeInfo): String? {
        val texts = mutableListOf<String>()
        collectTexts(n, texts, 0)
        return texts.firstOrNull { TABLE_LABEL.matches(it) }
    }

    // ------------------------------------------------------------------
    // 화면 읽기: 테이블 위치·금액 유무
    // ------------------------------------------------------------------

    fun scan() {
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
        targetVisible = pkg != null && pkg == marks.targetPackage
        overlayStale = false
        if (root == null || !targetVisible) {
            visibleTables = emptyList()
            hideSaleButton()
            hideMemoViews()
            overlay?.invalidate()
            return
        }
        updateSaleButton(root)
        val found = mutableListOf<Table>()
        findTables(root, found, 0)
        // 같은 테이블이 겹쳐 잡히면 중간 크기(실제 테이블 칸) 기준으로 선택해 15/16번 등 내부 작은 박스 오인식을 막습니다.
        val maxAreas = found.groupBy { it.label }.values.map { l -> l.maxOf { it.bounds.width().toLong() * it.bounds.height() } }.sorted()
        val medArea = if (maxAreas.isNotEmpty()) maxAreas[maxAreas.size / 2] else 0L
        visibleTables = found.groupBy { it.label }.map { (_, list) ->
            val occ = list.filter { it.occupied }.ifEmpty { list }
            val normal = if (medArea > 0L) occ.filter {
                val a = it.bounds.width().toLong() * it.bounds.height()
                a in (medArea * 45 / 100)..(medArea * 180 / 100)
            } else emptyList()
            (normal.ifEmpty { occ }).maxByOrNull { it.bounds.width().toLong() * it.bounds.height() }!!
        }
        Diag.lastScan = "테이블 ${visibleTables.size}개: " + visibleTables.joinToString(" ") { it.label + if (it.occupied) "(주문)" else "" }
        if (visibleTables.size >= 5) lastLiveAt = System.currentTimeMillis()

        // 테이블 화면이 확실할 때만(5개 이상 보일 때) 결제 완료·새 주문·추가 주문을 판단합니다.
        if (visibleTables.size >= 5) {
            updateQueue()
            updateFloorLayout()
        }
        updateMemoViews()
        updatePrepaidViews()
        overlay?.invalidate()
    }

    // ------------------------------------------------------------------
    // 태블릿 손님 요청사항 메모 (요청이 있는 테이블에만 작은 메모 아이콘, 누르면 내용)
    // 테이블 화면이 확실할 때(5칸 이상)만 띄우고, 주문 화면 등에서는 숨김
    // ------------------------------------------------------------------

    private fun updateMemoViews() {
        val hub = tablet ?: return
        val memos = hub.memos()
        val ver = hub.memoVersion()
        val showable = targetVisible && visibleTables.size >= 5 && !lastWindowClass.endsWith("EasySale")
        val byLabel = visibleTables.associateBy { it.label }
        val layoutKey = if (!showable) "" else memos.joinToString("|") { m -> m.table + "@" + (byLabel[m.table]?.bounds?.flattenToString() ?: "-") }
        if (ver == memoShownVersion && layoutKey == memoShownLayout) return
        memoShownVersion = ver
        memoShownLayout = layoutKey
        val d = resources.displayMetrics.density
        val want = if (showable) memos.filter { byLabel.containsKey(it.table) }.associateBy { it.table } else emptyMap()
        // 없어진 메모 아이콘 지우기
        (memoViews.keys - want.keys).forEach { t -> memoViews.remove(t)?.let { v -> runCatching { wm.removeView(v) } } }
        want.forEach { (table, memo) ->
            val cell = byLabel[table]!!.bounds
            val size = (48 * d).toInt()
            val v = memoViews[table] ?: TextView(this).apply {
                text = "📝"
                textSize = 17f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FFFDE68A"))
                    cornerRadius = 9 * d
                    setStroke((1.5f * d).toInt().coerceAtLeast(1), Color.parseColor("#B45309"))
                }
                elevation = 3 * d
                contentDescription = "${table}번 요청사항"
                setOnClickListener { showMemoPopup(table) }
            }.also { memoViews[table] = it }
            val lp = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.START; x = cell.left + (4 * d).toInt(); y = cell.top + (4 * d).toInt() }
            v.tag = memo.at
            runCatching { if (v.parent == null) wm.addView(v, lp) else wm.updateViewLayout(v, lp) }
        }
    }

    // ---- 선결제 해제 버튼: 빈 테이블 칸에는 길게 누르기 신호가 없어서, 칸 위에 직접 누를 수 있는 작은 버튼을 띄움 ----
    private val prepaidViews = mutableMapOf<String, TextView>()

    private fun updatePrepaidViews() {
        val showable = targetVisible && !overlayStale && visibleTables.size >= 5 && !lastWindowClass.endsWith("EasySale") &&
            !lastWindowClass.contains("AlertDialog")
        val want = if (showable) visibleTables.filter { it.label in marks.prepaidAll() && !it.occupied }.associateBy { it.label } else emptyMap()
        (prepaidViews.keys - want.keys).toList().forEach { t -> prepaidViews.remove(t)?.let { v -> runCatching { wm.removeView(v) } } }
        val d = resources.displayMetrics.density
        want.forEach { (table, t) ->
            val w = minOf(t.bounds.width() - (8 * d).toInt(), (104 * d).toInt()).coerceAtLeast((56 * d).toInt())
            val h = minOf(t.bounds.height() - (4 * d).toInt(), (48 * d).toInt()).coerceAtLeast((36 * d).toInt())
            val v = prepaidViews[table] ?: TextView(this).apply {
                text = "선결제 해제"
                textSize = 13f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F26D28D9")); cornerRadius = 12 * d
                    setStroke((1.5f * d).toInt().coerceAtLeast(1), Color.WHITE)
                }
                elevation = 4 * d
                contentDescription = "${table}번 선결제 해제"
                setOnClickListener {
                    marks.removePrepaid(table)
                    Diag.add("선결제 해제 버튼: $table")
                    android.widget.Toast.makeText(this@ServeService, "${table}번 선결제 해제됨", android.widget.Toast.LENGTH_SHORT).show()
                    updatePrepaidViews()
                    this@ServeService.overlay?.invalidate()
                    handler.post(scanRunnable)
                }
            }.also { prepaidViews[table] = it }
            val lp = WindowManager.LayoutParams(
                w, h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.START; x = t.bounds.centerX() - w / 2; y = t.bounds.bottom - h - (2 * d).toInt() }
            runCatching { if (v.parent == null) wm.addView(v, lp) else wm.updateViewLayout(v, lp) }
        }
    }

    private fun hidePrepaidViews() {
        prepaidViews.values.forEach { v -> runCatching { wm.removeView(v) } }
        prepaidViews.clear()
    }

    private fun hideMemoViews() {
        hidePrepaidViews()
        memoViews.values.forEach { v -> runCatching { wm.removeView(v) } }
        memoViews.clear()
        memoShownLayout = ""
        memoShownVersion = -1L
        hideMemoPopup()
    }

    private fun showMemoPopup(table: String) {
        val memo = tablet?.memos()?.firstOrNull { it.table == table } ?: return
        hideMemoPopup()
        val d = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (18 * d).toInt(), (20 * d).toInt(), (14 * d).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFFFFBEB")); cornerRadius = 16 * d
                setStroke((2 * d).toInt(), Color.parseColor("#B45309"))
            }
            elevation = 10 * d
            addView(TextView(this@ServeService).apply {
                text = "${table}번 테이블 요청사항"
                setTextColor(Color.parseColor("#78350F")); textSize = 20f; typeface = Typeface.DEFAULT_BOLD
            })
            memo.lines.forEach { line ->
                addView(TextView(this@ServeService).apply {
                    text = "• $line"; setTextColor(Color.parseColor("#1F1D1A")); textSize = 19f
                    setPadding(0, (8 * d).toInt(), 0, 0)
                })
            }
            val row = android.widget.LinearLayout(this@ServeService).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                setPadding(0, (16 * d).toInt(), 0, 0)
            }
            fun btn(label: String, fill: String, onTap: () -> Unit) = TextView(this@ServeService).apply {
                text = label; setTextColor(Color.WHITE); textSize = 17f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                minimumHeight = (48 * d).toInt()
                setPadding((18 * d).toInt(), (10 * d).toInt(), (18 * d).toInt(), (10 * d).toInt())
                background = GradientDrawable().apply { setColor(Color.parseColor(fill)); cornerRadius = 10 * d }
                setOnClickListener { onTap() }
            }
            row.addView(btn("확인했어요 (메모 지우기)", "#B45309") {
                tablet?.ackMemo(table); hideMemoPopup(); memoShownVersion = -1L; updateMemoViews()
            })
            row.addView(android.widget.Space(this@ServeService), android.widget.LinearLayout.LayoutParams((10 * d).toInt(), 1))
            row.addView(btn("닫기", "#57534E") { hideMemoPopup() })
            addView(row)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.CENTER }
        runCatching { wm.addView(box, lp); memoPopup = box }
        // 15초 뒤 저절로 닫힘 (포스기 화면을 오래 가리지 않게)
        handler.postDelayed({ if (memoPopup === box) hideMemoPopup() }, 15_000L)
    }

    private fun hideMemoPopup() {
        memoPopup?.let { runCatching { wm.removeView(it) } }
        memoPopup = null
    }

    // ------------------------------------------------------------------
    // 서빙 순서: 주문이 처음 보인 순서. 서빙을 끝낸 테이블에 추가 주문이 오면 맨 앞(우선).
    // ------------------------------------------------------------------

    /** 서빙을 기다리는 테이블 (앞이 다음 서빙). 포장 제외. */
    @Volatile var queue: List<String> = emptyList()
        private set

    private fun amountOf(t: Table): Long =
        t.texts.mapNotNull { AMOUNT.find(it)?.value?.filter(Char::isDigit)?.toLongOrNull() }.maxOrNull() ?: 0L

    /** 테이블 칸 글씨에서 메뉴와 수량을 읽습니다 (예: "짬뽕순두부 1"). */
    private fun itemsOf(t: Table): Map<String, Int> {
        val m = LinkedHashMap<String, Int>()
        t.texts.forEach { line ->
            if (TABLE_LABEL.matches(line) || AMOUNT.containsMatchIn(line)) return@forEach
            ITEM.matchEntire(line)?.let { r ->
                val name = r.groupValues[1].trim()
                m[name] = (m[name] ?: 0) + r.groupValues[2].toInt()
            }
        }
        return m
    }

    /** 방금 비워진 테이블: 결제/취소 신호(300ms)가 정리될 때까지만 1.5초 대기 후 처리합니다. */
    private data class Gone(val items: Map<String, Int>, val amount: Long, val at: Long)
    private val gone = mutableMapOf<String, Gone>()
    private val takeoutAmounts = mutableMapOf<String, Long>()
    @Volatile private var cancelPromptAt = 0L
    @Volatile private var payAt = 0L
    private var lastSignalText = ""
    private val CANCEL_TEXT = Regex("취소\\s*하시겠|취소\\s*되었|취소\\s*완료|주문을\\s*취소|전체\\s*취소\\s*하")
    private val PAY_TEXT = Regex("결제\\s*완료|결제\\s*되었|승인\\s*완료|정상\\s*승인|거스름|받을\\s*금액|받은\\s*금액|영수증\\s*출력")

    /** 이지포스 창(대화상자 포함)의 글씨를 읽어 취소/결제 신호를 기록 */
    private val signalCheck = Runnable {
        val ws = runCatching { windows }.getOrNull().orEmpty()
        val texts = mutableListOf<String>()
        // 창마다 따로 읽음(큰 테이블 화면 글씨 때문에 대화상자 글씨가 잘리지 않게), 위에 뜬 창(대화상자)부터
        ws.reversed().forEach { w -> w.root?.takeIf { it.packageName?.toString() == marks.targetPackage }?.let {
            val l = mutableListOf<String>(); collectTexts(it, l, 0, 200); texts += l } }
        if (texts.isEmpty()) rootInActiveWindow?.takeIf { it.packageName?.toString() == marks.targetPackage }?.let { collectTexts(it, texts, 0, 200) }
        val all = texts.joinToString(" ")
        val now = System.currentTimeMillis()
        val c = CANCEL_TEXT.find(all); val p = PAY_TEXT.find(all)
        if (c != null) cancelPromptAt = now
        if (p != null) payAt = now
        if ((c != null || p != null) && all.take(80) != lastSignalText) {
            lastSignalText = all.take(80)
            Diag.add("${if (c != null) "취소" else "결제"} 신호: \"${(c ?: p)!!.value}\" ($lastWindowClass) ${all.take(60)}")
        }
    }

    /** 취소인지: 최근 1분 안에 취소 신호가 있고, 그 뒤에 결제 신호가 없으면 취소 */
    private fun isCancel(at: Long) = at - cancelPromptAt in 0..60_000 && !(payAt > cancelPromptAt && at - payAt in 0..60_000)

    /** 비워진 테이블 정리: 취소 창이 떴었으면 주방에 '주문 취소', 아니면 결제로 보고 조용히 정리 */
    private fun finishGone(table: String, g: Gone) {
        gone.remove(table)
        val now = System.currentTimeMillis()
        val cancelled = isCancel(now)
        if (cancelled) cancelPromptAt = 0L
        if (table.startsWith("포장")) {
            Diag.add("$table 비워짐 → ${if (cancelled) "취소로 봄" else "결제로 봄"} (취소신호 ${ago(now, cancelPromptAt)}, 결제신호 ${ago(now, payAt)})")
            if (soup.knows(table)) soup.release(table, cancelled)
            val prevAmt = takeoutAmounts.remove(table) ?: 0L
            if (!cancelled && prevAmt > 0L) kitchen.recordSale(prevAmt, now)
            return
        }
        Diag.add("$table 비워짐 → ${if (cancelled) "취소로 봄" else "결제로 봄"} (취소신호 ${ago(now, cancelPromptAt)}, 결제신호 ${ago(now, payAt)})")
        soup.release(table, cancelled)
        if (cancelled) {
            kitchen.voidTable(table, now)
            Diag.add("$table 주문 취소 → 주방에 취소 표시")
        } else {
            val paidAmt = marks.lastAmount(table)
            if (paidAmt > 0L) kitchen.recordSale(paidAmt, now)
            // 서빙완료 전이면서 아직 조리완료도 안 된 조리 메뉴가 남아 있을 때만 선결제
            val prepaid = !marks.has(table) && kitchen.hasUncooked(table)
            kitchen.clearTable(table, forget = true, keepPending = prepaid)
            if (prepaid) { marks.addPrepaid(table); Diag.add("$table 선결제 (서빙·조리 전 결제) → 주방 주문표 유지, 오버레이 선결제 표시") }
            else Diag.add("$table 결제 완료 → 서빙완료 표시 삭제")
        }
        marks.remove(table)
        marks.forgetOrder(table)
        tablet?.tableCleared(table)
    }

    private fun ago(at: Long, t: Long) = if (t == 0L) "없음" else "${(at - t) / 1000}초 전"

    private fun updateQueue() {
        val now = System.currentTimeMillis()
        val byLabel = visibleTables.associateBy { it.label }
        // 1) 비워진 테이블 기록 (이전에 주문이 있었던 곳, 포장 포함)
        var addedGone = false
        visibleTables.forEach { t ->
            if (t.occupied || t.label in gone) return@forEach
            if (t.label.startsWith("포장")) {
                if (soup.knows(t.label) || t.label in takeoutAmounts) {
                    gone[t.label] = Gone(emptyMap(), takeoutAmounts[t.label] ?: 0L, now)
                    addedGone = true
                }
            } else if (kitchen.knownTable(t.label) || marks.orderSince(t.label) != 0L) {
                gone[t.label] = Gone(kitchen.itemsOf(t.label), marks.lastAmount(t.label), now)
                addedGone = true
            }
        }
        if (addedGone) {
            handler.removeCallbacks(goneCheckRunnable)
            handler.postDelayed(goneCheckRunnable, 1_600L)
        }
        // 포장: 서빙 순서·주방 카드와 별개로 국 남은 양과 매출을 셉니다.
        visibleTables.filter { it.label.startsWith("포장") }.forEach { t ->
            if (t.occupied) {
                gone[t.label]?.let { finishGone(t.label, it) }
                val amt = amountOf(t)
                if (amt > 0L) takeoutAmounts[t.label] = amt
                soup.observe(t.label, itemsOf(t), served = false)
            }
        }
        visibleTables.forEach { t ->
            if (t.label.startsWith("포장") || !t.occupied) return@forEach
            val amount = amountOf(t)
            val items = itemsOf(t)
            // 다시 주문이 생긴 테이블은 '비워짐' 기록을 먼저 정리
            gone[t.label]?.let { finishGone(t.label, it) }
            marks.removePrepaid(t.label)   // 새 손님이 앉았으면 선결제 표시는 끝
            soup.observe(t.label, items, served = marks.has(t.label))
            val seen = marks.orderSince(t.label)
            if (seen == 0L || !kitchen.knownTable(t.label)) {
                val movedFrom = if (!isCancel(now) && items.isNotEmpty() && amount > 0L) {
                    gone.entries.firstOrNull { (from, g) ->
                        from != t.label && !from.startsWith("포장") &&
                            now - g.at <= 3_000L && g.amount == amount && g.items.isNotEmpty() && g.items == items
                    }?.key
                } else null
                if (movedFrom != null) {
                    gone.remove(movedFrom)
                    marks.move(movedFrom, t.label)
                    kitchen.move(movedFrom, t.label)
                    soup.move(movedFrom, t.label)
                    tablet?.moveMemo(movedFrom, t.label)
                    Diag.add("$movedFrom → ${t.label} 테이블 이동 감지 (서빙·주방·잔량 유지)")
                } else if (items.isNotEmpty()) {
                    if (seen == 0L) {
                        marks.startOrder(t.label, now, amount)
                        Diag.add("${t.label} 새 주문 → 서빙 순서에 추가")
                    }
                    kitchen.newOrder(t.label, items, now)
                }
            } else if (kitchen.update(t.label, items, now) || amount > marks.lastAmount(t.label)) {
                marks.setAmount(t.label, amount)
                // 서빙 끝난 테이블의 추가 주문(소주·공기밥 등 포함)은 홀 순서를 건드리지 않음 — 서빙완료 그대로.
                // (주방 화면의 '추가 주문' 카드와 방송은 그대로 나감)
                if (marks.has(t.label)) Diag.add("${t.label} 추가 주문 (서빙완료 유지)")
            } else if (amount < marks.lastAmount(t.label)) {
                cancelPromptAt = 0L
                marks.setAmount(t.label, amount)  // 일부 취소
            }
        }
        // 2) 1.5초 지나면(신호 확인 완료) 취소/결제로 정리
        gone.entries.toList().forEach { (table, g) ->
            if (now - g.at > 1_500 && byLabel[table]?.occupied != true) finishGone(table, g)
        }
        // 조리완료 후 3분이 지나도 서빙완료가 안 되면 자동으로 서빙완료 처리 (순서 줄이 막히지 않게)
        visibleTables.forEach { t ->
            if (!t.occupied) return@forEach
            val c = kitchen.cookedWaiting(t.label)
            if (c > 0L && now - c > AUTO_SERVE_MS) {
                if (!marks.has(t.label)) {
                    marks.add(t.label)
                    soup.setRiceServed(t.label, true)
                    Diag.add("${t.label} 조리완료 후 ${AUTO_SERVE_MS / 60_000}분 → 자동 서빙완료")
                } else {
                    Diag.add("${t.label} 추가주문 조리완료 후 ${AUTO_SERVE_MS / 60_000}분 → KDS 정리")
                }
                kitchen.serve(t.label, now)
            }
        }
        val marked = marks.all()
        queue = visibleTables
            .filter { it.occupied && !it.label.startsWith("포장") && it.label !in marked }
            .map { it.label }
            .sortedWith(compareBy<String>({ if (marks.priority(it) > 0) 0 else 1 },
                { marks.priority(it).takeIf { p -> p > 0 } ?: marks.orderSince(it) }))
        kitchen.setActiveSales(visibleTables.filter { it.occupied }.sumOf { amountOf(it) })
        busy.evaluate(visibleTables, { maxOf(marks.orderSince(it), kitchen.lastActivityAt(it)) }, { itemsOf(it) }, now)
    }

    // ------------------------------------------------------------------
    // 주문 화면(매출등록)의 '할인'·'서비스' 자리에 덮어 띄우는 서빙완료 버튼
    // ------------------------------------------------------------------

    private var saleButton: TextView? = null
    private var saleTable: String? = null
    @Volatile private var saleButtonHiddenUntil = 0L
    private var loggedSaleList = false
    private val saleTableText = Regex("(테이블|포장)\\s*/\\s*(\\d+)")

    private fun updateSaleButton(root: AccessibilityNodeInfo) {
        if (!lastWindowClass.endsWith("EasySale")) return hideSaleButton()
        if (System.currentTimeMillis() < saleButtonHiddenUntil) return hideSaleButton()
        if (!loggedSaleList) {
            root.findAccessibilityNodeInfosByViewId("${marks.targetPackage}:id/lvEasyList").firstOrNull()?.let { lv ->
                val sample = mutableListOf<String>()
                collectTexts(lv, sample, 0)
                if (sample.isNotEmpty()) {
                    loggedSaleList = true
                    Diag.add("주문목록샘플: " + sample.take(15).joinToString(" | "))
                }
            }
        }
        fun exact(t: String) = root.findAccessibilityNodeInfosByText(t)
            .firstOrNull { it.text?.toString()?.trim() == t && it.isVisibleToUser }
        val discount = exact("할인")
        val service = exact("서비스")
        val tableNode = root.findAccessibilityNodeInfosByText("/")
            .firstOrNull { saleTableText.containsMatchIn(it.text?.toString() ?: "") }
        val m = tableNode?.text?.toString()?.let { saleTableText.find(it) }
        if (discount == null || service == null || m == null) return hideSaleButton()
        val table = if (m.groupValues[1] == "포장") "포장" + m.groupValues[2] else m.groupValues[2]
        if (!marks.isPrepaid(table) && (table.startsWith("포장") || (!kitchen.knownTable(table) && marks.orderSince(table) == 0L))) return hideSaleButton()
        val r = Rect().also { discount.getBoundsInScreen(it) }
        r.union(Rect().also { service.getBoundsInScreen(it) })
        showSaleButton(table, r)
    }

    private fun showSaleButton(table: String, r: Rect) {
        saleTable = table
        val prepaid = marks.isPrepaid(table)
        val marked = marks.has(table)
        val d = resources.displayMetrics.density
        val b = saleButton ?: TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            textSize = 16f
            setLineSpacing(2 * d, 1f)
            setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
            elevation = 4 * d
            setOnClickListener { onSaleButton() }
            setOnLongClickListener {
                saleButtonHiddenUntil = System.currentTimeMillis() + 6_000L
                hideSaleButton()
                Diag.add("주문 화면 버튼 6초 임시 숨김 (할인·서비스 터치 허용)")
                handler.postDelayed(scanRunnable, 6_050L)
                true
            }
        }.also { saleButton = it }

        val mainLabel = if (prepaid) "${table}번 선결제 해제" else if (marked) "${table}번 서빙완료 해제" else "${table}번 서빙완료"
        if (r.height() >= (54 * d).toInt()) {
            val subColor = Color.parseColor(if (marked) "#CBD5E1" else "#CCFBF1")
            b.text = SpannableStringBuilder().apply {
                append(mainLabel, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("\n")
                val s = length
                append("길게 누르면 6초 숨김")
                setSpan(AbsoluteSizeSpan(12, true), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(subColor), s, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            b.text = mainLabel
        }

        val bgFill = Color.parseColor(if (prepaid) "#7C3AED" else if (marked) "#475569" else "#0D9488")
        val shape = GradientDrawable().apply {
            setColor(bgFill)
            cornerRadius = 12 * d
            setStroke((1.5f * d).toInt().coerceAtLeast(1), Color.parseColor("#66FFFFFF"))
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = 12 * d
        }
        b.background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), shape, mask)

        val lp = WindowManager.LayoutParams(
            r.width(), r.height(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; x = r.left; y = r.top }
        if (b.parent == null) wm.addView(b, lp) else wm.updateViewLayout(b, lp)
    }

    // ---- 바깥 프로그램(CCTV 등)에 주는 매장 배치·상태: 화면 영상 대신 글자 데이터 ----
    @Volatile private var floorLayout: org.json.JSONArray? = null

    private fun roundN(v: Float): Double = Math.round(v * 10000f) / 10000.0

    /** 테이블 칸의 상대 위치(0~1). 보이는 칸들을 감싸는 영역 기준이라 화면 크기와 무관. */
    private fun updateFloorLayout() {
        if (visibleTables.isEmpty()) return
        val minX = visibleTables.minOf { it.bounds.left }.toFloat()
        val minY = visibleTables.minOf { it.bounds.top }.toFloat()
        val w = (visibleTables.maxOf { it.bounds.right }.toFloat() - minX).coerceAtLeast(1f)
        val h = (visibleTables.maxOf { it.bounds.bottom }.toFloat() - minY).coerceAtLeast(1f)
        val arr = org.json.JSONArray()
        visibleTables.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left })).forEach { t ->
            arr.put(org.json.JSONObject().put("label", t.label)
                .put("x", roundN((t.bounds.left - minX) / w)).put("y", roundN((t.bounds.top - minY) / h))
                .put("w", roundN(t.bounds.width() / w)).put("h", roundN(t.bounds.height() / h)))
        }
        val old = floorLayout
        if (old == null || old.toString() != arr.toString()) {
            floorLayout = arr
            runCatching { java.io.File(filesDir, "floor_layout.json").writeText(arr.toString()) }
        }
    }

    private fun layoutArray(): org.json.JSONArray {
        floorLayout?.let { return it }
        val loaded = runCatching { org.json.JSONArray(java.io.File(filesDir, "floor_layout.json").readText()) }.getOrNull()
            ?: org.json.JSONArray()
        floorLayout = loaded
        return loaded
    }

    /** 배치 한 번 (칸 이름과 상대 위치) */
    fun floorLayoutJson(): String = org.json.JSONObject().put("tables", layoutArray()).toString()

    /** 자가진단용: 포스 테이블 화면을 지금 읽고 있는지, 마지막으로 읽은 시각 */
    fun healthScanJson(): org.json.JSONObject {
        val tables = visibleTables.size
        return org.json.JSONObject()
            .put("live", targetVisible && !overlayStale && tables >= 5)
            .put("targetVisible", targetVisible)
            .put("stale", overlayStale)
            .put("tables", tables)
            .put("lastLiveAt", lastLiveAt)
    }

    /** 칸마다 지금 상태: 손님·금액·서빙완료·선결제·조리 대기·서빙 순번·요청사항 */
    fun floorStateJson(): String {
        val live = targetVisible && !overlayStale && visibleTables.size >= 5
        val byLabel = visibleTables.associateBy { it.label }
        val memoTables = tablet?.memos()?.map { it.table }?.toSet() ?: emptySet()
        val arr = org.json.JSONArray()
        val lay = layoutArray()
        val now = System.currentTimeMillis()
        for (i in 0 until lay.length()) {
            val label = lay.getJSONObject(i).getString("label")
            val t = byLabel[label]
            val occ = t?.occupied == true
            val qIdx = queue.indexOf(label)
            val menu = org.json.JSONArray()
            val km = kitchen.menuOf(label)
            val items = if (km.isNotEmpty()) km else (t?.let { itemsOf(it).toList() } ?: emptyList())
            items.forEach { (n, q) -> menu.put(org.json.JSONObject().put("name", n).put("qty", q)) }
            arr.put(org.json.JSONObject().put("label", label)
                .put("occupied", occ)
                .put("amount", if (occ && t != null) amountOf(t) else 0L)
                .put("served", marks.has(label))
                .put("prepaid", marks.isPrepaid(label))
                .put("cooking", kitchen.hasUncooked(label))
                .put("nextNo", if (qIdx >= 0) qIdx + 1 else 0)
                .put("memo", label in memoTables)
                .put("orderAgeMin", kitchen.orderAgeMin(label, now))
                .put("items", menu))
        }
        val sales = kitchen.statsJson(now).optLong("totalSales", 0L)
        return org.json.JSONObject().put("live", live).put("at", now).put("totalSales", sales).put("tables", arr).toString()
    }

    private fun hideSaleButton() {
        saleButton?.takeIf { it.parent != null }?.let { runCatching { wm.removeView(it) } }
        saleTable = null
    }

    private fun onSaleButton() {
        val table = saleTable ?: return
        if (marks.isPrepaid(table)) {
            marks.removePrepaid(table)
            Diag.add("주문 화면 버튼: $table 선결제 해제")
            hideSaleButton()
            closeTargetTable = table
            closeDeadline = System.currentTimeMillis() + 4000
            handler.post(closeOrderScreen)
            return
        }
        val on = marks.toggle(table)
        if (on) kitchen.serve(table, System.currentTimeMillis()) else kitchen.unserve(table)
        soup.setRiceServed(table, on)
        Diag.add("주문 화면 버튼: $table 서빙완료 ${if (on) "표시" else "해제"}")
        hideSaleButton()
        // 표시 후 주문 화면을 닫습니다(그 화면의 X 하나만).
        closeTargetTable = table
        closeDeadline = System.currentTimeMillis() + 4000
        handler.post(closeOrderScreen)
    }

    private fun isPosIdle(): Boolean {
        val now = System.currentTimeMillis()
        if (!targetVisible || visibleTables.size < 5) return false
        if (lastWindowClass.endsWith("EasySale") || lastWindowClass.contains("AlertDialog")) return false
        if (now < closeDeadline) return false
        return now - lastUserTouchAt >= 4_000L
    }

    private fun currentEasySaleTable(root: AccessibilityNodeInfo): String? {
        val tableNode = root.findAccessibilityNodeInfosByText("/")
            .firstOrNull { saleTableText.containsMatchIn(it.text?.toString() ?: "") } ?: return null
        val m = saleTableText.find(tableNode.text?.toString() ?: "") ?: return null
        return if (m.groupValues[1] == "포장") "포장" + m.groupValues[2] else m.groupValues[2]
    }

    private fun findTableCellNode(root: AccessibilityNodeInfo, targetLabel: String): AccessibilityNodeInfo? {
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40) return
            val texts = mutableListOf<String>()
            collectTexts(n, texts, 0)
            val label = texts.firstOrNull { TABLE_LABEL.matches(it) }
            val isCell = label != null && (n.isClickable || n.isLongClickable) && texts.count { TABLE_LABEL.matches(it) } == 1
            if (isCell) {
                if (label == targetLabel) {
                    val r = Rect().also { n.getBoundsInScreen(it) }
                    if (r.width() > 20 && r.height() > 20) {
                        candidates += n to r
                        return
                    }
                }
                return
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return candidates.maxByOrNull { (_, r) -> r.width().toLong() * r.height() }?.first
    }

    private fun findTables(n: AccessibilityNodeInfo, out: MutableList<Table>, depth: Int) {
        if (depth > 40) return
        val texts = mutableListOf<String>()
        collectTexts(n, texts, 0)
        val label = texts.firstOrNull { TABLE_LABEL.matches(it) }
        val isCell = label != null && (n.isClickable || n.isLongClickable) && texts.count { TABLE_LABEL.matches(it) } == 1
        if (isCell) {
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (r.width() > 20 && r.height() > 20) {
                out += Table(label!!, r, texts.any { AMOUNT.containsMatchIn(it) }, texts)
                return
            }
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { findTables(it, out, depth + 1) }
    }

    private fun collectTexts(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int, maxOut: Int = 40) {
        if (depth > 12 || out.size > maxOut) return
        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it.lines().map { l -> l.trim() }.filter { l -> l.isNotEmpty() } }
        n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collectTexts(it, out, depth + 1, maxOut) }
    }

    /** 지금 화면의 구조를 글로 남깁니다(진단용). */
    fun dumpTree(): String {
        val sb = StringBuilder()
        val ws = runCatching { windows }.getOrNull().orEmpty()
        if (ws.isEmpty()) rootInActiveWindow?.let { dumpNode(it, sb, 0) }
        ws.forEach { w ->
            sb.append("== 창 ${w.type} ${w.title ?: ""}\n")
            w.root?.let { dumpNode(it, sb, 0) }
        }
        Diag.lastTree = sb.toString().ifEmpty { "(화면 구조를 못 읽음)" }
        Diag.add("화면 구조 기록 (${Diag.lastTree.lines().size}줄)")
        return Diag.lastTree
    }

    private fun dumpNode(n: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        if (depth > 30 || sb.length > 60_000) return
        val r = Rect().also { n.getBoundsInScreen(it) }
        sb.append("  ".repeat(depth))
            .append(n.className?.toString()?.substringAfterLast('.'))
        n.viewIdResourceName?.let { sb.append(" #").append(it.substringAfter(":id/")) }
        n.text?.let { sb.append(" \"").append(it.toString().replace("\n", "⏎").take(40)).append('"') }
        n.contentDescription?.let { sb.append(" d=").append(it.toString().take(30)) }
        if (n.isClickable) sb.append(" C")
        if (n.isLongClickable) sb.append(" L")
        sb.append(" [${r.left},${r.top},${r.right},${r.bottom}]\n")
        for (i in 0 until n.childCount) n.getChild(i)?.let { dumpNode(it, sb, depth + 1) }
    }

    fun refresh() { scan(); overlay?.invalidate() }

    // ------------------------------------------------------------------
    // 표시 창 (터치는 그대로 아래 이지포스로)
    // ------------------------------------------------------------------

    private fun addOverlay() {
        val v = OverlayView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm.addView(v, lp)
        overlay = v
    }

    private inner class OverlayView(ctx: Context) : View(ctx) {
        private val d = resources.displayMetrics.density
        private val cornerR = 6 * d
        private val bottomRadii = floatArrayOf(0f, 0f, 0f, 0f, cornerR, cornerR, cornerR, cornerR)
        private val ribbonPath = Path()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EB0D9488") }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0D9488"); style = Paint.Style.STROKE; strokeWidth = 2.5f * d
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 14 * d; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        }
        private val diagBg = Paint().apply { color = Color.parseColor("#CC0F172A") }
        private val diagText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#7CFC9A"); textSize = 10 * d }
        private val loc = IntArray(2)
        private val redFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EBDC2626") }
        private val redStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DC2626"); style = Paint.Style.STROKE; strokeWidth = 2.5f * d
        }
        private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
        private val badgeBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 1.5f * d
        }
        private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 12.5f * d; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        }
        private val boxShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38000000") }
        private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val boxBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#44FFFFFF"); style = Paint.Style.STROKE; strokeWidth = 1f * d
        }
        private val boxText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 16 * d; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        }

        /** 서빙 순서 번호, 다음 서빙(빨간 띠), 남은 서빙 수 */
        private var blinking = false
        private val prepaidFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EB7C3AED") }
        private val prepaidStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#7C3AED"); style = Paint.Style.STROKE; strokeWidth = 2.5f * d
        }
        private val amberFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EBD97706") }
        private val amberStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D97706"); style = Paint.Style.STROKE; strokeWidth = 2.5f * d
        }

        private fun textCenterY(cy: Float, p: Paint): Float {
            val fm = p.fontMetrics
            return cy - (fm.ascent + fm.descent) / 2f
        }

        private fun drawTableHighlight(c: Canvas, r: RectF, borderPaint: Paint, ribbonPaint: Paint, label: String) {
            c.drawRoundRect(r, cornerR, cornerR, borderPaint)
            val h = minOf(24 * d, r.height() / 3f)
            val band = RectF(r.left, r.bottom - h, r.right, r.bottom)
            ribbonPath.reset()
            ribbonPath.addRoundRect(band, bottomRadii, Path.Direction.CW)
            c.drawPath(ribbonPath, ribbonPaint)
            c.drawText(label, band.centerX(), textCenterY(band.centerY(), text), text)
        }

        private fun drawQueue(c: Canvas) {
            blinking = false
            val q = queue
            val byLabel = visibleTables.associateBy { it.label }
            q.forEachIndexed { i, label ->
                val t = byLabel[label] ?: return@forEachIndexed
                val r = RectF(t.bounds).apply { offset(-loc[0].toFloat(), -loc[1].toFloat()) }
                val cw = kitchen.cookedWaiting(label)
                val late = cw > 0L && System.currentTimeMillis() - cw > SERVE_CHECK_MS
                if (late) {
                    blinking = true
                    if ((System.currentTimeMillis() / 500) % 2 == 0L) {
                        drawTableHighlight(c, r, amberStroke, amberFill, "서빙 확인")
                    } else {
                        c.drawRoundRect(r, cornerR, cornerR, amberStroke)
                    }
                } else if (i == 0) {
                    drawTableHighlight(c, r, redStroke, redFill, "다음 서빙")
                }
                val tag = "#${i + 1}"
                val pillH = 24 * d
                val pillW = maxOf(32 * d, badgeText.measureText(tag) + 14 * d)
                val pillR = RectF(r.right - pillW - 5 * d, r.top + 5 * d, r.right - 5 * d, r.top + 5 * d + pillH)
                badge.color = Color.parseColor(if (i == 0) "#DC2626" else "#0F172A")
                c.drawRoundRect(pillR, pillH / 2f, pillH / 2f, badge)
                c.drawRoundRect(pillR, pillH / 2f, pillH / 2f, badgeBorder)
                c.drawText(tag, pillR.centerX(), textCenterY(pillR.centerY(), badgeText), badgeText)
            }
            // 남은 서빙 수: 포장0 칸 아래 빈 곳
            val anchor = visibleTables.firstOrNull { it.label.startsWith("포장") }
            val box = if (anchor != null) {
                val a = RectF(anchor.bounds).apply { offset(-loc[0].toFloat(), -loc[1].toFloat()) }
                RectF(a.left, a.bottom + 14 * d, a.right, a.bottom + 14 * d + 50 * d)
            } else RectF(width - 196 * d, height - 68 * d, width - 16 * d, height - 18 * d)
            val shadowBox = RectF(box.left, box.top + 2 * d, box.right, box.bottom + 3 * d)
            c.drawRoundRect(shadowBox, 14 * d, 14 * d, boxShadow)
            boxFill.color = Color.parseColor(if (q.isEmpty()) "#0D9488" else "#DC2626")
            c.drawRoundRect(box, 14 * d, 14 * d, boxFill)
            c.drawRoundRect(box, 14 * d, 14 * d, boxBorder)
            c.drawText(
                if (q.isEmpty()) "남은 서빙 없음" else "서빙 대기 ${q.size}건",
                box.centerX(), textCenterY(box.centerY(), boxText), boxText,
            )
            if (blinking) postInvalidateDelayed(500)
        }

        override fun onDraw(c: Canvas) {
            getLocationOnScreen(loc)
            if (targetVisible && !overlayStale) {
                val marked = marks.all()
                visibleTables.filter { it.label in marked }.forEach { t ->
                    val r = RectF(t.bounds).apply { offset(-loc[0].toFloat(), -loc[1].toFloat()) }
                    drawTableHighlight(c, r, stroke, fill, "서빙완료")
                }
                val prepaid = marks.prepaidAll()
                if (prepaid.isNotEmpty()) visibleTables.filter { it.label in prepaid && !it.occupied }.forEach { t ->
                    val r = RectF(t.bounds).apply { offset(-loc[0].toFloat(), -loc[1].toFloat()) }
                    drawTableHighlight(c, r, prepaidStroke, prepaidFill, "선결제")
                }
                if (visibleTables.size >= 5) drawQueue(c)
            }
            if (::voiceOrder.isInitialized) {
                val msg = voiceOrder.overlayBannerText()
                if (msg.isNotEmpty()) {
                    val tw = boxText.measureText(msg) + 34 * d
                    val bh = 38 * d
                    val cx = width / 2f
                    val br = RectF(cx - tw / 2f, 10 * d, cx + tw / 2f, 10 * d + bh)
                    boxFill.color = Color.parseColor(if (voiceOrder.isExecuting) "#E60D9488" else "#E61D4ED8")
                    c.drawRoundRect(br, bh / 2f, bh / 2f, boxFill)
                    c.drawRoundRect(br, bh / 2f, bh / 2f, boxBorder)
                    c.drawText(msg, br.centerX(), textCenterY(br.centerY(), boxText), boxText)
                }
            }
            receiptSkipper?.countdown()?.let { (left, rect) ->
                val rr = RectF(rect).apply { offset(-loc[0].toFloat(), -loc[1].toFloat()) }
                val label = "($left)"
                val bw = maxOf(52 * d, boxText.measureText(label) + 24 * d)
                val bh = 40 * d
                val bx = if (rr.right + 8 * d + bw <= width) rr.right + 8 * d else rr.left - 8 * d - bw
                val br = RectF(bx, rr.centerY() - bh / 2f, bx + bw, rr.centerY() + bh / 2f)
                boxFill.color = Color.parseColor("#E6DC2626")
                c.drawRoundRect(br, bh / 2f, bh / 2f, boxFill)
                c.drawRoundRect(br, bh / 2f, bh / 2f, boxBorder)
                c.drawText(label, br.centerX(), textCenterY(br.centerY(), boxText), boxText)
            }
            if (marks.diagOverlay) {
                val lines = listOf(Diag.lastScan.take(70)) + Diag.recent(6).map { it.take(70) }
                val lh = diagText.textSize * 1.3f
                val w = 460 * d
                c.drawRect(0f, height - lh * lines.size - 8 * d, w, height.toFloat(), diagBg)
                lines.forEachIndexed { i, l -> c.drawText(l, 6 * d, height - lh * (lines.size - i - 1) - 6 * d, diagText) }
            }
        }
    }
}

package com.chodang.servemark

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 포스기(이지포스) 하이브리드 음성 주문 자동 입력 실행기.
 * - 서버 이어폰에서 복창 확인 후 접수된 주문을 큐에 쌓음.
 * - 포스기가 테이블 기본 화면에서 4초 이상 유휴 상태일 때만 자동으로 테이블 열기 → 메뉴/할인 탭 → '주문' 클릭.
 * - 결제/다른 주문 조작 중이면 건드리지 않고 대기했다가 유휴 상태가 되는 즉시 자동 실행.
 * - 메뉴 버튼 중 하나라도 화면에 없으면 '주문'을 누르지 않고 창을 닫아 오주문을 방지하고 서버에게 음성으로 실패 보고.
 */
class VoiceOrderRunner(
    private val service: ServeService,
    private val isPosIdle: () -> Boolean,
    private val isEasySaleOpen: () -> Boolean,
    private val currentEasySaleTable: (AccessibilityNodeInfo) -> String?,
    private val findTableCellNode: (AccessibilityNodeInfo, String) -> AccessibilityNodeInfo?,
    private val targetPackage: () -> String,
    private val announcer: Announcer,
    private val onVisualChange: () -> Unit
) {
    companion object {
        /** 실패 이유가 이걸로 시작하면 '포스에 들어갔을 수도 있음' (주문 버튼은 눌림) */
        const val UNSURE_PREFIX = "UNSURE:"
        /**
         * 옵션상품 메뉴: 이름을 "부모>옵션" 으로 쓰면 (예: "모주>모주(병)")
         * 부모 버튼(모주 0원) → 뜨는 '옵션상품 선택' 팝업에서 옵션 버튼을 수량만큼 → 팝업 X 순서로 누름.
         * (2026-12-03 실제 포스 확인: 팝업은 옵션을 눌러도 안 닫히고, 같은 옵션을 다시 누르면 수량 +1, X 로 닫아도 선택은 유지)
         */
        const val OPTION_SEP = '>'
        private const val TAP_OPT = "\u0001opt:"
        private const val TAP_CLOSE_POPUP = "\u0001close"
        private val PRICE_SUFFIX = Regex("\\s*-?[0-9][0-9,]*원$")
        /** 버튼 글씨에서 가격을 떼고 공백을 없앤 이름 ("모주(잔) 2,000원" → "모주(잔)") */
        fun buttonName(text: CharSequence?): String =
            text?.toString().orEmpty().replace("\n", " ").trim().replace(PRICE_SUFFIX, "").replace(" ", "")
    }

    data class Item(val name: String, val qty: Int)
    data class Order(
        val id: Long,
        val table: String,
        val items: List<Item>,
        val raw: String,
        val queuedAt: Long,
        /** 태블릿 주문 번호 (음성 주문은 빈 값) */
        val tag: String = "",
        /** 태블릿 주문 결과 알림 (성공 여부, 실패 이유). 있으면 서버 이어폰 방송은 TabletHub 가 대신 함 */
        val onResult: ((Boolean, String) -> Unit)? = null,
        /** 계산 명령: 테이블을 열고 '카드(간편결제)' 버튼까지만 누름 */
        val checkout: Boolean = false,
    ) {
        fun spokenTable(): String = when {
            table.startsWith("포장") -> {
                val n = table.removePrefix("포장").trim()
                if (n.isNotEmpty()) "포장 ${n}번" else "포장"
            }
            table.all { it.isDigit() } -> "${table}번 테이블"
            else -> table
        }

        fun shortTable(): String = when {
            table.startsWith("포장") -> {
                val n = table.removePrefix("포장").trim()
                if (n.isNotEmpty()) "포장 ${n}번" else "포장"
            }
            table.all { it.isDigit() } -> "${table}번"
            else -> table
        }
    }

    private enum class Step { IDLE, CHECKOUT_CARD, CHECKOUT_VERIFY, OPENING_TABLE, TAPPING_ITEMS, SUBMITTING, WAITING_CLOSE }

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Order>()
    private var nextId = 1L
    private var active: Order? = null
    private var step: Step = Step.IDLE
    private var stepStartedAt = 0L
    private val pendingTaps = ArrayDeque<String>()
    /** 옵션 팝업 처리용: 마지막으로 누른 시각, 팝업 X 를 누른 시각(0 = 아직) */
    private var lastTapAt = 0L
    private var popupCloseAt = 0L
    private var lastResultText = ""
    @Volatile var isExecuting: Boolean = false
        private set

    private val tickRunnable = object : Runnable {
        override fun run() {
            tick()
            if (active != null || queue.isNotEmpty()) {
                main.postDelayed(this, if (active != null) 250L else 1000L)
            }
        }
    }

    /** JSON 문자열로 음성 주문 접수. (ok, idleNow, errorMsg) 반환 */
    fun enqueueJson(rawJson: String): Triple<Boolean, Boolean, String> {
        val o = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return Triple(false, false, "잘못된 주문 형식입니다.")
        val table = o.optString("table", "").trim()
        val arr = o.optJSONArray("items")
        if (table.isEmpty() || arr == null || arr.length() == 0) {
            return Triple(false, false, "테이블 또는 메뉴가 비어 있습니다.")
        }
        val items = mutableListOf<Item>()
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val name = it.optString("name", "").trim()
            val qty = it.optInt("qty", 1).coerceIn(1, 20)
            if (name.isNotEmpty()) items += Item(name, qty)
        }
        if (items.isEmpty()) return Triple(false, false, "유효한 메뉴가 없습니다.")
        val raw = o.optString("raw", "")

        var idleNow = false
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            val order = Order(nextId++, table, items, raw, System.currentTimeMillis())
            queue.addLast(order)
            idleNow = active == null && isPosIdle()
            Diag.add("음성주문 접수: ${order.spokenTable()} " + items.joinToString(", ") { "${it.name} ${it.qty}" } +
                if (idleNow) " (즉시 실행)" else " (유휴 대기)")
            onVisualChange()
            main.removeCallbacks(tickRunnable)
            main.post(tickRunnable)
            latch.countDown()
        }
        runCatching { latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return Triple(true, idleNow, "")
    }

    /** 음성 계산 접수: 그 테이블을 누르고 '카드(간편결제)' 버튼을 누른다. (ok, error) */
    fun enqueueCheckout(table: String): Pair<Boolean, String> {
        val t = table.trim()
        if (!Regex("^(\\d{1,3}|포장\\d*)$").matches(t)) return false to "테이블 번호가 올바르지 않습니다."
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            val order = Order(nextId++, t, emptyList(), "계산", System.currentTimeMillis(), checkout = true)
            queue.addLast(order)
            Diag.add("음성 계산 접수: ${order.spokenTable()}")
            onVisualChange()
            main.removeCallbacks(tickRunnable)
            main.post(tickRunnable)
            latch.countDown()
        }
        runCatching { latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return true to ""
    }

    /**
     * 태블릿 주문 접수 (메인 스레드에서 부름). 결과는 onResult 로 한 번만 알림.
     * TabletHub 가 자동 입력기가 비어 있을 때만 한 건씩 넘기므로 큐가 길어지지 않음.
     */
    fun enqueueTagged(table: String, items: List<Item>, tag: String, onResult: (Boolean, String) -> Unit) {
        val order = Order(nextId++, table, items, "tablet", System.currentTimeMillis(), tag, onResult)
        queue.addLast(order)
        Diag.add("태블릿주문 넘김: ${order.spokenTable()} " + items.joinToString(", ") { "${it.name} ${it.qty}" })
        onVisualChange()
        main.removeCallbacks(tickRunnable)
        main.post(tickRunnable)
    }

    /** 실행 중이거나 대기 중인 주문이 있는지 (메인 스레드에서 부름) */
    fun isBusy(): Boolean = active != null || queue.isNotEmpty() || isExecuting

    /** 대기 큐에 아직 남아 있는 태블릿 주문을 취소한다 (이미 실행 중이면 false) */
    fun cancelByTag(tag: String): Boolean {
        if (tag.isEmpty() || active?.tag == tag) return false
        val removed = queue.removeAll { it.tag == tag }
        if (removed) {
            Diag.add("태블릿 대기열 취소: $tag")
            onVisualChange()
        }
        return removed
    }

    fun cancelAll() {
        main.post {
            queue.forEach { it.onResult?.invoke(false, "자동 입력이 취소되었습니다.") }
            queue.clear()
            if (active != null) {
                closeEasySaleSilently()
                active?.onResult?.invoke(false, "자동 입력이 취소되었습니다.")
                active = null
                step = Step.IDLE
                isExecuting = false
                pendingTaps.clear()
            }
            onVisualChange()
        }
    }

    /** 포스기 오버레이 상단에 표시할 한 줄 상태 텍스트 (없으면 빈 문자열) */
    fun overlayBannerText(): String {
        val cur = active
        if (cur != null) {
            if (cur.checkout) return "💳 계산 화면 여는 중… (${cur.spokenTable()})"
            val kind = if (cur.tag.isNotEmpty()) "📱 태블릿 주문" else "🎤 음성 주문"
            return "$kind 자동 입력 중… (${cur.spokenTable()})"
        }
        val first = queue.firstOrNull() ?: return ""
        val kind = if (first.tag.isNotEmpty()) "📱 태블릿 주문" else "🎤 음성 주문"
        return if (queue.size == 1) {
            "$kind 대기 1건 (${first.spokenTable()}) · 포스기를 잠시 비워 두면 자동입력"
        } else {
            "$kind 대기 ${queue.size}건 (${first.spokenTable()} 외) · 포스기를 잠시 비워 두면 자동입력"
        }
    }

    fun statusJson(): String {
        val obj = JSONObject()
            .put("executing", isExecuting)
            .put("queueSize", queue.size)
            .put("idle", isPosIdle())
            .put("lastResult", lastResultText)
        active?.let { obj.put("activeTable", it.table) }
        val qArr = JSONArray()
        queue.forEach { qArr.put(JSONObject().put("id", it.id).put("table", it.table).put("items", it.items.size)) }
        obj.put("queue", qArr)
        return obj.toString()
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        queue.forEach { it.onResult?.invoke(false, "서빙매니저 앱이 멈췄습니다.") }
        queue.clear()
        active?.onResult?.invoke(false, "서빙매니저 앱이 멈췄습니다.")
        active = null
        step = Step.IDLE
        isExecuting = false
        pendingTaps.clear()
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        if (active == null) {
            if (queue.isEmpty()) {
                isExecuting = false
                onVisualChange()
                return
            }
            // 오래된 대기 주문(계산 1분·주문 5분 초과)은 안전을 위해 만료 처리
            val head = queue.first()
            val maxWait = if (head.checkout) 60_000L else 5 * 60_000L
            if (now - head.queuedAt > maxWait) {
                queue.removeFirst()
                Diag.add("자동주문 만료 취소: ${head.spokenTable()}")
                if (head.onResult != null) {
                    head.onResult.invoke(false, "포스기가 5분 넘게 바빠서 자동 입력을 못 했습니다.")
                } else {
                    val msg = "${head.spokenTable()} 음성 주문이 5분 이상 대기하여 취소되었습니다."
                    announcer.say(msg, mini = false, phones = true, target = "server", kind = "auto")
                }
                onVisualChange()
                return
            }
            if (!isPosIdle()) {
                onVisualChange()
                return
            }
            startNextOrder(queue.removeFirst())
            return
        }

        val order = active ?: return
        when (step) {
            Step.CHECKOUT_CARD -> {
                val root = service.rootInActiveWindow
                if (root != null && root.packageName?.toString() == targetPackage() && isEasySaleOpen() && now - stepStartedAt >= 700L) {
                    val opened = currentEasySaleTable(root)
                    if (opened != null && opened != order.table) {
                        closeEasySaleSilently()
                        failOrder(order, "열린 테이블($opened)이 요청(${order.table})과 다릅니다.")
                        return
                    }
                    val card = findCardButton(root)
                    if (card != null) {
                        if (!clickNode(card)) { closeEasySaleSilently(); failOrder(order, "카드(간편결제) 버튼 터치에 실패했습니다."); return }
                        Diag.add("음성 계산: ${order.spokenTable()} 카드(간편결제) 클릭")
                        step = Step.CHECKOUT_VERIFY
                        stepStartedAt = now
                        return
                    }
                }
                if (now - stepStartedAt > 5_000L) {
                    closeEasySaleSilently()
                    failOrder(order, "카드(간편결제) 버튼을 찾지 못했습니다.")
                }
            }
            Step.CHECKOUT_VERIFY -> {
                val root = service.rootInActiveWindow
                val blocked = root?.findAccessibilityNodeInfosByText("결제를 진행할 수 없")?.firstOrNull { it.isVisibleToUser }
                if (blocked != null) {
                    // 주문이 없는 테이블 등: 경고창 '확인' 누르고 주문 화면도 닫는다
                    val ok = root.findAccessibilityNodeInfosByText("확인").firstOrNull { it.isVisibleToUser && (it.isClickable || it.parent?.isClickable == true) }
                    if (ok != null) clickNode(ok)
                    main.postDelayed({ closeEasySaleSilently() }, 600L)
                    failOrder(order, "${order.spokenTable()}은 지금 결제할 수 없는 상태입니다.")
                    return
                }
                val reading = root?.findAccessibilityNodeInfosByText("카드를 읽")?.any { it.isVisibleToUser } == true
                if (reading || now - stepStartedAt > 2_500L) {
                    lastResultText = "계산 진행: ${order.spokenTable()}"
                    active = null; step = Step.IDLE; pendingTaps.clear()
                    main.postDelayed({ isExecuting = false; onVisualChange() }, 1_500L)
                }
            }
            Step.OPENING_TABLE -> {
                val root = service.rootInActiveWindow
                if (root != null && root.packageName?.toString() == targetPackage() && isEasySaleOpen()) {
                    val orderBtn = findSubmitButton(root)
                    if (orderBtn != null) {
                        verifyAndPrepareItems(root, order)
                        return
                    }
                }
                if (now - stepStartedAt > 4_000L) {
                    failOrder(order, "주문 화면이 열리지 않았습니다.")
                }
            }
            Step.TAPPING_ITEMS -> {
                val root = service.rootInActiveWindow
                if (root == null || root.packageName?.toString() != targetPackage() || !isEasySaleOpen()) {
                    failOrder(order, "주문 입력 중 화면이 바뀌었습니다.")
                    return
                }
                if (pendingTaps.isEmpty()) {
                    step = Step.SUBMITTING
                    stepStartedAt = now
                    return
                }
                // ── 옵션 팝업 단계 ──
                val head = pendingTaps.first()
                if (head.startsWith(TAP_OPT)) {
                    val opt = head.removePrefix(TAP_OPT)
                    val btn = findExactButton(root, opt)
                    if (btn == null) {
                        // 팝업이 아직 안 떴을 수 있으니 잠시 기다림
                        if (now - lastTapAt > 3_000L) failOrder(order, "옵션 창에서 '$opt' 버튼을 찾지 못했습니다.")
                        return
                    }
                    if (now - lastTapAt < 350L) return  // 같은 버튼 연속 터치가 씹히지 않게 간격
                    pendingTaps.removeFirst()
                    if (!clickNode(btn)) { failOrder(order, "'$opt' 터치에 실패했습니다."); return }
                    lastTapAt = now
                    Diag.add("자동주문 옵션 탭: $opt")
                    return
                }
                if (head == TAP_CLOSE_POPUP) {
                    val title = findOptionPopupTitle(root)
                    if (title == null) {  // 팝업 닫힘 확인 → 다음으로
                        pendingTaps.removeFirst(); popupCloseAt = 0L; lastTapAt = now
                        if (pendingTaps.isEmpty()) { step = Step.SUBMITTING; stepStartedAt = now }
                        return
                    }
                    if (now - lastTapAt < 600L) return  // 마지막 옵션 반영 기다림
                    if (popupCloseAt == 0L) {
                        val x = findOptionPopupClose(root, title)
                        if (x == null || !clickNode(x)) { failOrder(order, "옵션 창 닫기(X)를 찾지 못했습니다."); return }
                        popupCloseAt = now
                        Diag.add("자동주문 옵션 창 닫기")
                    } else if (now - popupCloseAt > 2_500L) {
                        failOrder(order, "옵션 창이 닫히지 않았습니다.")
                    }
                    return
                }
                val menuName = pendingTaps.removeFirst()
                val btn = findMenuButton(root, menuName)
                if (btn == null) {
                    closeEasySaleSilently()
                    failOrder(order, "$menuName 버튼을 찾지 못했습니다.")
                    return
                }
                val clicked = clickNode(btn)
                if (!clicked) {
                    closeEasySaleSilently()
                    failOrder(order, "$menuName 터치에 실패했습니다.")
                    return
                }
                Diag.add("음성주문 탭: $menuName")
                lastTapAt = now
                if (pendingTaps.isEmpty()) {
                    step = Step.SUBMITTING
                    stepStartedAt = now
                }
            }
            Step.SUBMITTING -> {
                val root = service.rootInActiveWindow
                if (root == null || root.packageName?.toString() != targetPackage() || !isEasySaleOpen()) {
                    failOrder(order, "주문 저장 전 화면이 닫혔습니다.")
                    return
                }
                val submitBtn = findSubmitButton(root)
                if (submitBtn == null) {
                    if (now - stepStartedAt > 2_500L) {
                        closeEasySaleSilently()
                        failOrder(order, "주문 버튼을 찾지 못했습니다.")
                    }
                    return
                }
                val ok = clickNode(submitBtn)
                if (!ok) {
                    closeEasySaleSilently()
                    failOrder(order, "주문 버튼 터치에 실패했습니다.")
                    return
                }
                Diag.add("음성주문 완료 클릭: ${order.spokenTable()}")
                step = Step.WAITING_CLOSE
                stepStartedAt = now
            }
            Step.WAITING_CLOSE -> {
                if (order.onResult == null) {
                    // 음성 주문: 기존 동작 그대로
                    if (!isEasySaleOpen() || now - stepStartedAt > 1_800L) completeOrder(order)
                } else if (!isEasySaleOpen()) {
                    completeOrder(order)
                } else if (now - stepStartedAt > 5_000L) {
                    // 태블릿 주문: '주문'은 눌렀는데 창이 안 닫힘 → 성공으로 치지 않고 사람 확인 요청.
                    // 이미 들어갔을 수도 있으니 '수동 입력'이 아니라 '확인'을 부탁하고, 창은 건드리지 않음.
                    failOrder(order, UNSURE_PREFIX + "주문 버튼은 눌렀지만 포스 주문 창이 닫히지 않았어요.")
                }
            }
            Step.IDLE -> {}
        }
    }

    private fun startNextOrder(order: Order) {
        val root = service.rootInActiveWindow
        if (root == null || root.packageName?.toString() != targetPackage()) {
            queue.addFirst(order)
            return
        }
        val cell = findTableCellNode(root, order.table)
        if (cell == null) {
            failOrder(order, "${order.spokenTable()} 칸을 포스 화면에서 찾지 못했습니다.")
            return
        }
        active = order
        isExecuting = true
        step = if (order.checkout) Step.CHECKOUT_CARD else Step.OPENING_TABLE
        stepStartedAt = System.currentTimeMillis()
        onVisualChange()
        val ok = clickNode(cell)
        if (!ok) {
            failOrder(order, "${order.spokenTable()} 열기에 실패했습니다.")
            return
        }
        Diag.add("음성주문 테이블 열기: ${order.spokenTable()}")
    }

    private fun verifyAndPrepareItems(root: AccessibilityNodeInfo, order: Order) {
        // 1) 열린 테이블 번호 일치 검증
        val opened = currentEasySaleTable(root)
        if (opened != null && opened != order.table) {
            closeEasySaleSilently()
            failOrder(order, "열린 테이블($opened)이 요청(${order.table})과 다릅니다.")
            return
        }
        // 2) 모든 요청 메뉴 버튼이 화면에 있는지 사전 검증 (부분 오주문 원천 차단)
        //    옵션 메뉴("모주>모주(잔)")는 부모 버튼(모주)만 미리 확인 (옵션 버튼은 팝업이 떠야 보임)
        val missing = order.items.map { it.name.substringBefore(OPTION_SEP) }.distinct().filter { findMenuButton(root, it) == null }
        if (missing.isNotEmpty()) {
            closeEasySaleSilently()
            failOrder(order, "${missing.joinToString(", ")} 메뉴 버튼을 찾지 못했습니다.")
            return
        }
        pendingTaps.clear()
        lastTapAt = 0L
        popupCloseAt = 0L
        order.items.filter { OPTION_SEP !in it.name }.forEach { item ->
            repeat(item.qty) { pendingTaps.addLast(item.name) }
        }
        // 옵션 메뉴는 부모별로 묶어서: 부모 1번 → 옵션들 수량만큼 → 팝업 닫기
        order.items.filter { OPTION_SEP in it.name }.groupBy { it.name.substringBefore(OPTION_SEP) }.forEach { (parent, opts) ->
            pendingTaps.addLast(parent)
            opts.forEach { o -> repeat(o.qty) { pendingTaps.addLast(TAP_OPT + o.name.substringAfter(OPTION_SEP)) } }
            pendingTaps.addLast(TAP_CLOSE_POPUP)
        }
        step = Step.TAPPING_ITEMS
        stepStartedAt = System.currentTimeMillis()
    }

    private fun completeOrder(order: Order) {
        lastResultText = "성공: ${order.spokenTable()}"
        Diag.add("자동주문 입력 성공: ${order.spokenTable()} (" + order.items.joinToString(", ") { "${it.name} ${it.qty}" } + ")")
        if (order.onResult != null) order.onResult.invoke(true, "")
        else announcer.say("${order.shortTable()} 주문 완료.", mini = false, phones = true, target = "server", kind = "auto")
        active = null
        step = Step.IDLE
        pendingTaps.clear()
        // 다음 대기 주문 실행 전 1.5초 여유
        main.postDelayed({
            isExecuting = false
            onVisualChange()
        }, 1_500L)
    }

    private fun failOrder(order: Order, reason: String) {
        lastResultText = "실패(${order.spokenTable()}): $reason"
        Diag.add("자동주문 실패(${order.spokenTable()}): $reason")
        if (order.onResult != null) order.onResult.invoke(false, reason)
        else announcer.say("${order.spokenTable()} 자동 ${if (order.checkout) "계산" else "주문"} 실패. $reason", mini = false, phones = true, target = "server", kind = "auto")
        active = null
        step = Step.IDLE
        pendingTaps.clear()
        isExecuting = false
        onVisualChange()
    }

    private fun closeEasySaleSilently() {
        val root = service.rootInActiveWindow ?: return
        if (root.packageName?.toString() != targetPackage()) return
        val btn = root.findAccessibilityNodeInfosByViewId("${targetPackage()}:id/btnClose")
            .firstOrNull { it.isVisibleToUser && (it.isClickable || it.parent?.isClickable == true) }
            ?: return
        clickNode(btn)
    }

    /** 하단 '카드(간편결제)' 버튼 (글자가 줄바꿈·공백으로 나뉘어도 찾음) */
    private fun findCardButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons, 0)
        return buttons.filter { n ->
            val t = n.text?.toString()?.replace(Regex("\\s+"), "").orEmpty()
            n.isVisibleToUser && t.contains("카드") && t.contains("간편결제")
        }.minByOrNull { n -> n.text?.length ?: 99 }
    }

    private fun findSubmitButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons, 0)
        return buttons.firstOrNull { n ->
            n.text?.toString()?.trim() == "주문" && n.isVisibleToUser
        }
    }

    private fun findMenuButton(root: AccessibilityNodeInfo, menuName: String): AccessibilityNodeInfo? {
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons, 0)
        val normTarget = menuName.replace(" ", "")
        // 0순위: 가격을 뗀 버튼 이름이 정확히 같음 ("콩국수" 가 "콩국수추가" 를, "모주" 가 "모주(잔)" 을 잡지 않게)
        buttons.firstOrNull { n -> n.isVisibleToUser && buttonName(n.text) == normTarget }?.let { return it }
        // 1순위: 버튼 텍스트가 정확히 메뉴명으로 시작 (예: "초당순두부 11,000원")
        buttons.firstOrNull { n ->
            val raw = n.text?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val norm = raw.replace(" ", "")
            n.isVisibleToUser && norm.startsWith(normTarget) && (normTarget.contains("할인") || !raw.contains("할인"))
        }?.let { return it }
        // 2순위: 메뉴명 포함 (예: "지평막걸리" ↔ "막걸리")
        return buttons.firstOrNull { n ->
            val norm = n.text?.toString()?.replace("\n", " ")?.replace(" ", "").orEmpty()
            n.isVisibleToUser && norm.contains(normTarget) && norm.contains("원")
        }
    }

    /** 이름이 정확히 같은 버튼만 (옵션 팝업용 — 비슷한 이름은 절대 누르지 않음) */
    private fun findExactButton(root: AccessibilityNodeInfo, name: String): AccessibilityNodeInfo? {
        val buttons = mutableListOf<AccessibilityNodeInfo>()
        collectButtons(root, buttons, 0)
        val target = name.replace(" ", "")
        return buttons.firstOrNull { it.isVisibleToUser && buttonName(it.text) == target }
    }

    /** '선택하신 상품의 옵션상품을 모두 선택해주세요' 팝업 제목 (없으면 팝업 닫힌 것) */
    private fun findOptionPopupTitle(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByText("옵션상품").firstOrNull { it.isVisibleToUser }

    /**
     * 옵션 팝업의 X: 제목 줄과 같은 높이에서 제목보다 오른쪽에 있는, 글씨 없는 누를 수 있는 작은 칸 중 가장 오른쪽.
     * (주문 화면 자체의 X 는 팝업 제목보다 위쪽에 있어서 걸리지 않음 → 주문 화면을 닫아 버리는 사고 방지)
     */
    private fun findOptionPopupClose(root: AccessibilityNodeInfo, title: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val t = Rect().also { title.getBoundsInScreen(it) }
        val all = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25 || all.size > 400) return
            all += n
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(root, 0)
        return all.filter { n ->
            if (!n.isVisibleToUser || n == title) return@filter false
            if (!n.isClickable && n.parent?.isClickable != true) return@filter false
            val label = n.text?.toString()?.trim().orEmpty()
            if (label.isNotEmpty() && label != "X" && label != "닫기") return@filter false
            val r = Rect().also { n.getBoundsInScreen(it) }
            r.width() in 15..160 && r.height() in 15..160 &&
                r.centerY() in (t.top - 12)..(t.bottom + 12) && r.centerX() > t.centerX()
        }.maxByOrNull { n -> Rect().also { n.getBoundsInScreen(it) }.right }
    }

    private fun collectButtons(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > 25 || out.size > 200) return
        val cls = n.className?.toString().orEmpty()
        if ((cls.endsWith("Button") || n.isClickable) && !n.text.isNullOrBlank()) {
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (r.width() > 20 && r.height() > 20) out += n
        }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collectButtons(it, out, depth + 1) }
    }

    private fun clickNode(n: AccessibilityNodeInfo): Boolean {
        val target = if (n.isClickable) n else n.parent ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
}

package com.chodang.unified.pos

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import com.chodang.unified.core.PosConfig
import com.chodang.unified.core.PosConfigStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 음성 주문 / 태블릿 주문 / 음성 계산을 pos_config.json 규칙에 따라 포스 화면에 자동 입력합니다.
 */
class VoiceOrderRunner(
    private val service: AccessibilityService,
    private val isPosIdle: () -> Boolean,
    private val isSaleWindowOpen: () -> Boolean,
    private val currentSaleTable: (AccessibilityNodeInfo) -> String?,
    private val findTableCellNode: (AccessibilityNodeInfo, String) -> AccessibilityNodeInfo?,
    private val isTargetWindow: (String) -> Boolean,
    private val announcer: Announcer,
    private val onVisualChange: () -> Unit
) {
    companion object {
        const val UNSURE_PREFIX = "UNSURE:"
        const val OPTION_SEP = '>'
        private const val TAP_OPT = "\u0001opt:"
        private const val TAP_CLOSE_POPUP = "\u0001close"
        private val PRICE_SUFFIX = Regex("\\s*-?[0-9][0-9,]*원$")

        fun buttonName(text: CharSequence?, cfg: PosConfig? = null): String {
            val raw = text?.toString().orEmpty().replace("\n", " ").trim()
            val stripped = if (cfg != null) cfg.stripPriceSuffix(raw) else raw.replace(PRICE_SUFFIX, "").trim()
            return stripped.replace(" ", "")
        }
    }

    data class Item(val name: String, val qty: Int)

    data class Order(
        val id: Long,
        val table: String,
        val items: List<Item>,
        val raw: String,
        val queuedAt: Long,
        val tag: String = "",
        val onResult: ((Boolean, String) -> Unit)? = null,
        val checkout: Boolean = false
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
    private var lastTapAt = 0L
    private var popupCloseAt = 0L
    private var lastResultText = ""

    @Volatile
    var isExecuting: Boolean = false
        private set

    private val tickRunnable = object : Runnable {
        override fun run() {
            runCatching { tick() }
            if (active != null || queue.isNotEmpty()) {
                main.postDelayed(this, if (active != null) 250L else 1000L)
            }
        }
    }

    fun enqueue(
        table: String,
        items: List<Item>,
        raw: String = "",
        tag: String = "",
        checkout: Boolean = false,
        onResult: ((Boolean, String) -> Unit)? = null
    ): Long {
        val id = nextId++
        val order = Order(id, table, items, raw, System.currentTimeMillis(), tag, onResult, checkout)
        main.post {
            queue.addLast(order)
            main.removeCallbacks(tickRunnable)
            main.post(tickRunnable)
            onVisualChange()
        }
        return id
    }

    fun bannerText(): String {
        val a = active
        if (a != null) {
            return if (a.checkout) "자동 계산 중: ${a.shortTable()}" else "자동 주문 입력 중: ${a.shortTable()}"
        }
        if (queue.isNotEmpty()) return "자동 입력 대기 ${queue.size}건"
        return ""
    }

    fun statusJson(): JSONObject {
        val qArr = JSONArray()
        queue.forEach { o ->
            qArr.put(
                JSONObject()
                    .put("id", o.id)
                    .put("table", o.table)
                    .put("checkout", o.checkout)
                    .put("queuedAt", o.queuedAt)
            )
        }
        return JSONObject()
            .put("executing", isExecuting)
            .put("step", step.name)
            .put("activeTable", active?.table ?: "")
            .put("queue", qArr)
            .put("lastResult", lastResultText)
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val cfg = PosConfigStore.current(service)
        val order = active
        if (order == null) {
            if (queue.isEmpty() || !isPosIdle()) return
            startNextOrder(queue.removeFirst())
            return
        }
        val root = service.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        if (root == null || !isTargetWindow(pkg)) {
            if (now - stepStartedAt > 12_000L) {
                failOrder(order, "포스 화면을 벗어났습니다.")
            }
            return
        }

        when (step) {
            Step.OPENING_TABLE -> {
                if (isSaleWindowOpen()) {
                    verifyAndPrepareItems(root, order, cfg)
                } else if (now - stepStartedAt > 5_000L) {
                    failOrder(order, "${order.spokenTable()} 주문 창이 열리지 않았습니다.")
                }
            }
            Step.CHECKOUT_CARD -> {
                if (isSaleWindowOpen()) {
                    val cardBtn = findCardButton(root, cfg)
                    if (cardBtn != null && clickNode(cardBtn)) {
                        step = Step.CHECKOUT_VERIFY
                        stepStartedAt = now
                    } else if (now - stepStartedAt > 5_000L) {
                        closeSaleSilently(cfg)
                        failOrder(order, "'${cfg.orderFlow.cardBtnPrimary}' 버튼을 찾지 못했습니다.")
                    }
                } else if (now - stepStartedAt > 5_000L) {
                    failOrder(order, "${order.spokenTable()} 주문 창이 열리지 않았습니다.")
                }
            }
            Step.CHECKOUT_VERIFY -> {
                val blocked = findNodeContaining(root, cfg.orderFlow.payBlockedText)
                if (blocked != null) {
                    findExactButton(root, cfg.orderFlow.confirmBtnText)?.let { clickNode(it) }
                    failOrder(order, "결제를 진행할 수 없는 상태입니다.")
                    return
                }
                if (findNodeContaining(root, cfg.orderFlow.cardPromptText) != null) {
                    completeOrder(order)
                } else if (now - stepStartedAt > 6_000L) {
                    completeOrder(order)
                }
            }
            Step.TAPPING_ITEMS -> {
                if (now - lastTapAt < 320L) return
                if (pendingTaps.isEmpty()) {
                    val submitBtn = findExactButton(root, cfg.orderFlow.submitBtnText)
                    if (submitBtn != null && clickNode(submitBtn)) {
                        step = Step.WAITING_CLOSE
                        stepStartedAt = now
                    } else {
                        closeSaleSilently(cfg)
                        failOrder(order, "'${cfg.orderFlow.submitBtnText}' 버튼을 찾지 못했습니다.")
                    }
                    return
                }
                val nextTap = pendingTaps.first()
                when {
                    nextTap == TAP_CLOSE_POPUP -> {
                        val closeBtn = findOptionPopupClose(root, cfg)
                        if (closeBtn != null && clickNode(closeBtn)) {
                            pendingTaps.removeFirst()
                            popupCloseAt = now
                            lastTapAt = now
                        } else if (now - stepStartedAt > 8_000L) {
                            closeSaleSilently(cfg)
                            failOrder(order, "옵션 팝업 닫기에 실패했습니다.")
                        }
                    }
                    nextTap.startsWith(TAP_OPT) -> {
                        if (findNodeContaining(root, cfg.orderFlow.optionPopupTitle) == null) {
                            if (now - stepStartedAt > 4_000L) {
                                closeSaleSilently(cfg)
                                failOrder(order, "옵션 선택 창이 열리지 않았습니다.")
                            }
                            return
                        }
                        val optName = nextTap.removePrefix(TAP_OPT)
                        val optNode = findMenuButton(root, optName, cfg)
                        if (optNode != null && clickNode(optNode)) {
                            pendingTaps.removeFirst()
                            lastTapAt = now
                        } else if (now - stepStartedAt > 6_000L) {
                            closeSaleSilently(cfg)
                            failOrder(order, "옵션 '${optName}' 버튼을 찾지 못했습니다.")
                        }
                    }
                    else -> {
                        if (popupCloseAt > 0L && now - popupCloseAt < 350L) return
                        val btn = findMenuButton(root, nextTap, cfg)
                        if (btn != null && clickNode(btn)) {
                            pendingTaps.removeFirst()
                            lastTapAt = now
                        } else if (now - stepStartedAt > 6_000L) {
                            closeSaleSilently(cfg)
                            failOrder(order, "'${nextTap}' 메뉴 버튼을 찾지 못했습니다.")
                        }
                    }
                }
            }
            Step.SUBMITTING -> {
                step = Step.WAITING_CLOSE
                stepStartedAt = now
            }
            Step.WAITING_CLOSE -> {
                if (!isSaleWindowOpen()) {
                    completeOrder(order)
                } else if (now - stepStartedAt > 5_000L) {
                    failOrder(order, UNSURE_PREFIX + "주문 버튼은 눌렀지만 포스 창이 닫히지 않았어요.")
                }
            }
            Step.IDLE -> {}
        }
    }

    private fun startNextOrder(order: Order) {
        val root = service.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        if (root == null || !isTargetWindow(pkg)) {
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
        if (!clickNode(cell)) {
            failOrder(order, "${order.spokenTable()} 열기에 실패했습니다.")
            return
        }
        DiagLog.add("자동입력 테이블 열기: ${order.spokenTable()}")
    }

    private fun verifyAndPrepareItems(root: AccessibilityNodeInfo, order: Order, cfg: PosConfig) {
        val opened = currentSaleTable(root)
        if (opened != null && opened != order.table) {
            closeSaleSilently(cfg)
            failOrder(order, "열린 테이블($opened)이 요청(${order.table})과 다릅니다.")
            return
        }
        val missing = order.items.map { it.name.substringBefore(OPTION_SEP) }.distinct()
            .filter { findMenuButton(root, it, cfg) == null }
        if (missing.isNotEmpty()) {
            closeSaleSilently(cfg)
            failOrder(order, "${missing.joinToString(", ")} 메뉴 버튼을 찾지 못했습니다.")
            return
        }
        pendingTaps.clear()
        lastTapAt = 0L
        popupCloseAt = 0L
        order.items.filter { OPTION_SEP !in it.name }.forEach { item ->
            repeat(item.qty) { pendingTaps.addLast(item.name) }
        }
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
        DiagLog.add("자동입력 성공: ${order.spokenTable()}")
        if (order.onResult != null) order.onResult.invoke(true, "")
        else announcer.say("${order.shortTable()} 주문 완료.", target = "server", kind = "auto")
        active = null
        step = Step.IDLE
        pendingTaps.clear()
        main.postDelayed({
            isExecuting = false
            onVisualChange()
        }, 1_500L)
    }

    private fun failOrder(order: Order, reason: String) {
        lastResultText = "실패(${order.spokenTable()}): $reason"
        DiagLog.add("자동입력 실패(${order.spokenTable()}): $reason")
        if (order.onResult != null) order.onResult.invoke(false, reason)
        else announcer.say("${order.spokenTable()} 자동 처리 실패. $reason", target = "server", kind = "auto")
        active = null
        step = Step.IDLE
        pendingTaps.clear()
        isExecuting = false
        onVisualChange()
    }

    private fun closeSaleSilently(cfg: PosConfig) {
        val root = service.rootInActiveWindow ?: return
        val pkg = root.packageName?.toString().orEmpty()
        if (!isTargetWindow(pkg)) return
        val btn = root.findAccessibilityNodeInfosByViewId(cfg.closeBtnViewId(pkg))
            .firstOrNull { it.isVisibleToUser && (it.isClickable || it.parent?.isClickable == true) }
        if (btn != null) clickNode(btn)
    }

    private fun findCardButton(root: AccessibilityNodeInfo, cfg: PosConfig): AccessibilityNodeInfo? {
        val primary = cfg.orderFlow.cardBtnPrimary
        val secondary = cfg.orderFlow.cardBtnSecondary
        return findFirstVisible(root) { n ->
            val t = n.text?.toString().orEmpty()
            (primary.isNotBlank() && t.contains(primary)) && (secondary.isBlank() || t.contains(secondary))
        } ?: findExactButton(root, primary)
    }

    private fun findExactButton(root: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (label.isBlank()) return null
        return findFirstVisible(root) { n ->
            n.text?.toString()?.trim() == label && (n.isClickable || n.parent?.isClickable == true)
        }
    }

    private fun findMenuButton(root: AccessibilityNodeInfo, menuName: String, cfg: PosConfig): AccessibilityNodeInfo? {
        val clean = menuName.replace(" ", "")
        return findFirstVisible(root) { n ->
            (n.isClickable || n.parent?.isClickable == true) && buttonName(n.text, cfg) == clean
        }
    }

    private fun findOptionPopupClose(root: AccessibilityNodeInfo, cfg: PosConfig): AccessibilityNodeInfo? {
        val title = findNodeContaining(root, cfg.orderFlow.optionPopupTitle) ?: return null
        val tr = Rect().also { title.getBoundsInScreen(it) }
        return findFirstVisible(root) { n ->
            if (!n.isClickable && n.parent?.isClickable != true) return@findFirstVisible false
            val nr = Rect().also { n.getBoundsInScreen(it) }
            nr.left >= tr.right - 20 && kotlin.math.abs(nr.centerY() - tr.centerY()) < 100
        }
    }

    private fun findNodeContaining(root: AccessibilityNodeInfo, keyword: String): AccessibilityNodeInfo? {
        if (keyword.isBlank()) return null
        return findFirstVisible(root) { n -> n.text?.toString()?.contains(keyword) == true }
    }

    private fun findFirstVisible(root: AccessibilityNodeInfo, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root.isVisibleToUser && pred(root)) return root
        for (i in 0 until root.childCount) {
            val c = root.getChild(i) ?: continue
            findFirstVisible(c, pred)?.let { return it }
        }
        return null
    }

    private fun clickNode(n: AccessibilityNodeInfo): Boolean {
        if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var p = n.parent
        var depth = 0
        while (p != null && depth < 3) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            p = p.parent
            depth++
        }
        return false
    }
}

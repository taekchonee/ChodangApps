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
    data class Item(val name: String, val qty: Int)
    data class Order(
        val id: Long,
        val table: String,
        val items: List<Item>,
        val raw: String,
        val queuedAt: Long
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

    private enum class Step { IDLE, OPENING_TABLE, TAPPING_ITEMS, SUBMITTING, WAITING_CLOSE }

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Order>()
    private var nextId = 1L
    private var active: Order? = null
    private var step: Step = Step.IDLE
    private var stepStartedAt = 0L
    private val pendingTaps = ArrayDeque<String>()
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

    fun cancelAll() {
        main.post {
            queue.clear()
            if (active != null) {
                closeEasySaleSilently()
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
            return "🎤 음성 주문 자동 입력 중… (${cur.spokenTable()})"
        }
        val first = queue.firstOrNull() ?: return ""
        return if (queue.size == 1) {
            "🎤 음성 주문 대기 1건 (${first.spokenTable()}) · 유휴 시 자동입력"
        } else {
            "🎤 음성 주문 대기 ${queue.size}건 (${first.spokenTable()} 외) · 유휴 시 자동입력"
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
        queue.clear()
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
            // 오래된 대기 주문(5분 초과)은 안전을 위해 만료 처리
            val head = queue.first()
            if (now - head.queuedAt > 5 * 60_000L) {
                queue.removeFirst()
                val msg = "${head.spokenTable()} 음성 주문이 5분 이상 대기하여 취소되었습니다."
                Diag.add("음성주문 만료 취소: ${head.spokenTable()}")
                announcer.say(msg, mini = false, phones = true, target = "server")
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
                if (!isEasySaleOpen() || now - stepStartedAt > 1_800L) {
                    completeOrder(order)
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
        step = Step.OPENING_TABLE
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
        val missing = order.items.map { it.name }.distinct().filter { findMenuButton(root, it) == null }
        if (missing.isNotEmpty()) {
            closeEasySaleSilently()
            failOrder(order, "${missing.joinToString(", ")} 메뉴 버튼을 찾지 못했습니다.")
            return
        }
        pendingTaps.clear()
        order.items.forEach { item ->
            repeat(item.qty) { pendingTaps.addLast(item.name) }
        }
        step = Step.TAPPING_ITEMS
        stepStartedAt = System.currentTimeMillis()
    }

    private fun completeOrder(order: Order) {
        lastResultText = "성공: ${order.spokenTable()}"
        Diag.add("음성주문 자동 입력 성공: ${order.spokenTable()} (" + order.items.joinToString(", ") { "${it.name} ${it.qty}" } + ")")
        announcer.say("${order.shortTable()} 주문 완료.", mini = false, phones = true, target = "server")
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
        Diag.add("음성주문 실패(${order.spokenTable()}): $reason")
        announcer.say("${order.spokenTable()} 자동 주문 실패. $reason", mini = false, phones = true, target = "server")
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

package com.chodang.servemark

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 카드 결제가 끝난 뒤 뜨는 '영수증 출력 / 미출력' 창이 보이면,
 * 정해 둔 시간(기본 5초) 뒤에 '미출력' 버튼만 눌러 준다. 그 사이 숫자 카운트다운을 미출력 버튼 옆에 그린다.
 * 직원이 그 안에 직접 버튼을 누르거나 창이 사라지면 아무것도 누르지 않는다.
 * '출력' 버튼은 절대 누르지 않는다.
 */
class ReceiptSkipper(
    private val service: ServeService,
    private val targetPackage: () -> String,
    private val delaySec: () -> Int,
    private val onVisualChange: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var seenAt = 0L
    private var clickedAt = 0L
    @Volatile private var shownLeft = 0
    @Volatile private var shownRect: Rect? = null

    private val loop = object : Runnable {
        override fun run() {
            runCatching { tick() }
            main.postDelayed(this, 300L)
        }
    }

    fun start() { main.removeCallbacks(loop); main.postDelayed(loop, 1000L) }
    fun stop() { main.removeCallbacks(loop); reset() }

    /** 오버레이용: 남은 초와 '미출력' 버튼 자리 (없으면 null) */
    fun countdown(): Pair<Int, Rect>? {
        val r = shownRect ?: return null
        return shownLeft to r
    }

    private fun reset() {
        seenAt = 0L
        if (shownRect != null) { shownRect = null; shownLeft = 0; onVisualChange() }
    }

    private fun tick() {
        val sec = delaySec()
        if (sec <= 0) { reset(); return }
        val now = System.currentTimeMillis()
        val root = service.rootInActiveWindow
        if (root == null || root.packageName?.toString() != targetPackage()) { reset(); return }
        val btn = findNoPrintButton(root)
        if (btn == null) { reset(); return }
        if (now - clickedAt < 4_000L) return  // 방금 눌렀으면 창이 닫힐 때까지 잠깐 기다림
        if (seenAt == 0L) {
            seenAt = now
            Diag.add("영수증 창 감지 → ${sec}초 뒤 미출력")
        }
        val left = ((sec * 1000L - (now - seenAt) + 999L) / 1000L).toInt().coerceAtLeast(0)
        val r = Rect().also { btn.getBoundsInScreen(it) }
        if (left != shownLeft || shownRect != r) {
            shownLeft = left; shownRect = r
            onVisualChange()
        }
        if (now - seenAt >= sec * 1000L) {
            val target = if (btn.isClickable) btn else btn.parent
            val ok = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            Diag.add("영수증 미출력 자동 클릭: ${if (ok) "성공" else "실패"}")
            clickedAt = now
            reset()
        }
    }

    /** '미출력' 글자가 있는 누를 수 있는 버튼 ('영수증'·'출력' 창일 때만 인식) */
    private fun findNoPrintButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val isReceiptWindow = root.findAccessibilityNodeInfosByText("영수증").any { it.isVisibleToUser } ||
            root.findAccessibilityNodeInfosByText("출력").any {
                it.isVisibleToUser && it.text?.toString()?.replace(Regex("\\s+"), "") == "출력"
            }
        if (!isReceiptWindow) return null
        return root.findAccessibilityNodeInfosByText("미출력").firstOrNull { n ->
            val t = n.text?.toString()?.replace(Regex("\\s+"), "").orEmpty()
            n.isVisibleToUser && t.length <= 8 && t.contains("미출력") &&
                (n.isClickable || n.parent?.isClickable == true)
        }
    }
}

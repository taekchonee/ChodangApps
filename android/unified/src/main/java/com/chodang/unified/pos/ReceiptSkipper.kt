package com.chodang.unified.pos

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import com.chodang.unified.core.PosConfigStore

/**
 * 결제 후 뜨는 영수증 출력/미출력 팝업을 pos_config.json 규칙에 따라 감지하고
 * 설정된 초(기본 5초) 뒤 '미출력' 버튼만 자동으로 눌러 줍니다.
 */
class ReceiptSkipper(
    private val service: AccessibilityService,
    private val isTargetWindow: (String) -> Boolean,
    private val delaySecOverride: () -> Int,
    private val onVisualChange: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var seenAt = 0L
    private var clickedAt = 0L

    @Volatile
    private var shownLeft = 0

    @Volatile
    private var shownRect: Rect? = null

    private val loop = object : Runnable {
        override fun run() {
            runCatching { tick() }
            main.postDelayed(this, 300L)
        }
    }

    fun start() {
        main.removeCallbacks(loop)
        main.postDelayed(loop, 1000L)
    }

    fun stop() {
        main.removeCallbacks(loop)
        reset()
    }

    fun countdown(): Pair<Int, Rect>? {
        val r = shownRect ?: return null
        return shownLeft to r
    }

    private fun reset() {
        seenAt = 0L
        if (shownRect != null) {
            shownRect = null
            shownLeft = 0
            onVisualChange()
        }
    }

    private fun tick() {
        val cfg = PosConfigStore.current(service).receiptSkip
        if (!cfg.enabled) {
            reset()
            return
        }
        val sec = delaySecOverride().let { if (it >= 0) it else cfg.delaySec }
        if (sec <= 0) {
            reset()
            return
        }
        val now = System.currentTimeMillis()
        val root = service.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        if (root == null || !isTargetWindow(pkg)) {
            reset()
            return
        }
        val btn = findSkipButton(root, cfg.triggerTexts, cfg.skipBtnText)
        if (btn == null) {
            reset()
            return
        }
        if (now - clickedAt < 4_000L) return
        if (seenAt == 0L) {
            seenAt = now
            DiagLog.add("영수증 창 감지 → ${sec}초 뒤 '${cfg.skipBtnText}' 자동 선택")
        }
        val left = ((sec * 1000L - (now - seenAt) + 999L) / 1000L).toInt().coerceAtLeast(0)
        val r = Rect().also { btn.getBoundsInScreen(it) }
        if (left != shownLeft || shownRect != r) {
            shownLeft = left
            shownRect = r
            onVisualChange()
        }
        if (now - seenAt >= sec * 1000L) {
            val target = if (btn.isClickable) btn else btn.parent
            val ok = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            DiagLog.add("영수증 '${cfg.skipBtnText}' 자동 클릭: ${if (ok) "성공" else "실패"}")
            clickedAt = now
            reset()
        }
    }

    private fun findSkipButton(
        root: AccessibilityNodeInfo,
        triggerTexts: List<String>,
        skipBtnText: String
    ): AccessibilityNodeInfo? {
        val isReceiptWindow = triggerTexts.any { kw ->
            root.findAccessibilityNodeInfosByText(kw).any { n ->
                n.isVisibleToUser && (kw.length >= 3 || n.text?.toString()?.replace(Regex("\\s+"), "") == kw)
            }
        }
        if (!isReceiptWindow) return null
        return root.findAccessibilityNodeInfosByText(skipBtnText).firstOrNull { n ->
            val t = n.text?.toString()?.replace(Regex("\\s+"), "").orEmpty()
            n.isVisibleToUser && t.length <= 10 && t.contains(skipBtnText) &&
                (n.isClickable || n.parent?.isClickable == true)
        }
    }
}

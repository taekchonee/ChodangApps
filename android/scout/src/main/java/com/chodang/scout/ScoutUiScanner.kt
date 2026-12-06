package com.chodang.scout

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

object ScoutUiScanner {
    private val PHONE_MASK = Regex("01[016789]-?\\d{3,4}-?\\d{4}")
    private val CARD_MASK = Regex("\\d{4}[- ]?\\d{4}[- ]?\\d{4}[- ]?\\d{2,4}")
    private val LONG_DIGIT_MASK = Regex("\\d{6,}")

    fun maskSensitiveText(raw: String): String {
        var s = raw.replace("\n", " ").trim()
        if (s.isEmpty()) return ""
        s = s.replace(CARD_MASK, "[CARD]")
        s = s.replace(PHONE_MASK, "[PHONE]")
        s = s.replace(LONG_DIGIT_MASK, "[NUM]")
        return s
    }

    fun scan(
        root: AccessibilityNodeInfo,
        windowClass: String,
        stage: String,
        screenW: Int,
        screenH: Int,
        maxDepth: Int = 16,
        maxNodes: Int = 950
    ): ScoutStageSnapshot {
        val w = screenW.coerceAtLeast(1)
        val h = screenH.coerceAtLeast(1)
        val screenArea = w.toLong() * h.toLong()
        val out = mutableListOf<ScoutNode>()

        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > maxDepth || out.size >= maxNodes) return
            val rect = Rect().also { n.getBoundsInScreen(it) }
            val rw = rect.width()
            val rh = rect.height()
            val area = rw.toLong() * rh.toLong()
            val txt = maskSensitiveText(n.text?.toString().orEmpty())
            val desc = maskSensitiveText(n.contentDescription?.toString().orEmpty())
            val vid = n.viewIdResourceName.orEmpty()
            val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()
            // 클릭 속성이 없더라도 커스텀 터치 타일 크기(60x45 이상 ~ 화면 45% 미만)면 좌표 수집
            val isTileContainer = rw >= 60 && rh >= 45 && area in 1L..(screenArea * 45L / 100L)
            if (n.isVisibleToUser && (txt.isNotEmpty() || desc.isNotEmpty() || vid.isNotEmpty() || n.isClickable || n.isLongClickable || isTileContainer)) {
                out += ScoutNode(
                    depth = depth,
                    cls = cls,
                    viewId = vid,
                    text = txt,
                    desc = desc,
                    clickable = n.isClickable,
                    longClickable = n.isLongClickable,
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom
                )
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, depth + 1)
            }
        }
        walk(root, 0)
        return ScoutStageSnapshot(
            stage = stage,
            capturedAt = System.currentTimeMillis(),
            packageName = root.packageName?.toString().orEmpty(),
            windowClass = windowClass,
            screenW = w,
            screenH = h,
            nodes = out
        )
    }
}

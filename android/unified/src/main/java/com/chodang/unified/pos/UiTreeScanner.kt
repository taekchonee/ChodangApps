package com.chodang.unified.pos

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.chodang.unified.scout.ScoutNode
import com.chodang.unified.scout.ScoutStageSnapshot
import org.json.JSONArray
import org.json.JSONObject

/**
 * [내 포스 화면 스캔] 및 선발대(POS Scout) UI 트리 추출기.
 * 개인정보(전화번호·카드번호·긴 숫자)를 자동 마스킹한 뒤 화면 구조와 유효 좌표를 추출합니다.
 */
object UiTreeScanner {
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

    fun scanWindow(
        root: AccessibilityNodeInfo?,
        windowClass: String = "",
        maxDepth: Int = 12,
        maxNodes: Int = 500
    ): JSONObject {
        val result = JSONObject()
            .put("capturedAt", System.currentTimeMillis())
            .put("windowClass", windowClass)
        if (root == null) {
            return result
                .put("ok", false)
                .put("reason", "활성 포스 창을 읽을 수 없습니다. 접근성 권한을 켜고 포스 화면을 열어 주세요.")
        }
        val pkg = root.packageName?.toString().orEmpty()
        result.put("ok", true).put("packageName", pkg)

        val nodes = collectScoutNodes(root, maxDepth, maxNodes)
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        result.put("nodeCount", nodes.size).put("nodes", arr)
        return result
    }

    fun scanForScout(
        root: AccessibilityNodeInfo,
        windowClass: String,
        stage: String,
        screenW: Int,
        screenH: Int
    ): ScoutStageSnapshot {
        val pkg = root.packageName?.toString().orEmpty()
        val nodes = collectScoutNodes(root, maxDepth = 14, maxNodes = 650)
        return ScoutStageSnapshot(
            stage = stage,
            capturedAt = System.currentTimeMillis(),
            packageName = pkg,
            windowClass = windowClass,
            screenW = screenW.coerceAtLeast(1),
            screenH = screenH.coerceAtLeast(1),
            nodes = nodes
        )
    }

    private fun collectScoutNodes(root: AccessibilityNodeInfo, maxDepth: Int, maxNodes: Int): List<ScoutNode> {
        val out = mutableListOf<ScoutNode>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > maxDepth || out.size >= maxNodes) return
            val rect = Rect().also { n.getBoundsInScreen(it) }
            val txt = maskSensitiveText(n.text?.toString().orEmpty())
            val desc = maskSensitiveText(n.contentDescription?.toString().orEmpty())
            val vid = n.viewIdResourceName.orEmpty()
            val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()
            val interactive = n.isClickable || n.isLongClickable
            if (n.isVisibleToUser && (txt.isNotEmpty() || desc.isNotEmpty() || vid.isNotEmpty() || interactive)) {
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
        return out
    }
}

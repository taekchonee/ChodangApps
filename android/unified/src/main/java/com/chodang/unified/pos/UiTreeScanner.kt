package com.chodang.unified.pos

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * [내 포스 화면 스캔] UI 트리 추출기.
 * 현재 활성화된 포스 창의 노드 구조(viewId, class, bounds, clickable, 마스킹된 text)를 JSON으로 덤프해
 * 2단계 Gemini AI가 pos_config.json을 자동 생성·자가 수리할 수 있게 준비합니다.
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
        maxDepth: Int = 10,
        maxNodes: Int = 350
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

        val nodes = JSONArray()
        var count = 0
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > maxDepth || count >= maxNodes) return
            val rect = Rect().also { n.getBoundsInScreen(it) }
            val txt = maskSensitiveText(n.text?.toString().orEmpty())
            val desc = maskSensitiveText(n.contentDescription?.toString().orEmpty())
            val vid = n.viewIdResourceName.orEmpty()
            val cls = n.className?.toString()?.substringAfterLast('.').orEmpty()
            if (n.isVisibleToUser && (txt.isNotEmpty() || desc.isNotEmpty() || vid.isNotEmpty() || n.isClickable)) {
                nodes.put(
                    JSONObject()
                        .put("d", depth)
                        .put("cls", cls)
                        .put("id", vid)
                        .put("txt", txt)
                        .put("desc", desc)
                        .put("click", n.isClickable)
                        .put("bounds", "${rect.left},${rect.top},${rect.right},${rect.bottom}")
                )
                count++
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, depth + 1)
            }
        }
        walk(root, 0)
        result.put("nodeCount", count).put("nodes", nodes)
        return result
    }
}

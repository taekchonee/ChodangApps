package com.chodang.scout

import org.json.JSONArray
import org.json.JSONObject

data class ScoutNode(
    val depth: Int,
    val cls: String,
    val viewId: String,
    val text: String,
    val desc: String,
    val clickable: Boolean,
    val longClickable: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val primaryLabel: String get() = text.ifBlank { desc }.trim()

    fun containsPoint(x: Int, y: Int): Boolean = x in left..right && y in top..bottom

    fun toJson(): JSONObject = JSONObject()
        .put("d", depth)
        .put("cls", cls)
        .put("id", viewId)
        .put("txt", text)
        .put("desc", desc)
        .put("click", clickable)
        .put("longClick", longClickable)
        .put("bounds", "$left,$top,$right,$bottom")

    companion object {
        fun fromJson(o: JSONObject): ScoutNode {
            val parts = o.optString("bounds", "0,0,0,0").split(',').mapNotNull { it.trim().toIntOrNull() }
            return ScoutNode(
                depth = o.optInt("d", 0),
                cls = o.optString("cls", ""),
                viewId = o.optString("id", ""),
                text = o.optString("txt", ""),
                desc = o.optString("desc", ""),
                clickable = o.optBoolean("click", false),
                longClickable = o.optBoolean("longClick", false),
                left = parts.getOrElse(0) { 0 },
                top = parts.getOrElse(1) { 0 },
                right = parts.getOrElse(2) { 0 },
                bottom = parts.getOrElse(3) { 0 }
            )
        }
    }
}

data class ScoutStageSnapshot(
    val stage: String,
    val capturedAt: Long,
    val packageName: String,
    val windowClass: String,
    val screenW: Int,
    val screenH: Int,
    val nodes: List<ScoutNode>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("stage", stage)
        .put("capturedAt", capturedAt)
        .put("packageName", packageName)
        .put("windowClass", windowClass)
        .put("screenW", screenW)
        .put("screenH", screenH)
        .put("nodeCount", nodes.size)
        .put("nodes", JSONArray().apply { nodes.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): ScoutStageSnapshot {
            val list = mutableListOf<ScoutNode>()
            val arr = o.optJSONArray("nodes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { list += ScoutNode.fromJson(it) }
                }
            }
            return ScoutStageSnapshot(
                stage = o.optString("stage", ""),
                capturedAt = o.optLong("capturedAt", 0L),
                packageName = o.optString("packageName", ""),
                windowClass = o.optString("windowClass", ""),
                screenW = o.optInt("screenW", 1280).coerceAtLeast(1),
                screenH = o.optInt("screenH", 800).coerceAtLeast(1),
                nodes = list
            )
        }
    }
}

data class HitboxItem(
    val label: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val longClickable: Boolean,
    val detail: String = "",
    val price: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("label", label)
        .put("left", left)
        .put("top", top)
        .put("right", right)
        .put("bottom", bottom)
        .put("clickable", clickable)
        .put("longClickable", longClickable)
        .put("detail", detail)
        .put("price", price)
}

data class MenuGridInfo(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val cols: Int,
    val rows: Int
) {
    fun toJson(): JSONObject = JSONObject()
        .put("left", left)
        .put("top", top)
        .put("right", right)
        .put("bottom", bottom)
        .put("cols", cols)
        .put("rows", rows)
}

enum class ScoutGrade(val code: String, val title: String) {
    NOT_SCANNED("NOT_SCANNED", "미진단 (촬영 전)"),
    GRADE_A("GRADE_A", "🟢 Grade A · 완전 가능 (전체 기능 추천)"),
    GRADE_B("GRADE_B", "🟡 Grade B · 부분 가능 (일부 기능만 추천)"),
    GRADE_C("GRADE_C", "🔴 Grade C · 지원 불가 (결제 비추천)")
}

data class ScoutReport(
    val grade: ScoutGrade,
    val summary: String,
    val detectedPackage: String,
    val capturedStages: List<String>,
    val screenW: Int,
    val screenH: Int,
    val tableCount: Int,
    val tableHitboxes: List<HitboxItem>,
    val zoneTabs: List<HitboxItem> = emptyList(),
    val tablesByZone: Map<String, List<HitboxItem>> = emptyMap(),
    val menuCount: Int,
    val sampleMenus: List<String>,
    val menuCategoryTabs: List<HitboxItem> = emptyList(),
    val menuHitboxes: List<HitboxItem>,
    val menusByCategory: Map<String, List<HitboxItem>> = emptyMap(),
    val menuGrid: MenuGridInfo? = null,
    val actionButtons: List<HitboxItem>,
    val paymentButtons: List<HitboxItem>,
    val recommendedModules: List<String>,
    val warnings: List<String>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("grade", grade.code)
        .put("gradeTitle", grade.title)
        .put("summary", summary)
        .put("detectedPackage", detectedPackage)
        .put("capturedStages", JSONArray(capturedStages))
        .put("screenW", screenW)
        .put("screenH", screenH)
        .put("tableCount", tableCount)
        .put("tableHitboxes", JSONArray().apply { tableHitboxes.forEach { put(it.toJson()) } })
        .put("zoneTabs", JSONArray().apply { zoneTabs.forEach { put(it.toJson()) } })
        .put("tablesByZone", JSONObject().apply {
            tablesByZone.forEach { (k, v) -> put(k, JSONArray().apply { v.forEach { put(it.toJson()) } }) }
        })
        .put("menuCount", menuCount)
        .put("sampleMenus", JSONArray(sampleMenus))
        .put("menuCategoryTabs", JSONArray().apply { menuCategoryTabs.forEach { put(it.toJson()) } })
        .put("menuHitboxes", JSONArray().apply { menuHitboxes.forEach { put(it.toJson()) } })
        .put("menusByCategory", JSONObject().apply {
            menusByCategory.forEach { (k, v) -> put(k, JSONArray().apply { v.forEach { put(it.toJson()) } }) }
        })
        .apply { if (menuGrid != null) put("menuGrid", menuGrid.toJson()) }
        .put("actionButtons", JSONArray().apply { actionButtons.forEach { put(it.toJson()) } })
        .put("paymentButtons", JSONArray().apply { paymentButtons.forEach { put(it.toJson()) } })
        .put("recommendedModules", JSONArray(recommendedModules))
        .put("warnings", JSONArray(warnings))
}

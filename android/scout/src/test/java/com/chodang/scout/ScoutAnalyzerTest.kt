package com.chodang.scout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoutAnalyzerTest {

    @Test
    fun gradesUnknownPosProperlyAndNormalizesUpdaterUrl() {
        val tablesSnap = ScoutStageSnapshot(
            stage = "tables",
            capturedAt = 1000L,
            packageName = "com.unknown.pos.app",
            windowClass = "MainTableActivity",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(
                ScoutNode(1, "LinearLayout", "c1", "", "", true, true, 40, 80, 240, 220),
                ScoutNode(2, "TextView", "t1", "1", "", false, false, 50, 90, 120, 120),
                ScoutNode(1, "LinearLayout", "c2", "", "", true, true, 260, 80, 460, 220),
                ScoutNode(2, "TextView", "t2", "2", "", false, false, 270, 90, 340, 120)
            )
        )
        val orderSnap = ScoutStageSnapshot(
            stage = "order",
            capturedAt = 2000L,
            packageName = "com.unknown.pos.app",
            windowClass = "OrderActivity",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(
                ScoutNode(2, "Button", "m1", "대표 메뉴 10,000원", "", true, false, 600, 120, 780, 200),
                ScoutNode(2, "Button", "m2", "추가 음료 2,000원", "", true, false, 800, 120, 980, 200),
                ScoutNode(2, "Button", "a1", "주문", "", true, false, 900, 700, 1050, 770)
            )
        )

        val report = ScoutAnalyzer.analyze(mapOf("tables" to tablesSnap, "order" to orderSnap))
        assertEquals(ScoutGrade.GRADE_A, report.grade)
        assertEquals(2, report.tableCount)
        assertEquals(2, report.menuCount)
        assertEquals(1, report.actionButtons.size)
        assertEquals("http://192.168.0.100:8765/scout-debug.apk", ScoutUpdater.normalizeApkUrl("192.168.0.100:8765"))
    }

    @Test
    fun opaqueCanvasGradesC() {
        val opaque = ScoutStageSnapshot(
            stage = "tables",
            capturedAt = 1000L,
            packageName = "com.opaque.pos",
            windowClass = "CanvasActivity",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(ScoutNode(0, "SurfaceView", "cv", "", "", true, false, 0, 0, 1280, 800))
        )
        val report = ScoutAnalyzer.analyze(mapOf("tables" to opaque))
        assertEquals(ScoutGrade.GRADE_C, report.grade)
        assertTrue(report.recommendedModules.isEmpty())
    }
}

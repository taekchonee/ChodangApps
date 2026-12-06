package com.chodang.unified

import com.chodang.unified.scout.PosScoutAnalyzer
import com.chodang.unified.scout.ScoutGrade
import com.chodang.unified.scout.ScoutNode
import com.chodang.unified.scout.ScoutStageSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PosScoutAnalyzerTest {

    @Test
    fun emptySessionReturnsNotScanned() {
        val report = PosScoutAnalyzer.analyze(emptyMap())
        assertEquals(ScoutGrade.NOT_SCANNED, report.grade)
        assertEquals(0, report.tableCount)
    }

    @Test
    fun unknownPosWithTablesAndMenusGradesA() {
        val tablesSnap = ScoutStageSnapshot(
            stage = "tables",
            capturedAt = 1000L,
            packageName = "com.unknown.pos.app",
            windowClass = "MainTableActivity",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(
                ScoutNode(1, "LinearLayout", "cell1", "", "", true, true, 40, 80, 240, 220),
                ScoutNode(2, "TextView", "t1", "1", "", false, false, 50, 90, 120, 120),
                ScoutNode(1, "LinearLayout", "cell2", "", "", true, true, 260, 80, 460, 220),
                ScoutNode(2, "TextView", "t2", "2", "", false, false, 270, 90, 340, 120),
                ScoutNode(1, "LinearLayout", "cell3", "", "", true, true, 480, 80, 680, 220),
                ScoutNode(2, "TextView", "t3", "포장 1", "", false, false, 490, 90, 580, 120)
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
                ScoutNode(2, "Button", "m1", "불고기 덮밥 11,000원", "", true, false, 600, 120, 780, 200),
                ScoutNode(2, "Button", "m2", "돈까스 12,000원", "", true, false, 800, 120, 980, 200),
                ScoutNode(2, "Button", "m3", "공기밥 1,000원", "", true, false, 1000, 120, 1180, 200),
                ScoutNode(2, "Button", "act1", "주문", "", true, false, 900, 700, 1050, 770),
                ScoutNode(2, "Button", "act2", "카드결제", "", true, false, 1060, 700, 1220, 770)
            )
        )

        val report = PosScoutAnalyzer.analyze(mapOf("tables" to tablesSnap, "order" to orderSnap))
        assertEquals(ScoutGrade.GRADE_A, report.grade)
        assertEquals("com.unknown.pos.app", report.detectedPackage)
        assertEquals(3, report.tableCount)
        assertEquals(3, report.menuCount)
        assertEquals(2, report.actionButtons.size)
        assertEquals(listOf("serving", "kds", "voice", "tablet"), report.recommendedModules)
    }

    @Test
    fun tablesOnlyPosGradesB() {
        val tablesSnap = ScoutStageSnapshot(
            stage = "tables",
            capturedAt = 1000L,
            packageName = "com.partial.pos",
            windowClass = "TableScreen",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(
                ScoutNode(1, "Button", "t1", "10", "", true, false, 50, 100, 200, 220),
                ScoutNode(1, "Button", "t2", "11", "", true, false, 220, 100, 370, 220)
            )
        )
        val report = PosScoutAnalyzer.analyze(mapOf("tables" to tablesSnap))
        assertEquals(ScoutGrade.GRADE_B, report.grade)
        assertEquals(listOf("serving", "kds"), report.recommendedModules)
    }

    @Test
    fun opaqueCanvasPosGradesCWithNoRecommendations() {
        val canvasOnly = ScoutStageSnapshot(
            stage = "tables",
            capturedAt = 1000L,
            packageName = "com.opaque.canvaspos",
            windowClass = "MainActivity",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(
                ScoutNode(0, "SurfaceView", "canvas", "", "", true, false, 0, 0, 1280, 800)
            )
        )
        val report = PosScoutAnalyzer.analyze(mapOf("tables" to canvasOnly))
        assertEquals(ScoutGrade.GRADE_C, report.grade)
        assertTrue(report.recommendedModules.isEmpty())
    }
}

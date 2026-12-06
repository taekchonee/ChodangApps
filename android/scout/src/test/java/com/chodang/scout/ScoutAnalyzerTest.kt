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
    fun extractsNonClickableTableTilesAndIgnoresSidebarChrome() {
        val mixedSnap = ScoutStageSnapshot(
            stage = "tables",
            capturedAt = 1000L,
            packageName = "com.touch.pos",
            windowClass = "TableMapActivity",
            screenW = 1280,
            screenH = 800,
            nodes = listOf(
                // 상단 툴바 & 사이드바 클릭 버튼들 (테이블이 아님!)
                ScoutNode(1, "Button", "b1", "총매출", "", true, false, 950, 20, 1080, 70),
                ScoutNode(1, "Button", "b2", "분할", "", true, false, 10, 220, 120, 270),
                ScoutNode(1, "Button", "b3", "이동", "", true, false, 10, 280, 120, 330),
                ScoutNode(1, "TextView", "cnt0", "0", "", false, false, 90, 480, 120, 510),
                // 실제 테이블 타일 (clickable = false 인 커스텀 컨테이너)
                ScoutNode(2, "ViewGroup", "", "", "", false, false, 200, 180, 380, 340),
                ScoutNode(3, "TextView", "", "11", "", false, false, 270, 230, 310, 270),
                ScoutNode(2, "ViewGroup", "", "", "", false, false, 390, 180, 570, 340),
                ScoutNode(3, "TextView", "", "12", "", false, false, 460, 230, 500, 270),
                ScoutNode(2, "ViewGroup", "", "", "", false, false, 960, 320, 1140, 460),
                ScoutNode(3, "TextView", "", "포장0", "", false, false, 1020, 370, 1090, 410)
            )
        )

        val tables = ScoutAnalyzer.extractTableHitboxes(mixedSnap)
        assertEquals(listOf("11", "12", "포장0"), tables.map { it.label })
        assertEquals(200, tables[0].left)
        assertEquals(380, tables[0].right)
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

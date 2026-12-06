package com.chodang.scout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoutAnalyzerTest {

    @Test
    fun separatesPosActionButtonsFromRealRestaurantMenuTiles() {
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
                // 포스 기능 버튼들 (모두 actionButtons로 분류되어야 함)
                ScoutNode(2, "Button", "a0", "전체선택", "", true, false, 20, 350, 110, 395),
                ScoutNode(2, "Button", "a1", "삭제", "", true, false, 115, 350, 200, 395),
                ScoutNode(2, "Button", "a2", "금액변경", "", true, false, 205, 350, 290, 395),
                ScoutNode(2, "Button", "a3", "할인", "", true, false, 295, 350, 380, 395),
                ScoutNode(2, "Button", "a4", "카드(간편결제)", "", true, false, 120, 720, 240, 780),
                ScoutNode(2, "Button", "a5", "중간계산서", "", true, false, 360, 720, 480, 780),
                ScoutNode(2, "Button", "a6", "더치페이", "", true, false, 600, 720, 720, 780),
                ScoutNode(2, "Button", "a7", "주문", "", true, false, 900, 720, 1050, 780),
                // 왼쪽 정산 요약 라벨 ('원'이 붙어도 메뉴로 오인하면 안 됨)
                ScoutNode(2, "TextView", "s1", "총매출액 0원", "", false, false, 20, 460, 220, 505),
                ScoutNode(2, "TextView", "s2", "받을금액 0원", "", false, false, 20, 550, 220, 595),
                // 메뉴 대분류 탭 (음식 그리드 위 [메뉴], [기타]) - 깊은 트리(depth 24)
                ScoutNode(24, "TextView", "c1", "메뉴", "", false, false, 530, 105, 650, 165),
                ScoutNode(24, "TextView", "c2", "기타", "", false, false, 660, 105, 780, 165),
                // 실제 식당 음식 메뉴 타일 (1: clickable=false 단일 노드 "메뉴명 가격원", 2: 이름+가격 분리형)
                ScoutNode(24, "TextView", "", "김치찌개 10,000원", "", false, false, 530, 210, 680, 300),
                ScoutNode(24, "TextView", "", "모주 0원", "", false, false, 690, 210, 840, 300),
                ScoutNode(24, "TextView", "", "세트할인 -3,000원", "", false, false, 850, 210, 1000, 300),
                ScoutNode(24, "ViewGroup", "", "", "", false, false, 530, 310, 680, 400),
                ScoutNode(25, "TextView", "", "제육볶음", "", false, false, 545, 325, 665, 355),
                ScoutNode(25, "TextView", "", "12,000원", "", false, false, 545, 360, 665, 390)
            )
        )

        val report = ScoutAnalyzer.analyze(mapOf("tables" to tablesSnap, "order" to orderSnap))
        assertEquals(ScoutGrade.GRADE_A, report.grade)
        assertEquals(2, report.tableCount)
        assertEquals(listOf("메뉴", "기타"), report.menuCategoryTabs.map { it.label })
        assertEquals(listOf("김치찌개", "모주", "세트할인", "제육볶음"), report.sampleMenus)
        assertEquals(8, report.actionButtons.size)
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
                ScoutNode(1, "Button", "b1", "총매출", "", true, false, 950, 20, 1080, 70),
                // 테이블 그리드 위 구역·층 탭 (1층, 2층)
                ScoutNode(1, "Button", "z1", "1층", "", true, false, 200, 110, 310, 160),
                ScoutNode(1, "Button", "z2", "2층", "", true, false, 320, 110, 430, 160),
                ScoutNode(1, "Button", "b2", "분할", "", true, false, 10, 220, 120, 270),
                ScoutNode(1, "Button", "b3", "이동", "", true, false, 10, 280, 120, 330),
                ScoutNode(1, "TextView", "cnt0", "0", "", false, false, 90, 480, 120, 510),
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
        val zones = ScoutAnalyzer.extractZoneTabs(mixedSnap, tables)
        assertEquals(listOf("1층", "2층"), zones.map { it.label })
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

    @Test
    fun parsesPairingLinkAndCodeFromClipboard() {
        val parsedFull = ScoutStore.parseClipboardLink("http://192.168.0.100:3000/?code=CD-7X9K")
        assertEquals("http://192.168.0.100:3000" to "CD-7X9K", parsedFull)

        val parsedCodeOnly = ScoutStore.parseClipboardLink("CD-4A8M")
        assertEquals("" to "CD-4A8M", parsedCodeOnly)
    }
}

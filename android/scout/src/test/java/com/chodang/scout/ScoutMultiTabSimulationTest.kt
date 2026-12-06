package com.chodang.scout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoutMultiTabSimulationTest {

    private fun buildZoneSnapshot(
        stage: String,
        tableNumbers: List<String>,
        zoneTabLabels: List<String> = listOf("1층", "2층", "3층")
    ): ScoutStageSnapshot {
        val nodes = mutableListOf<ScoutNode>()
        zoneTabLabels.forEachIndexed { idx, label ->
            val left = 180 + idx * 120
            nodes += ScoutNode(10, "Button", "z$idx", label, "", true, false, left, 100, left + 108, 150)
        }
        tableNumbers.forEachIndexed { idx, num ->
            val col = idx % 5
            val row = idx / 5
            val left = 180 + col * 190
            val top = 190 + row * 160
            nodes += ScoutNode(18, "ViewGroup", "", "", "", false, false, left, top, left + 170, top + 140)
            nodes += ScoutNode(19, "TextView", "", num, "", false, false, left + 50, top + 45, left + 120, top + 85)
        }
        return ScoutStageSnapshot(
            stage = stage,
            capturedAt = 1000L,
            packageName = "com.custom.pos",
            windowClass = "TableMapActivity",
            screenW = 1280,
            screenH = 800,
            nodes = nodes
        )
    }

    private fun buildOrderSnapshot(
        stage: String,
        catTabLabels: List<String>,
        menus: List<Pair<String, String>>,
        cols: Int,
        gridLeft: Int = 520,
        gridTop: Int = 210,
        cellW: Int = 140,
        cellH: Int = 86,
        gapX: Int = 5,
        gapY: Int = 4
    ): ScoutStageSnapshot {
        val nodes = mutableListOf<ScoutNode>()
        // 왼쪽/하단 포스 기능 버튼 (현금 + 카드 포함)
        nodes += ScoutNode(12, "Button", "f1", "전체선택", "", true, false, 20, 350, 110, 395)
        nodes += ScoutNode(12, "Button", "f2", "삭제", "", true, false, 115, 350, 200, 395)
        nodes += ScoutNode(12, "Button", "f3", "할인", "", true, false, 295, 350, 380, 395)
        nodes += ScoutNode(12, "Button", "p1", "현금", "", true, false, 20, 720, 140, 780)
        nodes += ScoutNode(12, "Button", "p2", "카드(간편결제)", "", true, false, 150, 720, 310, 780)
        nodes += ScoutNode(12, "Button", "f4", "주문", "", true, false, 900, 720, 1080, 780)
        // 왼쪽 정산 요약 라벨 ('원' 포함 오탐 방지 확인)
        nodes += ScoutNode(12, "TextView", "s1", "총매출액 0원", "", false, false, 20, 460, 220, 505)
        nodes += ScoutNode(12, "TextView", "s2", "받을금액 0원", "", false, false, 20, 550, 220, 595)

        // 상단 메뉴 대분류 탭 (깊이 24, 비클릭 가능)
        catTabLabels.forEachIndexed { idx, cat ->
            val left = gridLeft + idx * 115
            nodes += ScoutNode(24, "TextView", "cat$idx", cat, "", false, false, left, 105, left + 108, 165)
        }

        // 커스텀 MxN 음식 메뉴 타일 (깊이 24, clickable=false, 한 노드에 메뉴명 + 가격원)
        menus.forEachIndexed { idx, (name, price) ->
            val col = idx % cols
            val row = idx / cols
            val left = gridLeft + col * (cellW + gapX)
            val top = gridTop + row * (cellH + gapY)
            nodes += ScoutNode(
                depth = 24,
                cls = "TextView",
                viewId = "",
                text = "$name $price",
                desc = "",
                clickable = false,
                longClickable = false,
                left = left,
                top = top,
                right = left + cellW,
                bottom = top + cellH
            )
        }

        return ScoutStageSnapshot(
            stage = stage,
            capturedAt = 2000L,
            packageName = "com.custom.pos",
            windowClass = "OrderActivity",
            screenW = 1280,
            screenH = 800,
            nodes = nodes
        )
    }

    @Test
    fun simulatesThreeFloorsFiveMenuCategoriesAndFiveByFiveGrid() {
        val zones = listOf("1층", "2층", "3층")
        // 6번째 초과 탭("시즌")을 함께 배치해도 MAX_MENU_CATEGORY_TABS(5) 상한으로 안전하게 처리되는지 확인
        val visibleCatsWithExtra = listOf("세트메뉴", "단품메뉴", "기타", "음료", "주류", "시즌")

        val setMenus25 = (1..23).map { "특선세트$it" to "${12 + (it % 4)},000원" } +
            listOf("모주" to "0원", "세트할인" to "-3,000원")
        val singleMenus12 = (1..12).map { "정식단품$it" to "${9 + (it % 5)},000원" }
        val etcMenus5 = listOf("공기밥" to "1,000원", "면추가" to "2,000원", "만두사리" to "3,000원", "육수추가" to "1,000원", "포장용기" to "500원")
        val drinkMenus4 = listOf("콜라" to "2,000원", "사이다" to "2,000원", "식혜" to "3,000원", "생수" to "1,000원")
        val liquorMenus4 = listOf("소주" to "5,000원", "맥주" to "5,000원", "막걸리" to "5,000원", "청하" to "6,000원")

        val snapshots = linkedMapOf(
            "tables" to buildZoneSnapshot("tables", (1..10).map { "$it" }, zones),
            "tables:1층" to buildZoneSnapshot("tables:1층", (1..10).map { "$it" }, zones),
            "tables:2층" to buildZoneSnapshot("tables:2층", (201..208).map { "$it" }, zones),
            "tables:3층" to buildZoneSnapshot("tables:3층", (301..304).map { "$it" }, zones),
            "order" to buildOrderSnapshot("order", visibleCatsWithExtra, setMenus25, cols = 5),
            "order:세트메뉴" to buildOrderSnapshot("order:세트메뉴", visibleCatsWithExtra, setMenus25, cols = 5),
            "order:단품메뉴" to buildOrderSnapshot("order:단품메뉴", visibleCatsWithExtra, singleMenus12, cols = 5),
            "order:기타" to buildOrderSnapshot("order:기타", visibleCatsWithExtra, etcMenus5, cols = 5),
            "order:음료" to buildOrderSnapshot("order:음료", visibleCatsWithExtra, drinkMenus4, cols = 5),
            "order:주류" to buildOrderSnapshot("order:주류", visibleCatsWithExtra, liquorMenus4, cols = 5)
        )

        val report = ScoutAnalyzer.analyze(snapshots)

        assertEquals(ScoutGrade.GRADE_A, report.grade)
        // 3개 구역·층 및 층별 테이블 총합 22곳 확인
        assertEquals(listOf("1층", "2층", "3층"), report.zoneTabs.map { it.label })
        assertEquals(22, report.tableCount)
        assertEquals(10, report.tablesByZone["1층"]?.size)
        assertEquals(8, report.tablesByZone["2층"]?.size)
        assertEquals(4, report.tablesByZone["3층"]?.size)

        // 5개 메뉴 대분류 상한 및 분류별 총 50개 메뉴·가격 확인
        val expectedCats = listOf("세트메뉴", "단품메뉴", "기타", "음료", "주류")
        assertEquals(expectedCats, report.menuCategoryTabs.map { it.label })
        assertEquals(50, report.menuCount)
        assertEquals(expectedCats, report.menusByCategory.keys.toList())
        val firstSet = report.menusByCategory["세트메뉴"].orEmpty()
        assertEquals(25, firstSet.size)
        assertEquals("0원", firstSet.first { it.label == "모주" }.price)
        assertEquals("-3,000원", firstSet.first { it.label == "세트할인" }.price)

        // 5x5 격자 동적 추론 및 바운더리 확인
        val grid = report.menuGrid
        assertNotNull(grid)
        assertEquals(5, grid!!.cols)
        assertEquals(5, grid.rows)
        assertEquals(520, grid.left)
        assertEquals(210, grid.top)
        assertEquals(1240, grid.right)
        assertEquals(656, grid.bottom)

        // 노란색 주문·기능 버튼 안의 '현금', '카드(간편결제)'가 결제·영수증 버튼 2개로 집계되는지 확인
        assertEquals(2, report.paymentButtons.size)
        assertEquals(listOf("현금", "카드(간편결제)"), report.paymentButtons.map { it.label })

        // JSON 직렬화 필드 무결성 확인
        val json = report.toJson()
        assertEquals(3, json.getJSONObject("tablesByZone").length())
        assertEquals(5, json.getJSONObject("menusByCategory").length())
        assertEquals(5, json.getJSONObject("menuGrid").getInt("cols"))
        assertEquals(2, json.getJSONArray("paymentButtons").length())
        assertTrue(json.getJSONArray("menuHitboxes").getJSONObject(0).getString("price").endsWith("원"))
    }

    @Test
    fun simulatesCustomFourByThreeGridWithoutHardcoding() {
        val customMenus12 = (1..12).map { "맞춤메뉴$it" to "${8 + (it % 3)},000원" }
        val snapshots = mapOf(
            "tables" to buildZoneSnapshot("tables", (1..6).map { "$it" }, listOf("홀")),
            "order" to buildOrderSnapshot(
                stage = "order",
                catTabLabels = listOf("식사", "사이드"),
                menus = customMenus12,
                cols = 4,
                gridLeft = 480,
                gridTop = 240,
                cellW = 150,
                cellH = 100,
                gapX = 10,
                gapY = 10
            )
        )

        val report = ScoutAnalyzer.analyze(snapshots)
        assertEquals(ScoutGrade.GRADE_A, report.grade)
        assertEquals(12, report.menuCount)
        assertNotNull(report.menuGrid)
        assertEquals(4, report.menuGrid!!.cols)
        assertEquals(3, report.menuGrid!!.rows)
        assertEquals(480, report.menuGrid!!.left)
        assertEquals(240, report.menuGrid!!.top)
        assertEquals(1110, report.menuGrid!!.right)
        assertEquals(560, report.menuGrid!!.bottom)
    }
}

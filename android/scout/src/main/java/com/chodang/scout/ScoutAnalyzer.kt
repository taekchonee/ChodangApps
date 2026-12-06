package com.chodang.scout

import kotlin.math.abs

/**
 * 완전 백지 상태 선발대 분석기 (API 비용 0원 · 유료 본앱 로직 0줄).
 */
object ScoutAnalyzer {
    private val TABLE_NUM_RE = Regex("^(\\d{1,3}|[Tt]-?\\d{1,3}|[A-Za-z]?\\d{1,3}번?|테이블\\s*\\d{1,3}|홀\\s*\\d{1,3}|포장\\s*\\d{0,3})$")
    private val PRICE_RE = Regex("[\\d,]{3,}\\s*원?$")
    private val ACTION_KEYWORDS = listOf("주문", "결제", "카드", "현금", "취소", "닫기", "할인", "서비스", "확인", "저장", "선택", "이동", "합석")
    private val PAY_KEYWORDS = listOf("결제", "카드", "현금", "영수증", "출력", "미출력", "승인", "확인", "취소")

    fun analyze(snapshots: Map<String, ScoutStageSnapshot>): ScoutReport {
        if (snapshots.isEmpty()) {
            return ScoutReport(
                grade = ScoutGrade.NOT_SCANNED,
                summary = "아직 선발대 촬영을 하지 않았습니다. 포스 앱을 열고 1·2·3단계를 순서대로 찍어 주세요.",
                detectedPackage = "",
                capturedStages = emptyList(),
                screenW = 1280,
                screenH = 800,
                tableCount = 0,
                tableHitboxes = emptyList(),
                menuCount = 0,
                sampleMenus = emptyList(),
                menuHitboxes = emptyList(),
                actionButtons = emptyList(),
                paymentButtons = emptyList(),
                recommendedModules = emptyList(),
                warnings = emptyList()
            )
        }

        val tablesSnap = snapshots["tables"]
        val orderSnap = snapshots["order"]
        val paymentSnap = snapshots["payment"]
        val primary = tablesSnap ?: orderSnap ?: paymentSnap!!

        val tableHitboxes = tablesSnap?.let { extractTableHitboxes(it) } ?: emptyList()
        val (menuHitboxes, actionButtons) = orderSnap?.let { extractOrderElements(it) } ?: (emptyList<HitboxItem>() to emptyList())
        val paymentButtons = paymentSnap?.let { extractPaymentButtons(it) } ?: emptyList()

        val warnings = mutableListOf<String>()
        if (tablesSnap == null) warnings += "1단계(테이블 화면)가 아직 촬영되지 않았습니다."
        if (orderSnap == null) warnings += "2단계(메뉴·주문 화면)가 아직 촬영되지 않았습니다."
        if (paymentSnap == null) warnings += "3단계(결제·영수증 화면)는 선택 항목이며 미촬영 상태입니다."

        val tCnt = tableHitboxes.size
        val mCnt = menuHitboxes.size

        val (grade, summary, recs) = when {
            tCnt < 2 && mCnt < 2 -> {
                warnings += "포스 화면의 버튼·글자 정보가 읽히지 않는 구조(단일 그래픽 캔버스 등)입니다."
                Triple(
                    ScoutGrade.GRADE_C,
                    "이 포스기에서는 화면 구조를 읽을 수 없어 연동이 어렵습니다. 유료 결제를 진행하지 마세요.",
                    emptyList()
                )
            }
            tCnt >= 2 && mCnt >= 2 -> {
                Triple(
                    ScoutGrade.GRADE_A,
                    "테이블 ${tCnt}곳과 메뉴 버튼 ${mCnt}개, 기능 버튼 ${actionButtons.size}개가 모두 정상 인식되었습니다. 4대 모듈 모두 사용 가능합니다.",
                    listOf("serving", "kds", "voice", "tablet")
                )
            }
            tCnt >= 2 -> {
                if (orderSnap != null) warnings += "메뉴 버튼이 충분히 읽히지 않아 자동주문 입력은 제한될 수 있습니다."
                Triple(
                    ScoutGrade.GRADE_B,
                    "테이블 ${tCnt}곳은 정상 인식되었습니다. 서빙 매니저와 주방 KDS 우선 사용을 추천합니다.",
                    listOf("serving", "kds")
                )
            }
            else -> {
                warnings += "테이블 화면 인식이 부족해 서빙 오버레이 연동이 제한될 수 있습니다."
                Triple(
                    ScoutGrade.GRADE_B,
                    "메뉴 ${mCnt}개는 읽혔으나 테이블 배치 인식이 부족합니다. 1단계 테이블 화면을 다시 촬영해 주세요.",
                    listOf("voice", "tablet")
                )
            }
        }

        return ScoutReport(
            grade = grade,
            summary = summary,
            detectedPackage = primary.packageName,
            capturedStages = snapshots.keys.toList(),
            screenW = primary.screenW,
            screenH = primary.screenH,
            tableCount = tCnt,
            tableHitboxes = tableHitboxes,
            menuCount = mCnt,
            sampleMenus = menuHitboxes.map { it.label }.distinct().take(12),
            menuHitboxes = menuHitboxes,
            actionButtons = actionButtons,
            paymentButtons = paymentButtons,
            recommendedModules = recs,
            warnings = warnings
        )
    }

    private fun extractTableHitboxes(snap: ScoutStageSnapshot): List<HitboxItem> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()
        val clickableBoxes = snap.nodes.filter { n ->
            (n.clickable || n.longClickable) &&
                n.width >= 55 && n.height >= 45 &&
                n.area < (screenArea * 0.40).toLong() &&
                n.top < (snap.screenH * 0.90).toInt()
        }

        val candidates = clickableBoxes.mapNotNull { box ->
            val innerTexts = snap.nodes
                .filter { inner -> inner !== box && inner.primaryLabel.isNotBlank() && box.containsPoint(inner.centerX, inner.centerY) }
                .sortedBy { it.top }
                .map { it.primaryLabel }
            val self = box.primaryLabel
            val allLabels = if (self.isNotBlank()) listOf(self) + innerTexts else innerTexts
            val label = allLabels.firstOrNull { TABLE_NUM_RE.matches(it) }
                ?: allLabels.firstOrNull()?.takeIf { it.length <= 14 }
                ?: ""
            if (label.isBlank() || ACTION_KEYWORDS.any { label == it }) return@mapNotNull null
            HitboxItem(
                label = label,
                left = box.left,
                top = box.top,
                right = box.right,
                bottom = box.bottom,
                clickable = box.clickable,
                longClickable = box.longClickable,
                detail = allLabels.drop(1).take(3).joinToString(" · ")
            )
        }

        val byLabel = candidates.filter { TABLE_NUM_RE.matches(it.label) }
        val chosen = if (byLabel.size >= 2) byLabel else filterRepeatedSizeCluster(candidates)
        return deduplicateByBounds(chosen)
    }

    private fun extractOrderElements(snap: ScoutStageSnapshot): Pair<List<HitboxItem>, List<HitboxItem>> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()
        val clickables = snap.nodes.filter { n ->
            n.clickable && n.width >= 45 && n.height >= 36 && n.area < (screenArea * 0.25).toLong()
        }

        val actions = mutableListOf<HitboxItem>()
        val menus = mutableListOf<HitboxItem>()

        clickables.forEach { box ->
            val inner = snap.nodes
                .filter { it !== box && it.primaryLabel.isNotBlank() && box.containsPoint(it.centerX, it.centerY) }
                .map { it.primaryLabel }
            val rawLabel = (if (box.primaryLabel.isNotBlank()) box.primaryLabel else inner.joinToString(" ")).trim()
            if (rawLabel.isBlank() || rawLabel.length > 36) return@forEach

            val clean = rawLabel.replace(PRICE_RE, "").trim().ifBlank { rawLabel }
            val isAction = ACTION_KEYWORDS.any { kw -> clean == kw || (clean.length <= 8 && clean.contains(kw)) } ||
                clean.equals("X", ignoreCase = true) ||
                box.viewId.contains("close", ignoreCase = true)

            val item = HitboxItem(
                label = clean.take(18),
                left = box.left,
                top = box.top,
                right = box.right,
                bottom = box.bottom,
                clickable = box.clickable,
                longClickable = box.longClickable,
                detail = if (clean != rawLabel) rawLabel else box.viewId.substringAfterLast('/')
            )
            if (isAction) actions += item else menus += item
        }
        return deduplicateByBounds(menus) to deduplicateByBounds(actions)
    }

    private fun extractPaymentButtons(snap: ScoutStageSnapshot): List<HitboxItem> {
        val hits = snap.nodes.filter { n ->
            val lbl = n.primaryLabel
            lbl.isNotBlank() && lbl.length <= 24 && PAY_KEYWORDS.any { lbl.contains(it) }
        }.map { n ->
            HitboxItem(
                label = n.primaryLabel,
                left = n.left,
                top = n.top,
                right = n.right,
                bottom = n.bottom,
                clickable = n.clickable,
                longClickable = n.longClickable,
                detail = n.viewId.substringAfterLast('/')
            )
        }
        return deduplicateByBounds(hits)
    }

    private fun filterRepeatedSizeCluster(items: List<HitboxItem>): List<HitboxItem> {
        if (items.size < 2) return items
        return items.filter { a ->
            val aw = (a.right - a.left).coerceAtLeast(1)
            val ah = (a.bottom - a.top).coerceAtLeast(1)
            items.count { b ->
                val bw = (b.right - b.left).coerceAtLeast(1)
                val bh = (b.bottom - b.top).coerceAtLeast(1)
                abs(aw - bw) <= aw * 0.35 && abs(ah - bh) <= ah * 0.35
            } >= 2
        }
    }

    private fun deduplicateByBounds(items: List<HitboxItem>): List<HitboxItem> {
        val out = mutableListOf<HitboxItem>()
        items.forEach { item ->
            val key = "${item.left / 8},${item.top / 8},${item.right / 8},${item.bottom / 8}"
            if (out.none { "${it.left / 8},${it.top / 8},${it.right / 8},${it.bottom / 8}" == key }) {
                out += item
            }
        }
        return out
    }
}

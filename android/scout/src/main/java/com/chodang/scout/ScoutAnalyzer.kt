package com.chodang.scout

import kotlin.math.abs

/**
 * 완전 백지 상태 선발대 분석기 (API 비용 0원 · 특정 포스 프리셋 0줄).
 * - 테이블 타일: clickable 여부 무관하게 라벨+단독 컨테이너 기하 분석으로 추출
 * - 주문 화면: POS 기능 버튼(삭제·할인·카드·주문 등)과 실제 식당 음식 메뉴 타일(메뉴명+가격)을 엄격히 분리
 */
object ScoutAnalyzer {
    private val TABLE_NUM_RE = Regex("^([1-9]\\d{0,2}|[Tt]-?\\d{1,3}|[A-Za-z][1-9]\\d{0,2}번?|테이블\\s*[1-9]\\d{0,2}|홀\\s*[1-9]\\d{0,2}|포장\\s*\\d{0,3})$")
    private val INLINE_PRICE_RE = Regex("\\s*-?[0-9][0-9,]*\\s*원?$")
    private val PURE_PRICE_OR_NUM_RE = Regex("^-?[\\d,]+\\s*원?$")
    private val TABLE_HEADER_RE = Regex("^(테이블|포장)\\s*/\\s*\\d+$")

    private val ACTION_KEYWORDS = listOf(
        "주문", "결제", "카드", "간편결제", "현금", "취소", "닫기", "할인", "서비스",
        "확인", "저장", "선택", "전체선택", "이동", "합석", "영수증",
        "삭제", "금액변경", "수량변경", "변경", "포장", "중간계산서", "계산서",
        "더치페이", "보류", "인쇄", "재인쇄", "영수", "매장", "배달", "단가"
    )
    private val SYSTEM_CHROME_WORDS = setOf(
        "직전영수증", "상품등록", "메뉴OFF", "메뉴ON", "총매출", "매출", "분할", "이동",
        "그룹", "요약", "테이블", "마감", "설정", "남은 서빙 없음", "검색", "전체", "기본",
        "수량", "금액", "합계", "할인액", "받을금액", "받은금액", "메뉴명", "주문내역", "품명"
    )
    private val PAY_KEYWORDS = listOf("결제", "카드", "현금", "영수증", "출력", "미출력", "승인", "확인", "취소")

    fun analyze(snapshots: Map<String, ScoutStageSnapshot>): ScoutReport {
        if (snapshots.isEmpty()) {
            return ScoutReport(
                grade = ScoutGrade.NOT_SCANNED,
                summary = "아직 선발대 촬영을 하지 않았습니다. 포스 앱을 열고 진단을 시작해 주세요.",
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
        val zoneTabs = tablesSnap?.let { extractZoneTabs(it, tableHitboxes) } ?: emptyList()
        val (menuHitboxes, actionButtons) = orderSnap?.let { extractOrderElements(it) } ?: (emptyList<HitboxItem>() to emptyList())
        val paymentButtons = paymentSnap?.let { extractPaymentButtons(it) } ?: emptyList()

        val warnings = mutableListOf<String>()
        if (tablesSnap == null) warnings += "1단계(테이블 화면)가 아직 촬영되지 않았습니다."
        if (orderSnap == null) warnings += "2단계(메뉴·주문 화면)가 아직 촬영되지 않았습니다."
        if (paymentSnap == null) warnings += "3단계(결제·영수증 화면)는 선택 항목이며 미촬영 상태입니다."

        val tCnt = tableHitboxes.size
        val mCnt = menuHitboxes.size
        val aCnt = actionButtons.size

        val (grade, summary, recs) = when {
            tCnt < 2 && mCnt < 2 && aCnt < 2 -> {
                warnings += "포스 화면의 테이블·메뉴 글자가 읽히지 않는 구조(단일 그래픽 캔버스 등)입니다."
                Triple(
                    ScoutGrade.GRADE_C,
                    "이 포스기에서는 화면 구조를 읽을 수 없어 연동이 어렵습니다. 유료 결제를 진행하지 마세요.",
                    emptyList()
                )
            }
            tCnt >= 2 && mCnt >= 2 -> {
                Triple(
                    ScoutGrade.GRADE_A,
                    "테이블 ${tCnt}곳과 식당 메뉴 ${mCnt}개, 주문·기능 버튼 ${aCnt}개가 모두 정상 인식되었습니다. 4대 모듈 모두 사용 가능합니다.",
                    listOf("serving", "kds", "voice", "tablet")
                )
            }
            tCnt >= 2 -> {
                if (orderSnap != null) {
                    warnings += if (aCnt >= 2) {
                        "주문 기능 버튼(${aCnt}개)은 읽혔으나 음식 메뉴 타일은 이미지/커스텀 방식일 수 있습니다. 서빙·KDS·결제 연동은 가능합니다."
                    } else {
                        "메뉴 화면이 충분히 읽히지 않아 음성·태블릿 자동입력은 제한될 수 있습니다."
                    }
                }
                Triple(
                    ScoutGrade.GRADE_B,
                    "테이블 ${tCnt}곳과 주문 기능 버튼 ${aCnt}개가 확인되었습니다. 서빙 매니저와 주방 KDS 사용을 추천합니다.",
                    listOf("serving", "kds")
                )
            }
            else -> {
                warnings += "테이블 화면 인식이 부족해 서빙 오버레이 연동이 제한될 수 있습니다."
                Triple(
                    ScoutGrade.GRADE_B,
                    "메뉴 ${mCnt}개는 읽혔으나 테이블 배치 인식이 부족합니다. 1단계 테이블 화면을 다시 확인해 주세요.",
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
            zoneTabs = zoneTabs,
            menuCount = mCnt,
            sampleMenus = menuHitboxes.map { it.label }.distinct().take(16),
            menuHitboxes = menuHitboxes,
            actionButtons = actionButtons,
            paymentButtons = paymentButtons,
            recommendedModules = recs,
            warnings = warnings
        )
    }

    fun extractTableHitboxes(snap: ScoutStageSnapshot): List<HitboxItem> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()

        val labelAnchors = snap.nodes.filter { n ->
            val lbl = n.primaryLabel
            lbl.isNotBlank() &&
                lbl !in SYSTEM_CHROME_WORDS &&
                TABLE_NUM_RE.matches(lbl) &&
                n.top >= (snap.screenH * 0.08).toInt() &&
                n.area > 0L
        }

        if (labelAnchors.isNotEmpty()) {
            val containers = snap.nodes.filter { c ->
                c.width >= 60 && c.height >= 45 && c.area < (screenArea * 0.35).toLong()
            }

            val hitboxes = labelAnchors.mapNotNull { anchor ->
                val exclusiveContainers = containers.filter { box ->
                    box.containsPoint(anchor.centerX, anchor.centerY) &&
                        labelAnchors.count { other -> box.containsPoint(other.centerX, other.centerY) } == 1
                }
                val tile = exclusiveContainers.maxByOrNull { it.area } ?: anchor
                if (tile.width < 55 || tile.height < 45) return@mapNotNull null

                val innerDetails = snap.nodes
                    .filter { n ->
                        n !== tile && n !== anchor &&
                            n.primaryLabel.isNotBlank() &&
                            n.primaryLabel != anchor.primaryLabel &&
                            tile.containsPoint(n.centerX, n.centerY)
                    }
                    .map { it.primaryLabel }
                    .distinct()
                    .take(3)

                HitboxItem(
                    label = anchor.primaryLabel,
                    left = tile.left,
                    top = tile.top,
                    right = tile.right,
                    bottom = tile.bottom,
                    clickable = tile.clickable,
                    longClickable = tile.longClickable,
                    detail = innerDetails.joinToString(" · ")
                )
            }
            val deduped = deduplicateByBounds(hitboxes)
            if (deduped.size >= 2) return deduped
        }

        val gridCandidates = snap.nodes.filter { n ->
            (n.clickable || n.longClickable) &&
                n.width >= 65 && n.height >= 55 &&
                n.area < (screenArea * 0.35).toLong() &&
                n.top >= (snap.screenH * 0.12).toInt() &&
                n.left >= (snap.screenW * 0.12).toInt() &&
                n.primaryLabel !in SYSTEM_CHROME_WORDS
        }.map { n ->
            HitboxItem(n.primaryLabel, n.left, n.top, n.right, n.bottom, n.clickable, n.longClickable)
        }
        return deduplicateByBounds(filterRepeatedSizeCluster(gridCandidates))
    }

    /**
     * 테이블 그리드 바로 위 가로 띠에서 '구역·층 탭'(예: 테이블, 1층, 2층, 홀, 룸 등)을 추출합니다.
     */
    fun extractZoneTabs(snap: ScoutStageSnapshot, tableHitboxes: List<HitboxItem>): List<HitboxItem> {
        val zoneWordRe = Regex("(테이블|홀|룸|테라스|야외|본관|별관|단체|창가|\\d+층|\\d+관)")
        val toolbarSkip = setOf("직전영수증", "상품등록", "메뉴OFF", "메뉴ON", "총매출", "매출", "닫기", "X", "검색", "설정", "마감", "남은 서빙 없음")
        val minY = (snap.screenH * 0.07).toInt()
        val maxY = if (tableHitboxes.isNotEmpty()) (tableHitboxes.minOf { it.top } + 16) else (snap.screenH * 0.30).toInt()

        val candidates = snap.nodes.filter { n ->
            val lbl = n.primaryLabel
            lbl.isNotBlank() &&
                lbl.length <= 12 &&
                lbl !in toolbarSkip &&
                !TABLE_NUM_RE.matches(lbl) &&
                n.top in minY..maxY &&
                n.width in 45..280 &&
                n.height in 24..115 &&
                (zoneWordRe.containsMatchIn(lbl) || n.clickable)
        }
        if (candidates.isEmpty()) return emptyList()

        // 구역/층 키워드가 있는 탭이 위치한 가로줄을 우선 선택해 우측으로 확장된 탭까지 함께 포착
        val anchor = candidates.firstOrNull { zoneWordRe.containsMatchIn(it.primaryLabel) } ?: candidates.first()
        val rowTabs = candidates
            .filter { abs(it.centerY - anchor.centerY) <= 32 }
            .sortedBy { it.left }
            .map { n ->
                HitboxItem(
                    label = n.primaryLabel,
                    left = n.left,
                    top = n.top,
                    right = n.right,
                    bottom = n.bottom,
                    clickable = n.clickable,
                    longClickable = n.longClickable,
                    detail = "zone"
                )
            }
        return deduplicateByBounds(rowTabs)
    }

    /**
     * 주문/메뉴 화면 분석:
     * 1) 포스 주문·기능 버튼(삭제, 할인, 카드, 주문 등)은 전부 actionButtons로 모음
     * 2) 실제 식당 메뉴(메뉴명 + 가격 패턴, 또는 반복 격자 음식 타일)만 menuHitboxes로 분리
     */
    fun extractOrderElements(snap: ScoutStageSnapshot): Pair<List<HitboxItem>, List<HitboxItem>> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()
        val actions = mutableListOf<HitboxItem>()
        val menus = mutableListOf<HitboxItem>()

        // 1) 포스 기능/주문 버튼 & 인라인 가격이 붙은 클릭 버튼 처리
        val buttonNodes = snap.nodes.filter { n ->
            n.clickable && n.width >= 45 && n.height >= 34 && n.area < (screenArea * 0.25).toLong()
        }
        buttonNodes.forEach { box ->
            val inner = snap.nodes
                .filter { it !== box && it.primaryLabel.isNotBlank() && box.containsPoint(it.centerX, it.centerY) }
                .map { it.primaryLabel }
            val rawLabel = (if (box.primaryLabel.isNotBlank()) box.primaryLabel else inner.joinToString(" ")).trim()
            if (rawLabel.isBlank() || rawLabel.length > 36) return@forEach

            val compact = rawLabel.replace(" ", "")
            if (TABLE_HEADER_RE.matches(rawLabel) || rawLabel in SYSTEM_CHROME_WORDS) {
                if (TABLE_HEADER_RE.matches(rawLabel)) {
                    actions += HitboxItem(rawLabel.take(18), box.left, box.top, box.right, box.bottom, box.clickable, box.longClickable, "header")
                }
                return@forEach
            }

            if (isActionControl(rawLabel, compact, box.viewId)) {
                actions += HitboxItem(rawLabel.take(18), box.left, box.top, box.right, box.bottom, box.clickable, box.longClickable, box.viewId.substringAfterLast('/'))
                return@forEach
            }

            val hasPrice = INLINE_PRICE_RE.containsMatchIn(rawLabel) || inner.any { PURE_PRICE_OR_NUM_RE.matches(it) }
            val cleanName = stripPrice(rawLabel)
            if (hasPrice && cleanName.isNotBlank() && !isActionControl(cleanName, cleanName.replace(" ", ""), box.viewId)) {
                menus += HitboxItem(cleanName.take(18), box.left, box.top, box.right, box.bottom, box.clickable, box.longClickable, rawLabel)
            } else {
                // 가격이 없는 일반 클릭 버튼은 메뉴가 아니라 POS 제어/카테고리/기능 버튼으로 분류
                actions += HitboxItem(rawLabel.take(18), box.left, box.top, box.right, box.bottom, box.clickable, box.longClickable, box.viewId.substringAfterLast('/'))
            }
        }

        // 2) clickable=false 인 커스텀 음식 메뉴 타일(메뉴명 TextView + 가격 TextView를 감싼 단독 타일) 탐색
        val priceAnchors = snap.nodes.filter { n ->
            n.primaryLabel.isNotBlank() &&
                PURE_PRICE_OR_NUM_RE.matches(n.primaryLabel) &&
                n.primaryLabel.filter { it.isDigit() }.length >= 3 &&
                n.top >= (snap.screenH * 0.08).toInt() &&
                n.top < (snap.screenH * 0.88).toInt()
        }
        val tileContainers = snap.nodes.filter { c ->
            c.width in 55..(snap.screenW / 2) &&
                c.height in 40..(snap.screenH / 2) &&
                c.area < (screenArea * 0.22).toLong()
        }
        priceAnchors.forEach { pNode ->
            val exclusiveTiles = tileContainers.filter { box ->
                box.containsPoint(pNode.centerX, pNode.centerY) &&
                    priceAnchors.count { other -> box.containsPoint(other.centerX, other.centerY) } == 1
            }
            val tile = exclusiveTiles.maxByOrNull { it.area } ?: return@forEach
            val innerTexts = snap.nodes
                .filter { n ->
                    n !== tile && n !== pNode &&
                        n.primaryLabel.isNotBlank() &&
                        !PURE_PRICE_OR_NUM_RE.matches(n.primaryLabel) &&
                        tile.containsPoint(n.centerX, n.centerY)
                }
                .sortedBy { it.top }
                .map { stripPrice(it.primaryLabel) }
                .filter { it.isNotBlank() && it !in SYSTEM_CHROME_WORDS && !isActionControl(it, it.replace(" ", ""), tile.viewId) }
                .distinct()

            val menuName = innerTexts.firstOrNull() ?: return@forEach
            menus += HitboxItem(
                label = menuName.take(18),
                left = tile.left,
                top = tile.top,
                right = tile.right,
                bottom = tile.bottom,
                clickable = tile.clickable,
                longClickable = tile.longClickable,
                detail = pNode.primaryLabel
            )
        }

        return deduplicateByBounds(menus) to deduplicateByBounds(actions)
    }

    private fun isActionControl(rawLabel: String, compact: String, viewId: String): Boolean {
        if (rawLabel.equals("X", ignoreCase = true) || viewId.contains("close", ignoreCase = true)) return true
        if (rawLabel in SYSTEM_CHROME_WORDS) return true
        return ACTION_KEYWORDS.any { kw ->
            compact == kw ||
                (compact.length <= 10 && compact.contains(kw)) ||
                compact.startsWith(kw)
        }
    }

    private fun stripPrice(raw: String): String =
        raw.replace(INLINE_PRICE_RE, "").trim()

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

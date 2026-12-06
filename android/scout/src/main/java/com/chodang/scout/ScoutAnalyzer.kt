package com.chodang.scout

import kotlin.math.abs

/**
 * 완전 백지 상태 선발대 분석기 (API 비용 0원 · 특정 포스 프리셋 0줄).
 * - 테이블 타일: clickable 여부 무관하게 라벨+단독 컨테이너 기하 분석으로 추출
 * - 주문 화면: POS 기능 버튼(삭제·할인·카드·주문 등)과 실제 식당 음식 메뉴 타일(메뉴명+가격)을 엄격히 분리
 */
object ScoutAnalyzer {
    private val TABLE_NUM_RE = Regex("^([1-9]\\d{0,2}|[Tt]-?\\d{1,3}|[A-Za-z][1-9]\\d{0,2}번?|테이블\\s*[1-9]\\d{0,2}|홀\\s*[1-9]\\d{0,2}|포장\\s*\\d{0,3})$")
    private val INLINE_WON_PRICE_RE = Regex("\\s*-?[0-9][0-9,]*\\s*원$")
    private val INLINE_PRICE_RE = Regex("\\s*(-?[0-9][0-9,]*\\s*원|-?[0-9]{1,3}(,[0-9]{3})+)$")
    private val PURE_PRICE_OR_NUM_RE = Regex("^-?[\\d,]+\\s*원?$")
    private val TABLE_HEADER_RE = Regex("^(테이블|포장)\\s*/\\s*\\d+$")

    private val ACTION_KEYWORDS = listOf(
        "주문", "결제", "카드", "간편결제", "현금", "취소", "닫기", "할인", "서비스",
        "확인", "저장", "선택", "전체선택", "이동", "합석", "영수증",
        "삭제", "금액변경", "수량변경", "변경", "포장", "중간계산서", "계산서",
        "더치페이", "보류", "인쇄", "재인쇄", "영수", "매장", "배달", "단가"
    )
    private val SUMMARY_WORDS = setOf(
        "총수량", "총매출액", "총매출", "할인총액", "보증금", "받을금액", "받은금액",
        "거스름돈", "결제금액", "합계금액", "과세", "부가세", "면세", "합계",
        "할인액", "할인금액", "금액", "수량", "상품명", "메뉴명", "주문내역", "품명"
    )
    private val SYSTEM_CHROME_WORDS = setOf(
        "직전영수증", "상품등록", "메뉴OFF", "메뉴ON", "총매출", "매출", "분할", "이동",
        "그룹", "요약", "테이블", "마감", "설정", "남은 서빙 없음", "검색", "전체", "기본",
        "대기표", "상세내역출력", "수량", "금액", "합계", "할인액", "할인금액",
        "받을금액", "받은금액", "총수량", "총매출액", "할인총액", "보증금", "거스름돈",
        "메뉴명", "주문내역", "품명", "상품명"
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
        val (menuHitboxes, rawActionButtons) = orderSnap?.let { extractOrderElements(it) } ?: (emptyList<HitboxItem>() to emptyList())
        val menuCategoryTabs = orderSnap?.let { extractMenuCategoryTabs(it, menuHitboxes) } ?: emptyList()
        val actionButtons = rawActionButtons.filterNot { act ->
            menuCategoryTabs.any { cat ->
                abs(act.left - cat.left) <= 12 && abs(act.top - cat.top) <= 12
            }
        }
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
                val catPart = if (menuCategoryTabs.isNotEmpty()) ", 메뉴 대분류 ${menuCategoryTabs.size}개" else ""
                Triple(
                    ScoutGrade.GRADE_A,
                    "테이블 ${tCnt}곳${catPart}와 식당 메뉴 ${mCnt}개, 주문·기능 버튼 ${aCnt}개가 모두 정상 인식되었습니다. 4대 모듈 모두 사용 가능합니다.",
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
            menuCategoryTabs = menuCategoryTabs,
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
     * 1) clickable=true/false 무관하게 메뉴명+가격('...원')을 포함한 음식 타일은 menuHitboxes로 추출
     * 2) 정산 요약 라벨(받을금액 0원, 총매출액 0원 등)은 제외하고 포스 기능 버튼만 actionButtons로 분리
     */
    fun extractOrderElements(snap: ScoutStageSnapshot): Pair<List<HitboxItem>, List<HitboxItem>> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()
        val actions = mutableListOf<HitboxItem>()
        val menus = mutableListOf<HitboxItem>()

        // 1) 단일 노드에 "메뉴명 가격원"이 함께 적힌 음식 메뉴 타일 (clickable=false 포함)
        snap.nodes.forEach { n ->
            val raw = n.primaryLabel
            if (raw.isBlank() || raw.length > 36) return@forEach
            if (n.width < 48 || n.height < 36 || n.area >= (screenArea * 0.20).toLong()) return@forEach
            if (n.top < (snap.screenH * 0.12).toInt() || n.top >= (snap.screenH * 0.87).toInt()) return@forEach

            val hasWonPrice = INLINE_WON_PRICE_RE.containsMatchIn(raw)
            val hasMultiDigitPrice = n.clickable && INLINE_PRICE_RE.containsMatchIn(raw)
            if (!hasWonPrice && !hasMultiDigitPrice) return@forEach

            val cleanName = stripPrice(raw)
            val compact = cleanName.replace(" ", "")
            if (cleanName.isBlank()) return@forEach
            if (TABLE_HEADER_RE.matches(cleanName)) return@forEach
            if (cleanName in SUMMARY_WORDS || compact in SUMMARY_WORDS) return@forEach
            if (cleanName in SYSTEM_CHROME_WORDS || cleanName in ACTION_KEYWORDS || compact in ACTION_KEYWORDS) return@forEach

            menus += HitboxItem(
                label = cleanName.take(18),
                left = n.left,
                top = n.top,
                right = n.right,
                bottom = n.bottom,
                clickable = n.clickable,
                longClickable = n.longClickable,
                detail = raw
            )
        }

        // 2) clickable=false 포함 커스텀 음식 메뉴 타일(메뉴명 TextView + 가격 TextView를 감싼 단독 타일) 탐색
        val priceAnchors = snap.nodes.filter { n ->
            n.primaryLabel.isNotBlank() &&
                PURE_PRICE_OR_NUM_RE.matches(n.primaryLabel) &&
                n.primaryLabel.filter { it.isDigit() }.length >= 3 &&
                n.top >= (snap.screenH * 0.12).toInt() &&
                n.top < (snap.screenH * 0.87).toInt()
        }
        val tileContainers = snap.nodes.filter { c ->
            c.width in 55..(snap.screenW / 2) &&
                c.height in 40..(snap.screenH / 2) &&
                c.area < (screenArea * 0.20).toLong() &&
                c.top >= (snap.screenH * 0.12).toInt() &&
                c.top < (snap.screenH * 0.87).toInt()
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
                .filter {
                    val c = it.replace(" ", "")
                    it.isNotBlank() && it !in SUMMARY_WORDS && c !in SUMMARY_WORDS &&
                        it !in SYSTEM_CHROME_WORDS && it !in ACTION_KEYWORDS && c !in ACTION_KEYWORDS
                }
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

        // 같은 메뉴 타일이 컨테이너/자식으로 중복 들어온 경우 하나로 병합
        val dedupedMenus = deduplicateMenuTiles(deduplicateByBounds(menus))

        // 3) 포스 주문·기능 버튼 분리 (이미 음식 메뉴 타일로 잡힌 박스는 제외)
        val buttonNodes = snap.nodes.filter { n ->
            n.clickable && n.width >= 45 && n.height >= 34 && n.area < (screenArea * 0.25).toLong()
        }
        buttonNodes.forEach { box ->
            val inner = snap.nodes
                .filter { it !== box && it.primaryLabel.isNotBlank() && box.containsPoint(it.centerX, it.centerY) }
                .map { it.primaryLabel }
            val rawLabel = (if (box.primaryLabel.isNotBlank()) box.primaryLabel else inner.joinToString(" ")).trim()
            if (rawLabel.isBlank() || rawLabel.length > 36) return@forEach

            val overlapsMenu = dedupedMenus.any { m ->
                val cx = (m.left + m.right) / 2
                val cy = (m.top + m.bottom) / 2
                cx in box.left..box.right && cy in box.top..box.bottom
            }
            if (overlapsMenu) return@forEach

            val compact = rawLabel.replace(" ", "")
            if (TABLE_HEADER_RE.matches(rawLabel)) {
                actions += HitboxItem(rawLabel.take(18), box.left, box.top, box.right, box.bottom, box.clickable, box.longClickable, "header")
                return@forEach
            }
            if (rawLabel in SYSTEM_CHROME_WORDS || rawLabel in SUMMARY_WORDS) return@forEach

            actions += HitboxItem(rawLabel.take(18), box.left, box.top, box.right, box.bottom, box.clickable, box.longClickable, box.viewId.substringAfterLast('/'))
        }

        return dedupedMenus to deduplicateByBounds(actions)
    }

    /**
     * 메뉴판 상단의 대분류 탭([메뉴], [기타], 식사/주류 등)을 추출한다.
     */
    fun extractMenuCategoryTabs(snap: ScoutStageSnapshot, menuHitboxes: List<HitboxItem>): List<HitboxItem> {
        val toolbarSkip = setOf(
            "직전영수증", "상품등록", "메뉴OFF", "메뉴ON", "총매출", "총매출액", "매출",
            "대기표", "상세내역출력", "닫기", "X", "검색", "설정", "마감",
            "상품명", "수량", "금액", "할인금액", "받을금액", "받은금액"
        )
        val minY = (snap.screenH * 0.11).toInt()
        val maxY = if (menuHitboxes.isNotEmpty()) {
            (menuHitboxes.minOf { it.top } + 10).coerceAtLeast(minY + 40)
        } else {
            (snap.screenH * 0.28).toInt()
        }
        val minLeft = if (menuHitboxes.isNotEmpty()) {
            (menuHitboxes.minOf { it.left } - 45).coerceAtLeast(0)
        } else {
            (snap.screenW * 0.35).toInt()
        }

        val candidates = snap.nodes.filter { n ->
            val lbl = n.primaryLabel
            lbl.isNotBlank() &&
                lbl.length in 1..12 &&
                lbl.any { it.isLetterOrDigit() } &&
                lbl !in toolbarSkip &&
                lbl !in SUMMARY_WORDS &&
                lbl !in ACTION_KEYWORDS &&
                !TABLE_HEADER_RE.matches(lbl) &&
                !INLINE_PRICE_RE.containsMatchIn(lbl) &&
                !PURE_PRICE_OR_NUM_RE.matches(lbl) &&
                n.left >= minLeft &&
                n.top in minY..maxY &&
                n.bottom <= maxY + 12 &&
                n.width in 45..280 &&
                n.height in 26..120
        }
        if (candidates.isEmpty()) return emptyList()

        // 가장 많은 탭이 나란히 놓인 가로줄(단, 메뉴 그리드에 가까운 줄)을 선택
        val anchor = candidates.maxByOrNull { c ->
            candidates.count { other -> abs(other.centerY - c.centerY) <= 32 } * 1000 + c.centerY
        } ?: candidates.first()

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
                    detail = "category"
                )
            }
        return deduplicateByBounds(rowTabs)
    }

    private fun deduplicateMenuTiles(items: List<HitboxItem>): List<HitboxItem> {
        val out = mutableListOf<HitboxItem>()
        items.forEach { item ->
            val cx = (item.left + item.right) / 2
            val cy = (item.top + item.bottom) / 2
            val existing = out.firstOrNull { o ->
                o.label == item.label && cx in o.left..o.right && cy in o.top..o.bottom
            }
            if (existing == null) {
                out += item
            }
        }
        return out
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

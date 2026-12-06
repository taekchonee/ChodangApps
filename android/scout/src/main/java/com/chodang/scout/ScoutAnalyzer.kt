package com.chodang.scout

import kotlin.math.abs

/**
 * 완전 백지 상태 선발대 분석기 (API 비용 0원 · 특정 포스 프리셋 0줄).
 * clickable=false 인 커스텀 터치 포스 타일도 라벨+단독 컨테이너 기하 분석으로 정확히 찾아냅니다.
 */
object ScoutAnalyzer {
    // 1..999 번호 또는 T1/A1/홀1/테이블1/포장0.. (단독 "0" 수량 카운터 제외)
    private val TABLE_NUM_RE = Regex("^([1-9]\\d{0,2}|[Tt]-?\\d{1,3}|[A-Za-z][1-9]\\d{0,2}번?|테이블\\s*[1-9]\\d{0,2}|홀\\s*[1-9]\\d{0,2}|포장\\s*\\d{0,3})$")
    private val PRICE_RE = Regex("[\\d,]{3,}\\s*원?$")
    private val ACTION_KEYWORDS = listOf("주문", "결제", "카드", "현금", "취소", "닫기", "할인", "서비스", "확인", "저장", "선택", "이동", "합석", "영수증")
    private val SYSTEM_CHROME_WORDS = setOf(
        "직전영수증", "상품등록", "메뉴OFF", "메뉴ON", "총매출", "매출", "분할", "이동",
        "그룹", "요약", "테이블", "마감", "설정", "남은 서빙 없음", "검색", "전체", "기본"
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
                    "테이블 ${tCnt}곳과 메뉴 버튼 ${mCnt}개, 기능 버튼 ${actionButtons.size}개가 모두 정상 인식되었습니다. 4대 모듈 모두 사용 가능합니다.",
                    listOf("serving", "kds", "voice", "tablet")
                )
            }
            tCnt >= 2 -> {
                if (orderSnap != null) warnings += "메뉴 화면이 충분히 읽히지 않아 음성·태블릿 자동입력은 제한될 수 있습니다."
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
            menuCount = mCnt,
            sampleMenus = menuHitboxes.map { it.label }.distinct().take(12),
            menuHitboxes = menuHitboxes,
            actionButtons = actionButtons,
            paymentButtons = paymentButtons,
            recommendedModules = recs,
            warnings = warnings
        )
    }

    /**
     * 테이블 라벨(1..16, 포장0 등)을 앵커로 잡고, 해당 라벨 1개만 단독으로 감싸는
     * 가장 알맞은 포스 타일 컨테이너(clickable 여부 무관)를 실제 히트박스로 매핑합니다.
     */
    fun extractTableHitboxes(snap: ScoutStageSnapshot): List<HitboxItem> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()

        // 1) 화면 내 모든 유효 테이블 번호 라벨 찾기 (상단 툴바 영역 y < 8% 제외)
        val labelAnchors = snap.nodes.filter { n ->
            val lbl = n.primaryLabel
            lbl.isNotBlank() &&
                lbl !in SYSTEM_CHROME_WORDS &&
                TABLE_NUM_RE.matches(lbl) &&
                n.top >= (snap.screenH * 0.08).toInt() &&
                n.area > 0L
        }

        if (labelAnchors.isNotEmpty()) {
            // 2) 타일 컨테이너 후보 (60x45 이상 ~ 화면 35% 미만)
            val containers = snap.nodes.filter { c ->
                c.width >= 60 && c.height >= 45 && c.area < (screenArea * 0.35).toLong()
            }

            val hitboxes = labelAnchors.mapNotNull { anchor ->
                // 이 라벨만 단독으로 포함하고 다른 테이블 라벨은 포함하지 않는 컨테이너들
                val exclusiveContainers = containers.filter { box ->
                    box.containsPoint(anchor.centerX, anchor.centerY) &&
                        labelAnchors.count { other -> box.containsPoint(other.centerX, other.centerY) } == 1
                }
                // 단독 컨테이너 중 가장 큰 직사각형 = 실제 눈에 보이는 테이블 카드!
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

        // 라벨 앵커가 부족하면 반복 격자 크기 클러스터 폴백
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

    private fun extractOrderElements(snap: ScoutStageSnapshot): Pair<List<HitboxItem>, List<HitboxItem>> {
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()
        // clickable 버튼 + 가격('원')이 들어있는 커스텀 타일 모두 수집
        val candidates = snap.nodes.filter { n ->
            n.width >= 48 && n.height >= 36 &&
                n.area < (screenArea * 0.25).toLong() &&
                n.top >= (snap.screenH * 0.08).toInt() &&
                (n.clickable || PRICE_RE.containsMatchIn(n.primaryLabel))
        }

        val actions = mutableListOf<HitboxItem>()
        val menus = mutableListOf<HitboxItem>()

        candidates.forEach { box ->
            val inner = snap.nodes
                .filter { it !== box && it.primaryLabel.isNotBlank() && box.containsPoint(it.centerX, it.centerY) }
                .map { it.primaryLabel }
            val rawLabel = (if (box.primaryLabel.isNotBlank()) box.primaryLabel else inner.joinToString(" ")).trim()
            if (rawLabel.isBlank() || rawLabel.length > 36) return@forEach

            val clean = rawLabel.replace(PRICE_RE, "").trim().ifBlank { rawLabel }
            if (clean in SYSTEM_CHROME_WORDS) return@forEach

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

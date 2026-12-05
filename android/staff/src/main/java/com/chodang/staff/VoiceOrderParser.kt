package com.chodang.staff

import org.json.JSONArray
import org.json.JSONObject

/**
 * 한국어 자연어 음성 파서 (로컬 규칙 기반 · 좌→우 문맥 스캐너).
 * 1) 서버(홀) 음성 주문:
 *    - 풀네임/중간축약/한글자축약/띄어쓰기 유무/추가·더 표현 모두 인식:
 *      "3번 테이블 초 셋" / "초당셋" / "초당순두부셋" / "초당 세개"
 *      "5번 테이블에 초당 두개더" / "5번 테이블에 초당하나추가"
 *      "3번 테이블에 짬뽕하나 초당둘 제육하나 세트할인 하나"
 *    -> 축약 복창: "3번, 짬뽕 1, 초당 2, 제육 1, 세트할인 1"
 * 2) 주방(직원/사장) 음성 조리완료:
 *    - 전체 완료: "3번 테이블 다 나갔어" / "3번 완료"
 *    - 일부 제외 완료: "3번 테이블 손두부김치만 빼고 다 나갔어"
 *    - 특정 메뉴만 완료: "3번 제육만 나갔어"
 */
object VoiceOrderParser {

    data class OrderItem(val name: String, val qty: Int)

    data class ParsedOrder(
        val table: String,
        val items: List<OrderItem>,
        val raw: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("table", table)
            .put("raw", raw)
            .put("items", JSONArray().apply {
                items.forEach { put(JSONObject().put("name", it.name).put("qty", it.qty)) }
            })

        fun spokenTable(): String = formatTable(table, short = false)
        fun shortTable(): String = formatTable(table, short = true)

        /** 이어폰 음성 복창용 축약 문장 (예: "3번, 짬뽕 1, 초당 2, 제육 1, 세트할인 1") */
        fun spokenSummary(): String {
            val itemText = items.joinToString(", ") { "${shortMenuName(it.name)} ${it.qty}" }
            return "${shortTable()}, $itemText"
        }

        fun shortSummary(): String {
            val itemText = items.joinToString(" · ") { "${shortMenuName(it.name)} ${it.qty}" }
            return "${shortTable()} — $itemText"
        }
    }

    /** 주방 조리완료 명령: mode = "all" | "exclude" | "only" */
    data class ParsedCook(
        val table: String,
        val mode: String,
        val menus: List<String>,
        val raw: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("table", table)
            .put("mode", mode)
            .put("raw", raw)
            .put("menus", JSONArray().apply { menus.forEach { put(it) } })

        fun spokenTable(): String = formatTable(table, short = false)
        fun shortTable(): String = formatTable(table, short = true)

        /** 이어폰 음성 복창용 축약 문장 */
        fun spokenSummary(): String = when (mode) {
            "exclude" -> "${shortTable()}, ${menus.joinToString(", ") { shortMenuName(it) }} 빼고 완료"
            "only" -> "${shortTable()}, ${menus.joinToString(", ") { shortMenuName(it) }}만 완료"
            else -> "${shortTable()}, 전체 완료"
        }

        fun shortSummary(): String = spokenSummary()
    }

    /** 계산 명령: 포스에서 그 테이블을 누르고 '카드(간편결제)' 버튼까지 누른다 */
    data class ParsedCheckout(val table: String, val raw: String) {
        fun toJson(): JSONObject = JSONObject().put("table", table).put("raw", raw)
        fun spokenTable(): String = formatTable(table, short = false)
        fun shortTable(): String = formatTable(table, short = true)
        fun spokenSummary(): String = "${formatTable(table, short = true)} 계산"
        fun shortSummary(): String = spokenSummary()
    }

    sealed class ParseResult {
        data class Ok(val order: ParsedOrder) : ParseResult()
        data class Error(val message: String) : ParseResult()
    }

    sealed class VoiceCommand {
        data class Order(val order: ParsedOrder) : VoiceCommand()
        data class Cook(val cook: ParsedCook) : VoiceCommand()
        data class Checkout(val checkout: ParsedCheckout) : VoiceCommand()
        data class Error(val message: String, val fatal: Boolean = false) : VoiceCommand()
    }

    private data class MenuAlias(val canonical: String, val shortLabel: String, val aliases: List<String>)
    private data class BundleSpec(val aliases: List<String>, val items: List<OrderItem>)

    /** 묶음(세트) 축약어: 하나의 세트 발화를 개별 포스 메뉴 + 세트할인으로 자동 전개 */
    private val BUNDLE_CATALOG = listOf(
        BundleSpec(
            aliases = listOf(
                "초당순두부세트", "초당순두부셋트",
                "1번세트", "1번셋트", "1번세투",
                "일번세트", "일번셋트", "일번세투",
                "세트1번", "셋트1번", "세투1번",
                "세트일번", "셋트일번",
                "초당세트", "초당셋트", "초당세투",
                "순두부세트", "순두부셋트",
                "초세트", "초셋트"
            ),
            items = listOf(
                OrderItem("초당순두부", 1),
                OrderItem("짬뽕순두부", 1),
                OrderItem("제육불고기", 1),
                OrderItem("세트할인", 1)
            )
        ),
        BundleSpec(
            aliases = listOf(
                "열무비빔국수세트", "열무비빔국수셋트",
                "2번세트", "2번셋트", "2번세투",
                "이번세트", "이번셋트", "이번세투",
                "세트2번", "셋트2번", "세투2번",
                "세트이번", "셋트이번",
                "열무세트", "열무셋트", "열무세투",
                "국수세트", "국수셋트",
                "열세트", "열셋트"
            ),
            items = listOf(
                OrderItem("열무비빔국수", 1),
                OrderItem("짬뽕순두부", 1),
                OrderItem("제육불고기", 1),
                OrderItem("세트할인", 1)
            )
        )
    )

    private val BUNDLE_ALIASES: List<Pair<String, List<OrderItem>>> = BUNDLE_CATALOG
        .flatMap { b -> b.aliases.map { a -> a.replace(" ", "") to b.items } }
        .distinctBy { it.first }
        .sortedByDescending { it.first.length }

    private val MENU_CATALOG = listOf(
        MenuAlias(
            "초당순두부", "초당",
            listOf(
                "초당순두부", "초당두부", "초당순", "초순두부", "초순",
                "초당", "초단", "초땅", "조당", "초등", "초동", "초덩", "쵸당", "흰순두부", "백순두부", "하얀순두부", "순두부"
            )
        ),
        MenuAlias(
            "짬뽕순두부", "짬뽕",
            listOf(
                "짬뽕순두부", "짬뽕두부", "짬뽕순", "짬순두부", "짬순",
                "짬뽕", "짬봉", "잠뽕", "잠봉", "짬뿅", "짬뽀", "짬보", "빨간순두부", "매운순두부"
            )
        ),
        MenuAlias(
            "열무비빔국수", "열무",
            listOf("열무비빔국수", "열무비빔", "열무국수", "비빔국수", "열비", "열무", "열모", "연무", "국수")
        ),
        MenuAlias(
            "제육불고기", "제육",
            listOf("제육불고기", "제육볶음", "제육복음", "제육고기", "불고기", "제불", "제육", "제욱", "제역", "제유", "재육", "제욕")
        ),
        MenuAlias(
            "세트할인", "세트할인",
            listOf("세트할인", "셋트할인", "세투할인", "세트하인", "셋할", "세할", "할인")
        ),
        MenuAlias(
            "전복미역국", "전미",
            listOf("전복미역국", "전복미역", "전복국", "전미", "전복", "전북", "전봉")
        ),
        MenuAlias(
            "한우미역국", "한미",
            listOf("한우미역국", "소고기미역국", "한우미역", "한우국", "한미", "한우", "한유", "미역국", "미역")
        ),
        MenuAlias(
            "황태해장국", "황태",
            listOf("황태해장국", "황태국", "황해", "황태", "황테", "황대", "해장국")
        ),
        MenuAlias(
            "손두부김치", "손두부김치",
            listOf("손두부김치", "두부김치", "손두부", "손도부", "손김", "두김")
        ),
        MenuAlias(
            "공기밥", "공기밥",
            listOf("공기밥", "공깃밥", "공기방", "공기반", "공기발", "밥추가", "공기", "공깃")
        ),
        MenuAlias(
            "면추가", "면추가",
            listOf("면추가", "국수사리", "면사리", "사리추가", "사리")
        ),
        MenuAlias(
            "지평막걸리", "막걸리",
            listOf("지평막걸리", "지평", "막걸리", "막걸이", "막걸")
        ),
        MenuAlias("소주", "소주", listOf("소주", "참이슬", "처음처럼", "진로", "새로", "이슬")),
        MenuAlias("맥주", "맥주", listOf("맥주", "카스", "테라", "켈리")),
        MenuAlias("모주(잔)", "모주 잔", listOf("모주(잔)", "모주잔")),
        MenuAlias("모주(병)", "모주 병", listOf("모주(병)", "모주병")),
        MenuAlias("모주", "모주", listOf("모주")),
        MenuAlias("콜라", "콜라", listOf("코카콜라", "제로콜라", "콜라")),
        MenuAlias("사이다", "사이다", listOf("칠성사이다", "사이다")),
        MenuAlias("음료", "음료", listOf("음료수", "음료")),
        MenuAlias("젓갈", "젓갈", listOf("오징어젓갈", "낙지젓갈", "젓갈")),
        MenuAlias("반찬판매", "반찬", listOf("반찬판매", "반찬")),
        MenuAlias("매실청", "매실청", listOf("매실청", "매실")),
        MenuAlias("고추장", "고추장", listOf("고추장")),
    )

    /** 2글자 이상 안전 별칭 (긴 단어 우선) */
    private val MULTI_ALIASES: List<Pair<String, String>> = MENU_CATALOG
        .flatMap { m -> m.aliases.map { a -> a.replace(" ", "") to m.canonical } }
        .filter { it.first.length >= 2 }
        .distinctBy { it.first }
        .sortedByDescending { it.first.length }

    /** 1글자 초축약어 (단어 경계·문맥 검증 통과 시에만 매칭) */
    private val SINGLE_CHAR_ALIASES: Map<Char, String> = mapOf(
        '초' to "초당순두부",
        '짬' to "짬뽕순두부",
        '제' to "제육불고기",
        '열' to "열무비빔국수",
        '한' to "한우미역국",
        '전' to "전복미역국",
        '황' to "황태해장국",
        '밥' to "공기밥",
        '면' to "면추가",
    )

    /** '한'/'열'처럼 수사(1, 10)와 겹치는 1글자 축약어 */
    private val NUM_OVERLAP_SINGLE_CHARS = setOf('한', '열')

    private val SHORT_MAP: Map<String, String> = MENU_CATALOG.associate { it.canonical to it.shortLabel }
    private val CATALOG_ORDER: Map<String, Int> = MENU_CATALOG.mapIndexed { idx, m -> m.canonical to idx }.toMap()

    fun shortMenuName(canonical: String): String = SHORT_MAP[canonical] ?: canonical

    fun formatTable(table: String, short: Boolean): String = when {
        table.startsWith("포장") -> {
            val num = table.removePrefix("포장").trim()
            if (num.isNotEmpty() && num != "0") "포장 ${num}번" else "포장"
        }
        table.all { it.isDigit() } -> if (short) "${table}번" else "${table}번 테이블"
        else -> table
    }

    private val KOREAN_TABLE_NUMS = mapOf(
        "일" to 1, "한" to 1, "하나" to 1,
        "이" to 2, "두" to 2, "둘" to 2,
        "삼" to 3, "세" to 3, "셋" to 3,
        "사" to 4, "네" to 4, "넷" to 4,
        "오" to 5, "다섯" to 5,
        "육" to 6, "여섯" to 6,
        "칠" to 7, "일곱" to 7,
        "팔" to 8, "여덟" to 8,
        "구" to 9, "아홉" to 9,
        "십" to 10, "열" to 10,
        "십일" to 11, "열하나" to 11, "열한" to 11,
        "십이" to 12, "열둘" to 12, "열두" to 12,
        "십삼" to 13, "열셋" to 13, "열세" to 13,
        "십사" to 14, "열넷" to 14, "열네" to 14,
        "십오" to 15, "열다섯" to 15,
        "십육" to 16, "심육" to 16, "열여섯" to 16,
        "십칠" to 17, "열일곱" to 17,
        "십팔" to 18, "열여덟" to 18,
        "십구" to 19, "열아홉" to 19,
        "이십" to 20, "스무" to 20, "스물" to 20
    )

    private data class QtyToken(val text: String, val value: Int, val strictBoundary: Boolean)

    private val KOREAN_QTY_TOKENS: List<QtyToken> = listOf(
        QtyToken("열다섯", 15, false), QtyToken("열네", 14, false), QtyToken("열넷", 14, false),
        QtyToken("열세", 13, false), QtyToken("열셋", 13, false),
        QtyToken("열두", 12, false), QtyToken("열둘", 12, false),
        QtyToken("열한", 11, false), QtyToken("열하나", 11, false),
        QtyToken("스물", 20, false), QtyToken("스무", 20, false),
        QtyToken("다섯", 5, false), QtyToken("여섯", 6, false),
        QtyToken("일곱", 7, false), QtyToken("여덟", 8, false), QtyToken("여덜", 8, false),
        QtyToken("아홉", 9, false),
        QtyToken("하나", 1, false), QtyToken("둘", 2, false), QtyToken("셋", 3, false), QtyToken("넷", 4, false),
        QtyToken("한", 1, true), QtyToken("두", 2, true), QtyToken("세", 3, true), QtyToken("네", 4, true),
        QtyToken("열", 10, true), QtyToken("십", 10, true),
        QtyToken("일", 1, true), QtyToken("이", 2, true), QtyToken("삼", 3, true),
        QtyToken("사", 4, true), QtyToken("오", 5, true), QtyToken("육", 6, true),
        QtyToken("칠", 7, true), QtyToken("팔", 8, true), QtyToken("구", 9, true),
    ).sortedByDescending { it.text.length }

    private val UNITS = listOf("인분", "그릇", "공기", "접시", "개씩", "개만", "개도", "개요", "개", "병", "잔", "캔", "판", "줄")
    private val BUNDLE_UNITS = listOf("세트", "셋트") + UNITS

    private val PRE_QTY_TOKENS = listOf("추가로", "추가", "더", "이랑", "하고", "으로", "랑", "을", "를", "은", "는", "가", "만", "도", "로")

    private val TRAILING_MODIFIERS = listOf(
        "추가해주세요", "추가해줘요", "추가해줘", "추가해요", "추가요", "추가로", "추가",
        "더주세요", "더줘요", "더줘", "더요", "더",
        "넣어주세요", "넣어줘요", "넣어줘", "올려주세요", "올려줘",
        "주문해주세요", "주문해줘요", "주문해줘", "주문해요", "주문요", "주문",
        "부탁드립니다", "부탁해요", "부탁해",
        "주시구요", "주시고", "주세요", "주세여", "줘요", "줘",
        "에다가", "에다", "에서", "에는",
        "이랑", "하고", "그리고", "랑", "또", "및", "만", "도", "요", "에", "와", "과"
    ).sortedByDescending { it.length }

    private val SINGLE_CHAR_GLUED_FOLLOWERS = listOf(
        "추가", "더", "빼고", "제외", "말고", "완료", "나갔", "나왔", "주세요", "줘",
        "이랑", "하고", "랑", "만", "도", "은", "는", "이", "가", "을", "를", "와", "과"
    ).sortedByDescending { it.length }

    // 1번세트 / 2번셋트 / 이번셋트 등을 테이블 번호로 오인하지 않도록 경계와 negative lookahead 적용
    private val TAKEOUT_REGEX = Regex(
        "(?:^|\\s)(?:포장|테이크아웃)(?:\\s*(\\d{1,2})(?:\\s*(?:번(?:\\s*테이블)?|테이블)|(?!\\s*(?:개|인분|그릇|병|잔|공기|접시|캔|판|세트|셋트|세투))(?=(?:에서|에는|엔|에|으로|로|이요|요)?(?:\\s|$)))(?!\\s*(?:세트|셋트|세투)))?(?:에서|에는|엔|에|으로|로|이요|요)?(?=\\s|$)"
    )
    private val DIGIT_TABLE_REGEX = Regex(
        "(?:테이블\\s*)?(\\d{1,2})\\s*(?:번\\s*(?:테이블)?|테이블)(?!\\s*(?:세트|셋트|세투))(?:에서|에는|엔|에|으로|로|요|도|은|는)?"
    )
    private val TABLE_PREFIX_DIGIT_REGEX = Regex(
        "테이블\\s*(\\d{1,2})(?!\\s*(?:번\\s*)?(?:세트|셋트|세투))(?:에서|에는|엔|에|으로|로|요|도|은|는)?"
    )
    private val KOREAN_TABLE_REGEX = Regex(
        "(${KOREAN_TABLE_NUMS.keys.sortedByDescending { it.length }.joinToString("|")})\\s*번\\s*(?:테이블)?(?!\\s*(?:세트|셋트|세투))(?:에서|에는|엔|에|으로|로|요|도|은|는)?"
    )

    private val COOK_KEYWORDS = listOf("나갔", "나왔", "완료", "다됐", "다 됐", "끝났", "끝", "출고", "나감", "나옴", "서빙")
    private val EXCLUDE_KEYWORDS = listOf("빼고", "제외", "말고", "남기고", "안나갔", "안 나갔", "안나왔", "안 나왔", "만남", "만 남")

    private val FORBIDDEN_CANCEL_WORDS = listOf("취소", "반품", "환불")

    /** 역할에 맞는 자연어 명령 해석 (서버=주문, 직원=조리완료, 사장님=문구로 자동 판별) */
    fun parseForRole(role: String, rawInput: String): VoiceCommand {
        val cleaned = rawInput.trim()
        if (cleaned.isEmpty()) return VoiceCommand.Error("음성이 인식되지 않았습니다.")
        val compactCheck = fixSounds(cleaned).replace(" ", "")
        if (FORBIDDEN_CANCEL_WORDS.any { compactCheck.contains(it) }) {
            return VoiceCommand.Error("음성으로는 취소나 환불을 처리할 수 없습니다. 포스기에서 직접 눌러 주세요.", fatal = true)
        }
        // 서버(홀)·사장님: "3번 테이블 계산이요" / "3번 계산" → 계산 명령 (메뉴 주문보다 먼저 판별)
        if ((role == Prefs.ROLE_SERVER || role != Prefs.ROLE_STAFF) && isCheckoutPhrase(cleaned)) {
            return parseCheckout(cleaned)
        }
        return when (role) {
            Prefs.ROLE_SERVER -> when (val r = parse(cleaned)) {
                is ParseResult.Ok -> VoiceCommand.Order(r.order)
                is ParseResult.Error -> VoiceCommand.Error(r.message, fatal = r.message.contains("모주는") || r.message.contains("테이블 번호가 여러 개") || r.message.contains("취소"))
            }
            Prefs.ROLE_STAFF -> parseKitchenCook(cleaned)
            else -> {
                val compact = cleaned.replace(" ", "")
                val looksLikeCook = COOK_KEYWORDS.any { compact.contains(it.replace(" ", "")) } ||
                    EXCLUDE_KEYWORDS.any { compact.contains(it.replace(" ", "")) }
                if (looksLikeCook) parseKitchenCook(cleaned)
                else when (val r = parse(cleaned)) {
                    is ParseResult.Ok -> VoiceCommand.Order(r.order)
                    is ParseResult.Error -> VoiceCommand.Error(r.message, fatal = r.message.contains("모주는") || r.message.contains("테이블 번호가 여러 개") || r.message.contains("취소"))
                }
            }
        }
    }

    /** 메뉴 정식 이름 목록 (AI 해석 요청·검증용) */
    fun menuNames(): List<String> = MENU_CATALOG.map { it.canonical }.filter { it != "모주" }

    /** 음성인식 엔진에 미리 알려 주는 말 (메뉴 이름·줄임말·테이블 번호 명령). 안드로이드 13 이상에서 인식률을 높임 */
    fun biasPhrases(): List<String> {
        val out = LinkedHashSet<String>()
        MENU_CATALOG.forEach { out.add(it.canonical); out.add(it.shortLabel) }
        out.addAll(listOf("초당순두부 하나", "짬뽕순두부 하나", "제육불고기 하나", "열무비빔국수 하나", "공기밥 하나", "면추가 하나", "세트 하나", "1번 세트", "2번 세트"))
        for (n in 1..20) {
            out.add("${n}번 테이블 계산")
            out.add("${n}번 테이블 나왔어")
        }
        out.addAll(listOf("포장 계산", "다 나갔어", "다 나왔어"))
        return out.toList()
    }

    private val TABLE_OK = Regex("^(\\d{1,2}|포장\\d{0,2})$")

    /** AI 가 돌려준 JSON 을 검증해서 명령으로 바꾼다. 메뉴 이름·수량·테이블이 이상하면 null (규칙 파서와 같은 역할 제한) */
    fun fromAi(role: String, j: JSONObject, raw: String): VoiceCommand? {
        val type = j.optString("type", "none")
        val table = j.optString("table", "").trim()
        if (type == "none" || !TABLE_OK.matches(table)) return null
        if (table.all { it.isDigit() } && table.toInt() !in 1..99) return null
        val names = menuNames().toSet()
        val mayOrder = role != Prefs.ROLE_STAFF
        val mayCook = role != Prefs.ROLE_SERVER
        return when (type) {
            "order" -> {
                if (!mayOrder) return null
                val arr = j.optJSONArray("items") ?: return null
                val items = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val n = o.optString("name", ""); val q = o.optInt("qty", 0)
                    if (n in names && q in 1..20) OrderItem(n, q) else null
                }
                if (items.isEmpty() || items.size != arr.length()) null
                else VoiceCommand.Order(ParsedOrder(table, items, raw))
            }
            "checkout" -> if (mayOrder) VoiceCommand.Checkout(ParsedCheckout(table, raw)) else null
            "cook" -> {
                if (!mayCook) return null
                val mode = j.optString("mode", "all")
                if (mode !in setOf("all", "only", "exclude")) return null
                val arr = j.optJSONArray("menus") ?: JSONArray()
                val menus = (0 until arr.length()).map { arr.optString(it, "") }
                if (menus.any { it !in names }) return null
                if (mode != "all" && menus.isEmpty()) return null
                VoiceCommand.Cook(ParsedCook(table, mode, menus, raw))
            }
            else -> null
        }
    }

    private fun isCheckoutPhrase(text: String): Boolean {
        val c = fixSounds(text).replace(" ", "")
        return c.contains("계산") || c.contains("결제")
    }

    fun parseCheckout(rawInput: String): VoiceCommand {
        val cleaned = normalizeText(rawInput)
        val compactCheck = cleaned.replace(" ", "")
        if (FORBIDDEN_CANCEL_WORDS.any { compactCheck.contains(it) }) {
            return VoiceCommand.Error("음성으로는 취소나 환불을 처리할 수 없습니다. 포스기에서 직접 눌러 주세요.", fatal = true)
        }
        return when (val tbl = extractTableSafe(cleaned)) {
            is TableExtract.Multiple -> VoiceCommand.Error("테이블 번호가 여러 개 들렸습니다. 한 번에 한 테이블씩 말씀해 주세요.", fatal = true)
            is TableExtract.None -> VoiceCommand.Error("계산할 테이블 번호를 못 들었습니다. 예: 3번 계산.")
            is TableExtract.One -> VoiceCommand.Checkout(ParsedCheckout(table = tbl.table, raw = rawInput.trim()))
        }
    }

    /** 주방 조리완료 명령 파싱 ("3번 테이블 다 나갔어" / "3번 테이블 손두부김치만 빼고 다 나갔어" / "3번 제육만 나갔어") */
    fun parseKitchenCook(rawInput: String): VoiceCommand {
        val cleaned = normalizeText(rawInput)
        if (cleaned.isEmpty()) return VoiceCommand.Error("음성이 인식되지 않았습니다.")
        val compactCheck = cleaned.replace(" ", "")
        if (FORBIDDEN_CANCEL_WORDS.any { compactCheck.contains(it) }) {
            return VoiceCommand.Error("음성으로는 취소나 환불을 처리할 수 없습니다. 포스기에서 직접 눌러 주세요.", fatal = true)
        }

        val (table, rest) = when (val tbl = extractTableSafe(cleaned)) {
            is TableExtract.Multiple -> return VoiceCommand.Error("테이블 번호가 여러 개 들렸습니다. 한 번에 한 테이블씩 말씀해 주세요.", fatal = true)
            is TableExtract.None -> return VoiceCommand.Error("테이블 번호를 못 들었습니다. 몇 번 테이블인지 먼저 말씀해 주세요.")
            is TableExtract.One -> tbl.table to tbl.remain
        }

        val compact = rest.replace(" ", "")
        val hasExclude = EXCLUDE_KEYWORDS.any { compact.contains(it.replace(" ", "")) }
        val hasCookWord = COOK_KEYWORDS.any { compact.contains(it.replace(" ", "")) }
        val mentionedMenus = extractItems(rest, allowAmbiguousMoju = true)
            .map { if (it.name == "모주") "모주(잔)" else it.name }
            .filter { it != "세트할인" }
            .distinct()

        return when {
            hasExclude && mentionedMenus.isNotEmpty() -> {
                VoiceCommand.Cook(ParsedCook(table = table, mode = "exclude", menus = mentionedMenus, raw = rawInput.trim()))
            }
            hasExclude && mentionedMenus.isEmpty() -> {
                VoiceCommand.Error("어떤 메뉴를 빼야 할지 못 들었습니다. 다시 말씀해 주세요.")
            }
            mentionedMenus.isNotEmpty() && hasCookWord -> {
                VoiceCommand.Cook(ParsedCook(table = table, mode = "only", menus = mentionedMenus, raw = rawInput.trim()))
            }
            hasCookWord -> {
                VoiceCommand.Cook(ParsedCook(table = table, mode = "all", menus = emptyList(), raw = rawInput.trim()))
            }
            else -> {
                VoiceCommand.Error("조리완료 명령을 이해하지 못했습니다. 예: 3번 다 나갔어, 또는 3번 제육 빼고 다 나갔어.")
            }
        }
    }

    fun parse(rawInput: String): ParseResult {
        val cleaned = normalizeText(rawInput)
        if (cleaned.isEmpty()) return ParseResult.Error("음성이 인식되지 않았습니다.")
        val compactCheck = cleaned.replace(" ", "")
        if (FORBIDDEN_CANCEL_WORDS.any { compactCheck.contains(it) }) {
            return ParseResult.Error("음성으로는 취소나 환불을 처리할 수 없습니다. 포스기에서 직접 눌러 주세요.")
        }

        val (table, rest) = when (val tbl = extractTableSafe(cleaned)) {
            is TableExtract.Multiple -> return ParseResult.Error("테이블 번호가 여러 개 들렸습니다. 한 번에 한 테이블씩 말씀해 주세요.")
            is TableExtract.None -> return ParseResult.Error("테이블 번호를 못 들었습니다. 몇 번 테이블인지 먼저 말씀해 주세요.")
            is TableExtract.One -> tbl.table to tbl.remain
        }

        val scan = extractItemsInternal(rest, allowAmbiguousMoju = false)
        if (scan.ambiguousMoju) {
            return ParseResult.Error("모주는 잔인지 병인지 말씀해 주세요.")
        }
        val items = scan.items
        if (items.isEmpty()) {
            if (Regex("(세트|셋트|세투)").containsMatchIn(rest)) {
                return ParseResult.Error("1번 세트인지 2번 세트인지 정확히 말씀해 주세요.")
            }
            return ParseResult.Error("메뉴를 인식하지 못했습니다. 메뉴 이름과 수량을 다시 말씀해 주세요.")
        }
        return ParseResult.Ok(ParsedOrder(table = table, items = items, raw = rawInput.trim()))
    }

    private fun normalizeText(raw: String): String =
        fixSounds(raw.trim().replace(Regex("[,./!?;·]+"), " ").replace(Regex("\\s+"), " "))

    /**
     * 음성인식이 자주 헷갈리는 소리를 바로잡는다 (예: "산본 테이블" → "삼번 테이블", "결재" → "결제").
     * 메뉴 이름의 비슷한 소리는 MENU_CATALOG 별칭에 따로 들어 있다.
     */
    private val SOUND_FIXES: List<Pair<Regex, String>> = listOf(
        // 명령어
        Regex("결재|결체|결제을|결째|결세") to "결제",
        Regex("게산|계샨|개산|계싼|계선|게선|계삼|계상") to "계산",
        // 테이블
        Regex("테이불|테이플|태이블|테이블르|테이블이|떼이블") to "테이블",
        // 번호: '번'이 '본·분·뻔'으로, '삼'이 '산·샴'으로 들리는 경우
        Regex("(산|샴|삼)\\s*(번|본|분|뻔)") to "삼번",
        Regex("([일이삼사오육칠팔구십])\\s*(본|분|뻔)(?=\\s*(?:테이블|\\s|$|[은는이가에도로]))") to "$1번",
        Regex("(\\d{1,2})\\s*(본|분|뻔)(?=\\s*(?:테이블|\\s|$|[은는이가에도로]))") to "$1번",
    )

    private fun fixSounds(text: String): String {
        var t = text
        for ((re, to) in SOUND_FIXES) t = re.replace(t, to)
        return t
    }

    private sealed class TableExtract {
        data class One(val table: String, val remain: String) : TableExtract()
        object Multiple : TableExtract()
        object None : TableExtract()
    }

    private fun extractTableSafe(text: String): TableExtract {
        val foundTables = LinkedHashSet<String>()
        var firstTable: String? = null
        var firstRemain = text
        var cursorText = text

        fun scanRegex(re: Regex, mapper: (MatchResult) -> String?) {
            while (true) {
                val m = re.find(cursorText) ?: break
                val id = mapper(m)
                val replaced = cursorText.replaceRange(m.range, " ".repeat(m.range.last - m.range.first + 1))
                if (id != null) {
                    foundTables.add(id)
                    if (firstTable == null) {
                        firstTable = id
                        firstRemain = text.removeRange(m.range).trim().replace(Regex("\\s+"), " ")
                    }
                }
                cursorText = replaced
            }
        }

        scanRegex(TAKEOUT_REGEX) { m ->
            val num = m.groupValues[1].ifEmpty { "0" }
            "포장$num"
        }
        scanRegex(DIGIT_TABLE_REGEX) { m ->
            val num = m.groupValues[1].toIntOrNull()
            if (num != null && num in 1..99) num.toString() else null
        }
        scanRegex(TABLE_PREFIX_DIGIT_REGEX) { m ->
            val num = m.groupValues[1].toIntOrNull()
            if (num != null && num in 1..99) num.toString() else null
        }
        scanRegex(KOREAN_TABLE_REGEX) { m ->
            val num = KOREAN_TABLE_NUMS[m.groupValues[1]]
            if (num != null && num in 1..99) num.toString() else null
        }

        if (foundTables.size >= 2) return TableExtract.Multiple
        if (firstTable != null) return TableExtract.One(firstTable!!, firstRemain)

        Regex("^(\\d{1,2})\\s+(.+)$").find(text)?.let { m ->
            val num = m.groupValues[1].toIntOrNull()
            val after = m.groupValues[2].trim()
            if (num != null && num in 1..99 && !after.startsWith("세트") && !after.startsWith("셋트") && !after.startsWith("세투")) {
                return TableExtract.One(num.toString(), after)
            }
        }
        return TableExtract.None
    }

    private fun extractTable(text: String): Pair<String, String>? = when (val r = extractTableSafe(text)) {
        is TableExtract.One -> r.table to r.remain
        else -> null
    }

    /**
     * 좌→우 문맥 스캐너:
     * 1) 묶음 세트(1번세트/초당세트, 2번세트/열무세트) 최우선 매칭 및 개별 메뉴 전개
     * 2) 2글자 이상 별칭 우선 매칭 (중간 공백 무시)
     * 3) 단어 경계 또는 직전 메뉴 수량 종료 직후에만 1글자 초축약어('초','짬','제','한','전','황','열','밥','면') 안전 매칭
     * 4) 매칭 직후 수량·단위·추가/더 표현을 즉시 소비해 다음 메뉴와 충돌 방지
     */
    private data class ItemScanResult(val items: List<OrderItem>, val ambiguousMoju: Boolean)

    private fun extractItems(text: String, allowAmbiguousMoju: Boolean = false): List<OrderItem> =
        extractItemsInternal(text, allowAmbiguousMoju).items

    private fun extractItemsInternal(text: String, allowAmbiguousMoju: Boolean): ItemScanResult {
        val cleaned = normalizeText(text)
        if (cleaned.isEmpty()) return ItemScanResult(emptyList(), false)

        val counts = LinkedHashMap<String, Int>()
        var ambiguousMoju = false
        var i = 0
        var afterItemBoundary = true

        while (i < cleaned.length) {
            if (cleaned[i] == ' ') {
                i++
                continue
            }

            val bundle = matchBundleAlias(cleaned, i)
            if (bundle != null) {
                val (bundleItems, endIdx) = bundle
                val qtyRes = parseQtyAndModifiers(cleaned, endIdx, allowSetUnit = true, allowGonggiUnit = false)
                val mult = qtyRes.qty.coerceIn(1, 20)
                bundleItems.forEach { bi ->
                    counts[bi.name] = (counts[bi.name] ?: 0) + (bi.qty * mult)
                }
                i = qtyRes.nextIdx
                afterItemBoundary = true
                continue
            }

            val multi = matchMultiAlias(cleaned, i)
            if (multi != null) {
                val (canonicalRaw, endIdx) = multi
                if (canonicalRaw == "모주") {
                    var unitHint: String? = null
                    var scanStart = skipSpaces(cleaned, endIdx)
                    if (scanStart < cleaned.length && (cleaned[scanStart] == '잔' || cleaned[scanStart] == '병')) {
                        unitHint = cleaned[scanStart].toString()
                        scanStart = skipSpaces(cleaned, scanStart + 1)
                    }
                    val qtyRes = parseQtyAndModifiers(cleaned, scanStart, allowSetUnit = false, allowGonggiUnit = false)
                    val unit = unitHint ?: qtyRes.unit.takeIf { it == "잔" || it == "병" }
                    val resolved = when (unit) {
                        "잔" -> "모주(잔)"
                        "병" -> "모주(병)"
                        else -> {
                            if (!allowAmbiguousMoju) ambiguousMoju = true
                            "모주"
                        }
                    }
                    counts[resolved] = (counts[resolved] ?: 0) + qtyRes.qty.coerceIn(1, 20)
                    i = qtyRes.nextIdx
                    afterItemBoundary = true
                    continue
                }
                val qtyRes = parseQtyAndModifiers(cleaned, endIdx, allowSetUnit = false, allowGonggiUnit = (canonicalRaw == "공기밥"))
                counts[canonicalRaw] = (counts[canonicalRaw] ?: 0) + qtyRes.qty.coerceIn(1, 20)
                i = qtyRes.nextIdx
                afterItemBoundary = true
                continue
            }

            val atWordBoundary = i == 0 || cleaned[i - 1] == ' ' || afterItemBoundary
            if (atWordBoundary) {
                val singleCanonical = matchSingleCharAlias(cleaned, i)
                if (singleCanonical != null) {
                    val qtyRes = parseQtyAndModifiers(cleaned, i + 1, allowSetUnit = false, allowGonggiUnit = (singleCanonical == "공기밥"))
                    counts[singleCanonical] = (counts[singleCanonical] ?: 0) + qtyRes.qty.coerceIn(1, 20)
                    i = qtyRes.nextIdx
                    afterItemBoundary = true
                    continue
                }
            }

            i++
            afterItemBoundary = false
        }

        // 메뉴 카탈로그 순서(초당→짬뽕→열무→제육→…)로 정렬하고 세트할인은 항상 마지막에 배치
        val ordered = counts.entries.sortedWith(
            compareBy<Map.Entry<String, Int>> { it.key == "세트할인" }
                .thenBy { CATALOG_ORDER[it.key] ?: Int.MAX_VALUE }
        )
        return ItemScanResult(ordered.map { OrderItem(it.key, it.value) }, ambiguousMoju)
    }

    private fun matchBundleAlias(text: String, start: Int): Pair<List<OrderItem>, Int>? {
        for ((alias, items) in BUNDLE_ALIASES) {
            val end = matchSkippingSpaces(text, start, alias)
            if (end > start) {
                // "초당 세트할인 하나"에서 "초당 세트"가 묶음 세트로 잘못 먹히지 않도록 뒤에 "할인"이 오면 제외
                val after = skipSpaces(text, end)
                if ((alias.endsWith("세트") || alias.endsWith("셋트") || alias.endsWith("세투")) &&
                    text.startsWith("할인", after)
                ) {
                    continue
                }
                return items to end
            }
        }
        return null
    }

    private fun matchMultiAlias(text: String, start: Int): Pair<String, Int>? {
        for ((alias, canonical) in MULTI_ALIASES) {
            val end = matchSkippingSpaces(text, start, alias)
            if (end > start) return canonical to end
        }
        return null
    }

    private fun hasNextAlias(text: String, pos: Int): Boolean =
        matchBundleAlias(text, pos) != null || matchMultiAlias(text, pos) != null

    private fun matchSkippingSpaces(text: String, start: Int, needleNoSpaces: String): Int {
        if (start >= text.length || text[start] != needleNoSpaces[0]) return -1
        var ti = start
        var ni = 0
        while (ni < needleNoSpaces.length) {
            while (ni > 0 && ti < text.length && text[ti] == ' ') ti++
            if (ti >= text.length || text[ti] != needleNoSpaces[ni]) return -1
            ti++
            ni++
        }
        return ti
    }

    private fun matchSingleCharAlias(text: String, pos: Int): String? {
        val ch = text[pos]
        val canonical = SINGLE_CHAR_ALIASES[ch] ?: return null
        val nextPos = pos + 1
        val nextImmediate = if (nextPos < text.length) text[nextPos] else '\u0000'
        val afterSpaces = skipSpaces(text, nextPos)

        // 공백 없이 바로 다른 글자가 붙은 경우 (예: "초셋", "초3", "초하나추가", "제외" 구분)
        if (nextImmediate != '\u0000' && nextImmediate != ' ') {
            if (!startsWithQtyOrFollower(text, nextPos)) return null
        }

        // '한'/'열'은 수사(1, 10)와 겹치므로 뒤에 단위·세트 또는('한'의 경우) 수량이 오면 메뉴가 아닌 것으로 제외
        if (ch in NUM_OVERLAP_SINGLE_CHARS) {
            if (afterSpaces < text.length && startsWithAny(text, afterSpaces, BUNDLE_UNITS) > 0) return null
            if (afterSpaces < text.length && text.startsWith("세투", afterSpaces)) return null
            if (afterSpaces < text.length && text[afterSpaces] in listOf('번', '명', '분')) return null
            if (ch == '한' && startsWithNumber(text, afterSpaces)) return null
            val okAfter = afterSpaces >= text.length ||
                startsWithNumber(text, afterSpaces) ||
                hasNextAlias(text, afterSpaces) ||
                SINGLE_CHAR_ALIASES.containsKey(text[afterSpaces]) ||
                startsWithAny(text, afterSpaces, SINGLE_CHAR_GLUED_FOLLOWERS) > 0
            if (!okAfter) return null
        }

        return canonical
    }

    private fun startsWithQtyOrFollower(text: String, pos: Int): Boolean {
        if (pos >= text.length) return true
        if (startsWithNumber(text, pos)) return true
        if (startsWithAny(text, pos, SINGLE_CHAR_GLUED_FOLLOWERS) > 0) return true
        return false
    }

    private fun startsWithNumber(text: String, pos: Int): Boolean {
        if (pos >= text.length) return false
        if (hasNextAlias(text, pos)) return false
        if (text[pos].isDigit()) return true
        for (tok in KOREAN_QTY_TOKENS) {
            if (text.startsWith(tok.text, pos)) {
                val end = pos + tok.text.length
                if (!tok.strictBoundary || isValidStrictQtyEnd(text, end)) return true
            }
        }
        return false
    }

    private data class QtyParseResult(val qty: Int, val nextIdx: Int, val unit: String = "")

    private fun parseQtyAndModifiers(
        text: String,
        start: Int,
        allowSetUnit: Boolean = false,
        allowGonggiUnit: Boolean = false
    ): QtyParseResult {
        var pos = skipSpaces(text, start)

        // 메뉴와 수량 사이 조사/전치 표현 (예: "초당을 두개", "초당 추가 두개", "초당 더 하나")
        while (pos < text.length) {
            // 바로 다음이 세트 또는 2글자 이상 메뉴 별칭이면 수량 생략(1개)하고 즉시 종료
            if (hasNextAlias(text, pos)) return QtyParseResult(1, pos)
            val preLen = matchPreQtyToken(text, pos)
            if (preLen > 0) {
                pos = skipSpaces(text, pos + preLen)
            } else {
                break
            }
        }

        // 다음이 세트/메뉴 별칭이면 수량 파싱 중단 (예: "1번세트 2번세트", "초당 한미 하나")
        if (pos >= text.length || hasNextAlias(text, pos)) {
            return QtyParseResult(1, pos)
        }

        var qty = 1
        var matchedQty = false

        // 1) 아라비아 숫자 (1~20)
        val digitMatch = Regex("^(\\d{1,2})").find(text.substring(pos))
        if (digitMatch != null) {
            val v = digitMatch.groupValues[1].toIntOrNull()
            if (v != null && v in 1..20) {
                qty = v
                pos += digitMatch.value.length
                matchedQty = true
            }
        }

        // 2) 한글 수사 (하나/둘/셋/한/두/세/다섯/열하나 등)
        if (!matchedQty) {
            for (tok in KOREAN_QTY_TOKENS) {
                if (text.startsWith(tok.text, pos)) {
                    val end = pos + tok.text.length
                    // 예: "초당 셋트 하나"는 위 matchMultiAlias에서 이미 차단되었지만, 안전하게 재확인
                    if (hasNextAlias(text, pos)) break
                    if (!tok.strictBoundary || isValidStrictQtyEnd(text, end)) {
                        qty = tok.value
                        pos = end
                        matchedQty = true
                        break
                    }
                }
            }
        }

        // 3) 단위 소비 (단, "공기"는 공기밥 메뉴일 때만 단위로 소비해 "제육 하나 공기 두개" 누락 방지)
        var matchedUnit = ""
        pos = skipSpaces(text, pos)
        if (matchedQty && pos < text.length) {
            val baseUnits = if (allowSetUnit) BUNDLE_UNITS else UNITS
            val units = if (allowGonggiUnit) baseUnits else baseUnits.filter { it != "공기" }
            val unitLen = startsWithAny(text, pos, units)
            if (unitLen > 0) {
                matchedUnit = text.substring(pos, pos + unitLen)
                pos = skipSpaces(text, pos + unitLen)
            }
        }

        // 4) 후치 수식어·추가 표현 소비 ("더", "추가", "추가요", "주세요", "랑", "하고" 등)
        while (pos < text.length) {
            if (hasNextAlias(text, pos)) break
            val modLen = startsWithAny(text, pos, TRAILING_MODIFIERS)
            if (modLen > 0) {
                pos = skipSpaces(text, pos + modLen)
            } else {
                break
            }
        }

        return QtyParseResult(qty, pos, matchedUnit)
    }

    private fun matchPreQtyToken(text: String, pos: Int): Int {
        // '이'는 뒤에 단위(개/그릇/인분 등)가 오면 숫자 2이므로 조사로 지우지 않음
        if (text.startsWith("이", pos) && !text.startsWith("이랑", pos)) {
            val after = skipSpaces(text, pos + 1)
            if (startsWithAny(text, after, UNITS) > 0) return 0
            // '이' 뒤에 숫자나 한글 수사가 오는 경우에만 조사로 소비 ("짬뽕이 하나")
            if (startsWithNumber(text, after)) return 1
            return 0
        }
        for (tok in PRE_QTY_TOKENS) {
            if (text.startsWith(tok, pos)) {
                val end = pos + tok.length
                // 단일 글자 조사는 뒤에 공백/숫자/수사/추가 표현이 올 때만 소비
                if (tok.length == 1 && end < text.length && text[end] != ' ' && !startsWithNumber(text, end)) {
                    continue
                }
                return tok.length
            }
        }
        return 0
    }

    /** 한/두/세/네/일/이/삼/사 등 1글자 수사가 단어 일부("세상", "한번", "사장")가 아닌지 검증 */
    private fun isValidStrictQtyEnd(text: String, end: Int): Boolean {
        if (end >= text.length) return true
        val ch = text[end]
        if (ch == ' ') {
            val after = skipSpaces(text, end)
            if (after >= text.length) return true
            if (startsWithAny(text, after, UNITS) > 0) return true
            if (startsWithAny(text, after, TRAILING_MODIFIERS) > 0) return true
            if (hasNextAlias(text, after)) return true
            if (SINGLE_CHAR_ALIASES.containsKey(text[after])) return true
            return false
        }
        if (startsWithAny(text, end, UNITS) > 0) return true
        if (startsWithAny(text, end, TRAILING_MODIFIERS) > 0) return true
        if (hasNextAlias(text, end)) return true
        return false
    }

    private fun skipSpaces(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i] == ' ') i++
        return i
    }

    private fun startsWithAny(text: String, pos: Int, candidates: List<String>): Int {
        for (c in candidates) {
            if (text.startsWith(c, pos)) return c.length
        }
        return 0
    }
}

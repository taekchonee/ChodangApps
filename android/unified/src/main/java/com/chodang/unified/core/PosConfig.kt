package com.chodang.unified.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 포스(POS) 화면 인식·터치·영수증 처리 규칙을 코드에서 분리한 동적 설정 모델.
 * 기존 이지포스 하드코딩을 대체하며, [내 포스 화면 스캔] 결과로 교체(Hot Reload)할 수 있습니다.
 */
data class PosConfig(
    val id: String = "easypos-default",
    val displayName: String = "이지포스 (KICC 기본)",
    val version: Int = 1,
    val explicitPackage: String = "",
    val packagePatterns: List<String> = listOf("easypos", "kicc", "easy_pos"),
    val windows: WindowRules = WindowRules(),
    val regexRules: RegexRules = RegexRules(),
    val selectors: SelectorRules = SelectorRules(),
    val dialogRules: DialogRules = DialogRules(),
    val orderFlow: OrderFlowRules = OrderFlowRules(),
    val receiptSkip: ReceiptSkipRules = ReceiptSkipRules()
) {
    data class WindowRules(
        val saleClassSuffix: String = "EasySale",
        val dialogClassContains: String = "AlertDialog"
    )

    data class RegexRules(
        val tableLabel: String = "^(\\d{1,3}|포장\\s*\\d{0,3})$",
        val amount: String = "[\\d,]{3,}\\s*원",
        val itemQty: String = "^(.*\\D)\\s+(\\d{1,3})$",
        val saleTableHeader: String = "(테이블|포장)\\s*/\\s*(\\d+)",
        val priceSuffix: String = "\\s*-?[0-9][0-9,]*원$"
    )

    data class SelectorRules(
        val closeBtnIdSuffix: String = "btnClose",
        val orderListIdSuffix: String = "lvEasyList",
        val discountBtnText: String = "할인",
        val serviceBtnText: String = "서비스"
    )

    data class DialogRules(
        val cancelDialogKeyword: String = "취소",
        val cancelRegex: String = "취소\\s*하시겠|취소\\s*되었|취소\\s*완료|주문을\\s*취소|전체\\s*취소\\s*하",
        val payRegex: String = "결제(가)?\\s*완료|결제\\s*되었|승인\\s*완료|정상\\s*승인|거스름|받을\\s*금액|받은\\s*금액|영수증\\s*출력"
    )

    data class OrderFlowRules(
        val submitBtnText: String = "주문",
        val cardBtnPrimary: String = "카드",
        val cardBtnSecondary: String = "간편결제",
        val optionPopupTitle: String = "옵션상품",
        val cardPromptText: String = "카드를 읽",
        val payBlockedText: String = "결제를 진행할 수 없",
        val confirmBtnText: String = "확인"
    )

    data class ReceiptSkipRules(
        val enabled: Boolean = true,
        val delaySec: Int = 5,
        val triggerTexts: List<String> = listOf("영수증", "출력"),
        val skipBtnText: String = "미출력"
    )

    // 컴파일된 정규식 캐시
    private val tableLabelRegex = Regex(regexRules.tableLabel)
    private val amountRegex = Regex(regexRules.amount)
    private val itemQtyRegex = Regex(regexRules.itemQty)
    private val saleHeaderRegex = Regex(regexRules.saleTableHeader)
    private val priceSuffixRegex = Regex(regexRules.priceSuffix)
    private val cancelRegexCompiled = Regex(dialogRules.cancelRegex)
    private val payRegexCompiled = Regex(dialogRules.payRegex)

    fun matchesPackage(pkg: String): Boolean {
        if (pkg.isBlank()) return false
        if (explicitPackage.isNotBlank()) return pkg == explicitPackage
        return packagePatterns.any { pat -> pat.isNotBlank() && pkg.contains(pat, ignoreCase = true) }
    }

    fun isSaleWindow(windowClass: String): Boolean =
        windows.saleClassSuffix.isNotBlank() && windowClass.endsWith(windows.saleClassSuffix)

    fun isAlertDialog(windowClass: String): Boolean =
        windows.dialogClassContains.isNotBlank() && windowClass.contains(windows.dialogClassContains)

    fun isTableLabel(text: String): Boolean = tableLabelRegex.matches(text.trim())

    fun parseAmount(text: String): Long? {
        val m = amountRegex.find(text) ?: return null
        return m.value.filter { it.isDigit() }.toLongOrNull()
    }

    fun parseItemQty(text: String): Pair<String, Int>? {
        val clean = stripPriceSuffix(text.trim())
        val m = itemQtyRegex.matchEntire(clean) ?: return null
        val name = m.groupValues[1].trim()
        val qty = m.groupValues[2].toIntOrNull() ?: return null
        if (name.isEmpty() || qty <= 0) return null
        return name to qty
    }

    fun parseSaleTable(text: String): String? {
        val m = saleHeaderRegex.find(text) ?: return null
        val kind = m.groupValues[1]
        val num = m.groupValues[2]
        return if (kind == "포장") "포장$num" else num
    }

    fun stripPriceSuffix(text: String): String = text.replace(priceSuffixRegex, "").trim()

    fun isCancelText(text: String): Boolean = cancelRegexCompiled.containsMatchIn(text)

    fun isPayText(text: String): Boolean = payRegexCompiled.containsMatchIn(text)

    fun closeBtnViewId(pkg: String): String = "$pkg:id/${selectors.closeBtnIdSuffix}"

    fun orderListViewId(pkg: String): String = "$pkg:id/${selectors.orderListIdSuffix}"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("displayName", displayName)
        .put("version", version)
        .put("explicitPackage", explicitPackage)
        .put("packagePatterns", JSONArray(packagePatterns))
        .put(
            "windows", JSONObject()
                .put("saleClassSuffix", windows.saleClassSuffix)
                .put("dialogClassContains", windows.dialogClassContains)
        )
        .put(
            "regexRules", JSONObject()
                .put("tableLabel", regexRules.tableLabel)
                .put("amount", regexRules.amount)
                .put("itemQty", regexRules.itemQty)
                .put("saleTableHeader", regexRules.saleTableHeader)
                .put("priceSuffix", regexRules.priceSuffix)
        )
        .put(
            "selectors", JSONObject()
                .put("closeBtnIdSuffix", selectors.closeBtnIdSuffix)
                .put("orderListIdSuffix", selectors.orderListIdSuffix)
                .put("discountBtnText", selectors.discountBtnText)
                .put("serviceBtnText", selectors.serviceBtnText)
        )
        .put(
            "dialogRules", JSONObject()
                .put("cancelDialogKeyword", dialogRules.cancelDialogKeyword)
                .put("cancelRegex", dialogRules.cancelRegex)
                .put("payRegex", dialogRules.payRegex)
        )
        .put(
            "orderFlow", JSONObject()
                .put("submitBtnText", orderFlow.submitBtnText)
                .put("cardBtnPrimary", orderFlow.cardBtnPrimary)
                .put("cardBtnSecondary", orderFlow.cardBtnSecondary)
                .put("optionPopupTitle", orderFlow.optionPopupTitle)
                .put("cardPromptText", orderFlow.cardPromptText)
                .put("payBlockedText", orderFlow.payBlockedText)
                .put("confirmBtnText", orderFlow.confirmBtnText)
        )
        .put(
            "receiptSkip", JSONObject()
                .put("enabled", receiptSkip.enabled)
                .put("delaySec", receiptSkip.delaySec)
                .put("triggerTexts", JSONArray(receiptSkip.triggerTexts))
                .put("skipBtnText", receiptSkip.skipBtnText)
        )

    companion object {
        fun fromJsonString(raw: String): PosConfig = fromJson(JSONObject(raw))

        fun fromJson(obj: JSONObject): PosConfig {
            val def = PosConfig()
            val patsArr = obj.optJSONArray("packagePatterns")
            val pats = if (patsArr != null && patsArr.length() > 0) {
                (0 until patsArr.length()).mapNotNull { patsArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } else def.packagePatterns

            val w = obj.optJSONObject("windows")
            val r = obj.optJSONObject("regexRules")
            val s = obj.optJSONObject("selectors")
            val d = obj.optJSONObject("dialogRules")
            val o = obj.optJSONObject("orderFlow")
            val rs = obj.optJSONObject("receiptSkip")

            val trigArr = rs?.optJSONArray("triggerTexts")
            val trigs = if (trigArr != null && trigArr.length() > 0) {
                (0 until trigArr.length()).mapNotNull { trigArr.optString(it).takeIf { x -> x.isNotBlank() } }
            } else def.receiptSkip.triggerTexts

            return PosConfig(
                id = obj.optString("id", def.id).ifBlank { def.id },
                displayName = obj.optString("displayName", def.displayName).ifBlank { def.displayName },
                version = obj.optInt("version", def.version),
                explicitPackage = obj.optString("explicitPackage", def.explicitPackage),
                packagePatterns = pats,
                windows = WindowRules(
                    saleClassSuffix = w?.optString("saleClassSuffix", def.windows.saleClassSuffix) ?: def.windows.saleClassSuffix,
                    dialogClassContains = w?.optString("dialogClassContains", def.windows.dialogClassContains) ?: def.windows.dialogClassContains
                ),
                regexRules = RegexRules(
                    tableLabel = r?.optString("tableLabel", def.regexRules.tableLabel) ?: def.regexRules.tableLabel,
                    amount = r?.optString("amount", def.regexRules.amount) ?: def.regexRules.amount,
                    itemQty = r?.optString("itemQty", def.regexRules.itemQty) ?: def.regexRules.itemQty,
                    saleTableHeader = r?.optString("saleTableHeader", def.regexRules.saleTableHeader) ?: def.regexRules.saleTableHeader,
                    priceSuffix = r?.optString("priceSuffix", def.regexRules.priceSuffix) ?: def.regexRules.priceSuffix
                ),
                selectors = SelectorRules(
                    closeBtnIdSuffix = s?.optString("closeBtnIdSuffix", def.selectors.closeBtnIdSuffix) ?: def.selectors.closeBtnIdSuffix,
                    orderListIdSuffix = s?.optString("orderListIdSuffix", def.selectors.orderListIdSuffix) ?: def.selectors.orderListIdSuffix,
                    discountBtnText = s?.optString("discountBtnText", def.selectors.discountBtnText) ?: def.selectors.discountBtnText,
                    serviceBtnText = s?.optString("serviceBtnText", def.selectors.serviceBtnText) ?: def.selectors.serviceBtnText
                ),
                dialogRules = DialogRules(
                    cancelDialogKeyword = d?.optString("cancelDialogKeyword", def.dialogRules.cancelDialogKeyword) ?: def.dialogRules.cancelDialogKeyword,
                    cancelRegex = d?.optString("cancelRegex", def.dialogRules.cancelRegex) ?: def.dialogRules.cancelRegex,
                    payRegex = d?.optString("payRegex", def.dialogRules.payRegex) ?: def.dialogRules.payRegex
                ),
                orderFlow = OrderFlowRules(
                    submitBtnText = o?.optString("submitBtnText", def.orderFlow.submitBtnText) ?: def.orderFlow.submitBtnText,
                    cardBtnPrimary = o?.optString("cardBtnPrimary", def.orderFlow.cardBtnPrimary) ?: def.orderFlow.cardBtnPrimary,
                    cardBtnSecondary = o?.optString("cardBtnSecondary", def.orderFlow.cardBtnSecondary) ?: def.orderFlow.cardBtnSecondary,
                    optionPopupTitle = o?.optString("optionPopupTitle", def.orderFlow.optionPopupTitle) ?: def.orderFlow.optionPopupTitle,
                    cardPromptText = o?.optString("cardPromptText", def.orderFlow.cardPromptText) ?: def.orderFlow.cardPromptText,
                    payBlockedText = o?.optString("payBlockedText", def.orderFlow.payBlockedText) ?: def.orderFlow.payBlockedText,
                    confirmBtnText = o?.optString("confirmBtnText", def.orderFlow.confirmBtnText) ?: def.orderFlow.confirmBtnText
                ),
                receiptSkip = ReceiptSkipRules(
                    enabled = rs?.optBoolean("enabled", def.receiptSkip.enabled) ?: def.receiptSkip.enabled,
                    delaySec = rs?.optInt("delaySec", def.receiptSkip.delaySec) ?: def.receiptSkip.delaySec,
                    triggerTexts = trigs,
                    skipBtnText = rs?.optString("skipBtnText", def.receiptSkip.skipBtnText) ?: def.receiptSkip.skipBtnText
                )
            )
        }
    }
}

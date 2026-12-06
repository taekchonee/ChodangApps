package com.chodang.unified.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * 포스(POS) 화면 인식·터치·영수증 처리 규칙 모델.
 * 완전 백지 상태(configured = false)로 시작하며, 어떠한 특정 포스 프리셋도 내장하지 않습니다.
 * 선발대 진단 후 생성·주입된 pos_config.json이 있을 때만 포스 제어가 활성화됩니다.
 */
data class PosConfig(
    val configured: Boolean = false,
    val id: String = "unconfigured",
    val displayName: String = "미설정 (백지 상태)",
    val version: Int = 1,
    val explicitPackage: String = "",
    val packagePatterns: List<String> = emptyList(),
    val windows: WindowRules = WindowRules(),
    val regexRules: RegexRules = RegexRules(),
    val selectors: SelectorRules = SelectorRules(),
    val dialogRules: DialogRules = DialogRules(),
    val orderFlow: OrderFlowRules = OrderFlowRules(),
    val receiptSkip: ReceiptSkipRules = ReceiptSkipRules()
) {
    data class WindowRules(
        val saleClassSuffix: String = "",
        val dialogClassContains: String = ""
    )

    data class RegexRules(
        val tableLabel: String = "",
        val amount: String = "",
        val itemQty: String = "",
        val saleTableHeader: String = "",
        val priceSuffix: String = ""
    )

    data class SelectorRules(
        val closeBtnIdSuffix: String = "",
        val orderListIdSuffix: String = "",
        val discountBtnText: String = "",
        val serviceBtnText: String = ""
    )

    data class DialogRules(
        val cancelDialogKeyword: String = "",
        val cancelRegex: String = "",
        val payRegex: String = ""
    )

    data class OrderFlowRules(
        val submitBtnText: String = "",
        val cardBtnPrimary: String = "",
        val cardBtnSecondary: String = "",
        val optionPopupTitle: String = "",
        val cardPromptText: String = "",
        val payBlockedText: String = "",
        val confirmBtnText: String = ""
    )

    data class ReceiptSkipRules(
        val enabled: Boolean = false,
        val delaySec: Int = 5,
        val triggerTexts: List<String> = emptyList(),
        val skipBtnText: String = ""
    )

    private val tableLabelRegex = regexRules.tableLabel.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    private val amountRegex = regexRules.amount.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    private val itemQtyRegex = regexRules.itemQty.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    private val saleHeaderRegex = regexRules.saleTableHeader.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    private val priceSuffixRegex = regexRules.priceSuffix.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    private val cancelRegexCompiled = dialogRules.cancelRegex.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
    private val payRegexCompiled = dialogRules.payRegex.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }

    fun matchesPackage(pkg: String): Boolean {
        if (!configured || pkg.isBlank()) return false
        if (explicitPackage.isNotBlank()) return pkg == explicitPackage
        return packagePatterns.any { pat -> pat.isNotBlank() && pkg.contains(pat, ignoreCase = true) }
    }

    fun isSaleWindow(windowClass: String): Boolean =
        configured && windows.saleClassSuffix.isNotBlank() && windowClass.endsWith(windows.saleClassSuffix)

    fun isAlertDialog(windowClass: String): Boolean =
        configured && windows.dialogClassContains.isNotBlank() && windowClass.contains(windows.dialogClassContains)

    fun isTableLabel(text: String): Boolean =
        tableLabelRegex?.matches(text.trim()) ?: false

    fun parseAmount(text: String): Long? {
        val m = amountRegex?.find(text) ?: return null
        return m.value.filter { it.isDigit() }.toLongOrNull()
    }

    fun parseItemQty(text: String): Pair<String, Int>? {
        val re = itemQtyRegex ?: return null
        val clean = stripPriceSuffix(text.trim())
        val m = re.matchEntire(clean) ?: return null
        val name = m.groupValues[1].trim()
        val qty = m.groupValues[2].toIntOrNull() ?: return null
        if (name.isEmpty() || qty <= 0) return null
        return name to qty
    }

    fun parseSaleTable(text: String): String? {
        val m = saleHeaderRegex?.find(text) ?: return null
        val kind = m.groupValues.getOrNull(1).orEmpty()
        val num = m.groupValues.getOrNull(2).orEmpty()
        if (num.isEmpty()) return kind.ifBlank { null }
        return if (kind == "포장") "포장$num" else num
    }

    fun stripPriceSuffix(text: String): String =
        if (priceSuffixRegex != null) text.replace(priceSuffixRegex, "").trim() else text.trim()

    fun isCancelText(text: String): Boolean = cancelRegexCompiled?.containsMatchIn(text) ?: false

    fun isPayText(text: String): Boolean = payRegexCompiled?.containsMatchIn(text) ?: false

    fun closeBtnViewId(pkg: String): String =
        if (selectors.closeBtnIdSuffix.isNotBlank()) "$pkg:id/${selectors.closeBtnIdSuffix}" else ""

    fun orderListViewId(pkg: String): String =
        if (selectors.orderListIdSuffix.isNotBlank()) "$pkg:id/${selectors.orderListIdSuffix}" else ""

    fun toJson(): JSONObject = JSONObject()
        .put("configured", configured)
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
        val EMPTY = PosConfig(configured = false)

        fun fromJsonString(raw: String): PosConfig = fromJson(JSONObject(raw))

        fun fromJson(obj: JSONObject): PosConfig {
            val patsArr = obj.optJSONArray("packagePatterns")
            val pats = if (patsArr != null) {
                (0 until patsArr.length()).mapNotNull { patsArr.optString(it).takeIf { s -> s.isNotBlank() } }
            } else emptyList()

            val w = obj.optJSONObject("windows")
            val r = obj.optJSONObject("regexRules")
            val s = obj.optJSONObject("selectors")
            val d = obj.optJSONObject("dialogRules")
            val o = obj.optJSONObject("orderFlow")
            val rs = obj.optJSONObject("receiptSkip")

            val trigArr = rs?.optJSONArray("triggerTexts")
            val trigs = if (trigArr != null) {
                (0 until trigArr.length()).mapNotNull { trigArr.optString(it).takeIf { x -> x.isNotBlank() } }
            } else emptyList()

            val explicitPkg = obj.optString("explicitPackage", "")
            val hasIdentity = explicitPkg.isNotBlank() || pats.isNotEmpty()
            val configured = obj.optBoolean("configured", hasIdentity)

            return PosConfig(
                configured = configured,
                id = obj.optString("id", "custom-pos").ifBlank { "custom-pos" },
                displayName = obj.optString("displayName", "사용자 지정 포스").ifBlank { "사용자 지정 포스" },
                version = obj.optInt("version", 1),
                explicitPackage = explicitPkg,
                packagePatterns = pats,
                windows = WindowRules(
                    saleClassSuffix = w?.optString("saleClassSuffix", "").orEmpty(),
                    dialogClassContains = w?.optString("dialogClassContains", "").orEmpty()
                ),
                regexRules = RegexRules(
                    tableLabel = r?.optString("tableLabel", "").orEmpty(),
                    amount = r?.optString("amount", "").orEmpty(),
                    itemQty = r?.optString("itemQty", "").orEmpty(),
                    saleTableHeader = r?.optString("saleTableHeader", "").orEmpty(),
                    priceSuffix = r?.optString("priceSuffix", "").orEmpty()
                ),
                selectors = SelectorRules(
                    closeBtnIdSuffix = s?.optString("closeBtnIdSuffix", "").orEmpty(),
                    orderListIdSuffix = s?.optString("orderListIdSuffix", "").orEmpty(),
                    discountBtnText = s?.optString("discountBtnText", "").orEmpty(),
                    serviceBtnText = s?.optString("serviceBtnText", "").orEmpty()
                ),
                dialogRules = DialogRules(
                    cancelDialogKeyword = d?.optString("cancelDialogKeyword", "").orEmpty(),
                    cancelRegex = d?.optString("cancelRegex", "").orEmpty(),
                    payRegex = d?.optString("payRegex", "").orEmpty()
                ),
                orderFlow = OrderFlowRules(
                    submitBtnText = o?.optString("submitBtnText", "").orEmpty(),
                    cardBtnPrimary = o?.optString("cardBtnPrimary", "").orEmpty(),
                    cardBtnSecondary = o?.optString("cardBtnSecondary", "").orEmpty(),
                    optionPopupTitle = o?.optString("optionPopupTitle", "").orEmpty(),
                    cardPromptText = o?.optString("cardPromptText", "").orEmpty(),
                    payBlockedText = o?.optString("payBlockedText", "").orEmpty(),
                    confirmBtnText = o?.optString("confirmBtnText", "").orEmpty()
                ),
                receiptSkip = ReceiptSkipRules(
                    enabled = rs?.optBoolean("enabled", false) ?: false,
                    delaySec = rs?.optInt("delaySec", 5) ?: 5,
                    triggerTexts = trigs,
                    skipBtnText = rs?.optString("skipBtnText", "").orEmpty()
                )
            )
        }
    }
}

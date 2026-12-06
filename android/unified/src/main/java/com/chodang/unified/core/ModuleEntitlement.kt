package com.chodang.unified.core

import org.json.JSONObject

/**
 * 공용 SaaS 4대 모듈 + 외부 LTE 옵션 스위치.
 * (특정 매장 전용 기능은 이 핵심 앱에 포함하지 않고, 추후 Stage 2+ 확장 슬롯으로만 이식합니다.)
 */
data class ModuleEntitlement(
    val serving: Boolean = true,
    val kds: Boolean = true,
    val voice: Boolean = true,
    val tablet: Boolean = true,
    val addonLte: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("serving", serving)
        .put("kds", kds)
        .put("voice", voice)
        .put("tablet", tablet)
        .put("addonLte", addonLte)

    companion object {
        fun fromJson(obj: JSONObject?): ModuleEntitlement {
            if (obj == null) return ModuleEntitlement()
            return ModuleEntitlement(
                serving = obj.optBoolean("serving", true),
                kds = obj.optBoolean("kds", true),
                voice = obj.optBoolean("voice", true),
                tablet = obj.optBoolean("tablet", true),
                addonLte = obj.optBoolean("addonLte", false)
            )
        }
    }
}

/**
 * 추후 매장별 맞춤 확장 기능(예: IoT 설비, 자동 발주 등)을 별도 이식하기 위한 얇은 연결 고리.
 * 1단계 순수 공용 앱에서는 기본 NoOp 구현만 활성화됩니다.
 */
interface StoreExtensionSlot {
    val slotName: String
    fun capabilities(): Map<String, Boolean> = emptyMap()
    fun onEnrichState(stateJson: JSONObject) {}
    fun handleCustomApi(method: String, path: String, body: String): Pair<Int, String>? = null
}

object NoOpExtensionSlot : StoreExtensionSlot {
    override val slotName: String = "public-core"
}

object ExtensionRegistry {
    @Volatile
    var active: StoreExtensionSlot = NoOpExtensionSlot
}

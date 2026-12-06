package com.chodang.unified.core

import android.content.Context

/**
 * pos_config.json 저장·조회·핫리로드 관리자.
 * 최초 실행 시 어떤 포스 규칙도 가정하지 않고 완전 백지 상태(PosConfig.EMPTY)로 시작합니다.
 */
object PosConfigStore {
    @Volatile
    private var cached: PosConfig = PosConfig.EMPTY

    @Volatile
    private var loadedFromContext = false

    fun current(context: Context? = null): PosConfig {
        if (!loadedFromContext && context != null) {
            synchronized(this) {
                if (!loadedFromContext) {
                    loadInitial(context.applicationContext)
                    loadedFromContext = true
                }
            }
        }
        return cached
    }

    fun isConfigured(context: Context? = null): Boolean = current(context).configured

    private fun loadInitial(app: Context) {
        val db = PosLedgerDb.get(app)
        val saved = db.getKv(PosLedgerDb.KV_POS_CONFIG)
        if (saved.isNotBlank()) {
            runCatching { cached = PosConfig.fromJsonString(saved) }
        } else {
            cached = PosConfig.EMPTY
        }
    }

    fun reloadFromJson(context: Context, jsonStr: String): Result<PosConfig> = runCatching {
        val parsed = PosConfig.fromJsonString(jsonStr).copy(configured = true)
        PosLedgerDb.get(context).putKv(PosLedgerDb.KV_POS_CONFIG, parsed.toJson().toString(2))
        cached = parsed
        loadedFromContext = true
        parsed
    }

    fun clearConfig(context: Context): PosConfig {
        PosLedgerDb.get(context).putKv(PosLedgerDb.KV_POS_CONFIG, "")
        cached = PosConfig.EMPTY
        loadedFromContext = true
        return cached
    }
}

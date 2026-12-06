package com.chodang.unified.core

import android.content.Context

/**
 * pos_config.json 저장·조회·핫리로드 관리자.
 * SQLite(PosLedgerDb)에 사용자 커스텀 규칙을 저장하고, 없으면 이지포스 기본 프리셋을 사용합니다.
 */
object PosConfigStore {
    @Volatile
    private var cached: PosConfig = PosConfig()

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

    private fun loadInitial(app: Context) {
        val db = PosLedgerDb.get(app)
        val saved = db.getKv(PosLedgerDb.KV_POS_CONFIG)
        if (saved.isNotBlank()) {
            runCatching { cached = PosConfig.fromJsonString(saved) }
            return
        }
        val preset = runCatching {
            app.assets.open("presets/pos_config_easypos.json").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (!preset.isNullOrBlank()) {
            runCatching {
                cached = PosConfig.fromJsonString(preset)
                db.putKv(PosLedgerDb.KV_POS_CONFIG, cached.toJson().toString(2))
            }
        }
    }

    fun reloadFromJson(context: Context, jsonStr: String): Result<PosConfig> = runCatching {
        val parsed = PosConfig.fromJsonString(jsonStr)
        PosLedgerDb.get(context).putKv(PosLedgerDb.KV_POS_CONFIG, parsed.toJson().toString(2))
        cached = parsed
        loadedFromContext = true
        parsed
    }

    fun resetToEasyPosPreset(context: Context): PosConfig {
        val preset = runCatching {
            context.assets.open("presets/pos_config_easypos.json").bufferedReader().use { it.readText() }
        }.getOrNull()
        val cfg = if (!preset.isNullOrBlank()) PosConfig.fromJsonString(preset) else PosConfig()
        PosLedgerDb.get(context).putKv(PosLedgerDb.KV_POS_CONFIG, cfg.toJson().toString(2))
        cached = cfg
        loadedFromContext = true
        return cfg
    }
}

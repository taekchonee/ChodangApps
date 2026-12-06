package com.chodang.unified.scout

import android.content.Context
import com.chodang.unified.core.PosLedgerDb
import org.json.JSONObject

/**
 * 선발대가 촬영한 스테이지별 UI 스냅샷(tables / order / payment)을 SQLite에 보관하고
 * 무료 로컬 분석 리포트를 생성합니다.
 */
object PosScoutStore {
    private const val KV_SCOUT_SESSION = "scout_session_json"

    @Synchronized
    fun saveStage(context: Context, snapshot: ScoutStageSnapshot): ScoutReport {
        val db = PosLedgerDb.get(context)
        val map = loadMap(db).toMutableMap()
        map[snapshot.stage] = snapshot
        saveMap(db, map)
        return PosScoutAnalyzer.analyze(map)
    }

    @Synchronized
    fun getReport(context: Context): ScoutReport {
        val db = PosLedgerDb.get(context)
        return PosScoutAnalyzer.analyze(loadMap(db))
    }

    @Synchronized
    fun getSessionJson(context: Context): JSONObject {
        val db = PosLedgerDb.get(context)
        val map = loadMap(db)
        val stagesObj = JSONObject()
        map.forEach { (k, v) -> stagesObj.put(k, v.toJson()) }
        return JSONObject()
            .put("stages", stagesObj)
            .put("report", PosScoutAnalyzer.analyze(map).toJson())
    }

    @Synchronized
    fun clear(context: Context) {
        PosLedgerDb.get(context).putKv(KV_SCOUT_SESSION, "")
    }

    private fun loadMap(db: PosLedgerDb): Map<String, ScoutStageSnapshot> {
        val raw = db.getKv(KV_SCOUT_SESSION)
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, ScoutStageSnapshot>()
        runCatching {
            val o = JSONObject(raw)
            o.keys().forEach { k ->
                o.optJSONObject(k)?.let { stageObj ->
                    out[k] = ScoutStageSnapshot.fromJson(stageObj)
                }
            }
        }
        return out
    }

    private fun saveMap(db: PosLedgerDb, map: Map<String, ScoutStageSnapshot>) {
        val root = JSONObject()
        map.forEach { (k, v) -> root.put(k, v.toJson()) }
        db.putKv(KV_SCOUT_SESSION, root.toString())
    }
}

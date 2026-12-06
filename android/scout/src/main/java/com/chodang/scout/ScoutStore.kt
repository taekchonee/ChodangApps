package com.chodang.scout

import android.content.Context
import org.json.JSONObject

class ScoutStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("scout_prefs", Context.MODE_PRIVATE)

    var pendingAutoScout: Boolean
        get() = prefs.getBoolean("pending_auto_scout", false)
        set(v) { prefs.edit().putBoolean("pending_auto_scout", v).apply() }

    var devUpdateUrl: String
        get() = prefs.getString("dev_update_url", "").orEmpty()
        set(v) { prefs.edit().putString("dev_update_url", v.trim()).apply() }

    @Synchronized
    fun saveStage(snapshot: ScoutStageSnapshot): ScoutReport {
        val map = loadMap().toMutableMap()
        map[snapshot.stage] = snapshot
        val root = JSONObject()
        map.forEach { (k, v) -> root.put(k, v.toJson()) }
        prefs.edit().putString("session_json", root.toString()).apply()
        return ScoutAnalyzer.analyze(map)
    }

    @Synchronized
    fun getReport(): ScoutReport = ScoutAnalyzer.analyze(loadMap())

    @Synchronized
    fun getSessionJson(): JSONObject {
        val map = loadMap()
        val stages = JSONObject()
        map.forEach { (k, v) -> stages.put(k, v.toJson()) }
        return JSONObject()
            .put("stages", stages)
            .put("report", ScoutAnalyzer.analyze(map).toJson())
    }

    @Synchronized
    fun clearSession() {
        prefs.edit().remove("session_json").apply()
    }

    private fun loadMap(): Map<String, ScoutStageSnapshot> {
        val raw = prefs.getString("session_json", "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, ScoutStageSnapshot>()
        runCatching {
            val o = JSONObject(raw)
            o.keys().forEach { k ->
                o.optJSONObject(k)?.let { out[k] = ScoutStageSnapshot.fromJson(it) }
            }
        }
        return out
    }
}

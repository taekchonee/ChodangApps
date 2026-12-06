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

    var webServerUrl: String
        get() = prefs.getString("web_server_url", "").orEmpty()
        set(v) { prefs.edit().putString("web_server_url", v.trim()).apply() }

    var pairingCode: String
        get() = prefs.getString("pairing_code", "").orEmpty()
        set(v) { prefs.edit().putString("pairing_code", v.trim().uppercase()).apply() }

    /**
     * 클립보드 문자열(웹 URL/?code=CD-XXXX 또는 CD-XXXX 코드)에서 서버 주소와 연결 코드를 자동 추출·저장한다.
     */
    fun saveFromClipboard(raw: String): Boolean {
        val parsed = parseClipboardLink(raw) ?: return false
        val (baseUrl, code) = parsed
        if (baseUrl.isNotBlank()) webServerUrl = baseUrl
        if (code.isNotBlank()) pairingCode = code
        return true
    }

    companion object {
        private val URL_WITH_CODE_RE = Regex(
            "(https?://[^/\\s]+(?::\\d+)?)(?:/[^\\s]*)?[?&]code=(CD-[A-Z0-9]{4,8})",
            RegexOption.IGNORE_CASE
        )
        private val CODE_ONLY_RE = Regex("\\b(CD-[A-Z0-9]{4,8})\\b", RegexOption.IGNORE_CASE)

        fun parseClipboardLink(raw: String): Pair<String, String>? {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return null
            URL_WITH_CODE_RE.find(trimmed)?.let { m ->
                val base = m.groupValues[1].trimEnd('/')
                val code = m.groupValues[2].uppercase()
                return base to code
            }
            CODE_ONLY_RE.find(trimmed)?.let { m ->
                return "" to m.groupValues[1].uppercase()
            }
            return null
        }
    }

    /**
     * 웹 서버 주소가 아직 없으면 이미 저장된 개발 업데이트 주소의 호스트에서 :3000 을 자동 추론한다.
     */
    fun suggestedWebServerUrl(): String {
        if (webServerUrl.isNotBlank()) return webServerUrl
        val raw = devUpdateUrl.trim()
        if (raw.isBlank()) return ""
        val withScheme = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
        return runCatching {
            val host = java.net.URI(withScheme).host.orEmpty()
            if (host.isNotBlank()) "http://$host:3000" else ""
        }.getOrDefault("")
    }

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

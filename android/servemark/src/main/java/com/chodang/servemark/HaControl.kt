package com.chodang.servemark

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 홈어시스턴트(http://192.168.0.45) 매장 기기 제어 허브.
 * - 실행: HA 인증 토큰 없이 local_only 웹훅(chodang_ha_ctrl) 호출
 * - 상태 조회: SharedPreferences("ha_ctrl")의 ha_token 이 설정된 경우 /api/states 실시간 조회 (5초 캐시),
 *   토큰 미설정 시 마지막 제어 기준 낙관적 상태 표시(오류 없음).
 */
class HaControl(context: Context) {

    companion object {
        private const val HA_BASE = "http://192.168.0.45"
        private const val WEBHOOK_URL = "$HA_BASE/api/webhook/chodang_ha_ctrl"
        private const val CACHE_TTL_MS = 5_000L

        const val AC_ENTRANCE = "climate.maejang_siseutem_eeokeon_ceonjanghyeong_ibgujjog"
        const val AC_INNER = "climate.maejang_siseutem_eeokeon_ceonjanghyeong_anjjog"
        const val SW_HOOD = "switch.maejang_hudeuseuwici"
        const val SW_NOODLE = "switch.maejang_nudeulrobo_cadangi"
        const val SW_HEATER_SUJEO = "switch.relki_1_sujeo_mul"
        const val SW_HEATER_TEA = "switch.relki_2_dunggulre"
        const val SCRIPT_DISHWASHER = "script.chodang_dishwasher_toggle"

        val HALL_LIGHTS = listOf(
            "switch.maejang_maeibdeung_ibgujjog",
            "switch.maejang_maeibdeung_anjjog",
            "switch.maejang_ganjeobdeung",
            "switch.maejang_byeogdeung",
            "switch.geoul",
            "switch.maejang_hwajangsilbogdo",
            "switch.maejang_namjahwajangsil_jomyeong",
            "switch.maejang_yeojahwajangsil_jomyeong",
        )

        val SIGN_SWITCHES = listOf(
            "switch.maejang_codangyeban_ganpan",
            "switch.maejang_doroibgu_ganpan",
            "switch.maejang_ganpan_mulri",
            "switch.maejang_ojingeodeung",
        )

        private val VALID_AC_MODES = setOf("cool", "heat", "fan_only", "dry", "auto", "off")
        private val VALID_FAN_MODES = setOf("low", "medium", "high", "auto")
        private val VALID_HEATER_MODES = setOf("off", "sujeo", "tea")
    }

    private val prefs = context.applicationContext.getSharedPreferences("ha_ctrl", Context.MODE_PRIVATE)
    private val lock = Object()
    private var cacheAt = 0L
    private var liveMap: Map<String, JSONObject> = emptyMap()
    private var lastFetchOk = false

    // 토큰 미설정 시에도 버튼 반응이 바로 보이도록 유지하는 낙관적 상태
    private var optAcEntranceOn = false
    private var optAcInnerOn = false
    private var optAcMode = "cool"
    private var optAcTemp = 23
    private var optAcFan = "auto"
    private var optHoodOn = false
    private var optNoodleOn = false
    private var optLightsOnCount = 0
    private var optSignsOnCount = 0
    private var optHeaterMode = "off"
    private var optHeaterLast = "tea"
    private var dishUntilMs = 0L

    fun setToken(raw: String): Boolean {
        val tok = raw.trim().removePrefix("Bearer ").trim()
        synchronized(lock) {
            if (tok.isEmpty()) prefs.edit().remove("ha_token").apply()
            else prefs.edit().putString("ha_token", tok).apply()
            cacheAt = 0L
        }
        return true
    }

    fun hasToken(): Boolean = prefs.getString("ha_token", "").orEmpty().isNotBlank()

    private fun refreshIfNeeded() {
        val tok = prefs.getString("ha_token", "").orEmpty().trim()
        if (tok.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now - cacheAt < CACHE_TTL_MS && liveMap.isNotEmpty()) return
        }
        val fetched = runCatching {
            val conn = (URL("$HA_BASE/api/states").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $tok")
                connectTimeout = 2000
                readTimeout = 2500
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val arr = JSONArray(conn.inputStream.bufferedReader(Charsets.UTF_8).readText())
                val map = HashMap<String, JSONObject>()
                val want = buildSet {
                    add(AC_ENTRANCE); add(AC_INNER)
                    add(SW_HOOD); add(SW_NOODLE); add(SW_HEATER_SUJEO); add(SW_HEATER_TEA); add(SCRIPT_DISHWASHER)
                    addAll(HALL_LIGHTS); addAll(SIGN_SWITCHES)
                }
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("entity_id")
                    if (id in want) map[id] = o
                }
                map
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        synchronized(lock) {
            if (fetched != null) {
                liveMap = fetched
                cacheAt = System.currentTimeMillis()
                lastFetchOk = true
                syncOptimisticFromLive(fetched)
            } else {
                lastFetchOk = false
            }
        }
    }

    private fun syncOptimisticFromLive(m: Map<String, JSONObject>) {
        m[AC_ENTRANCE]?.let {
            val st = it.optString("state", "off")
            optAcEntranceOn = st != "off" && st != "unavailable"
            if (optAcEntranceOn) optAcMode = st
            val a = it.optJSONObject("attributes")
            if (a != null) {
                if (a.has("temperature")) optAcTemp = a.optDouble("temperature", optAcTemp.toDouble()).toInt().coerceIn(16, 30)
                a.optString("fan_mode").takeIf { f -> f.isNotEmpty() }?.let { f -> optAcFan = f }
            }
        }
        m[AC_INNER]?.let {
            val st = it.optString("state", "off")
            optAcInnerOn = st != "off" && st != "unavailable"
            if (!optAcEntranceOn && optAcInnerOn) optAcMode = st
        }
        m[SW_HOOD]?.let { optHoodOn = it.optString("state") == "on" }
        m[SW_NOODLE]?.let { optNoodleOn = it.optString("state") == "on" }
        val hSujeo = m[SW_HEATER_SUJEO]?.optString("state") == "on"
        val hTea = m[SW_HEATER_TEA]?.optString("state") == "on"
        when {
            hTea && !hSujeo -> { optHeaterMode = "tea"; optHeaterLast = "tea" }
            hSujeo && !hTea -> { optHeaterMode = "sujeo"; optHeaterLast = "sujeo" }
            else -> optHeaterMode = "off"
        }
        optLightsOnCount = HALL_LIGHTS.count { id -> m[id]?.optString("state") == "on" }
        optSignsOnCount = SIGN_SWITCHES.count { id -> m[id]?.optString("state") == "on" }
    }

    private fun acUnitJson(entityId: String, fallbackOn: Boolean, m: Map<String, JSONObject>): JSONObject {
        val o = m[entityId]
        val a = o?.optJSONObject("attributes")
        val st = o?.optString("state") ?: if (fallbackOn) optAcMode else "off"
        val on = if (o != null) st != "off" && st != "unavailable" else fallbackOn
        val cur = a?.opt("current_temperature")?.toString()?.toDoubleOrNull()?.toInt()
        val tgt = a?.opt("temperature")?.toString()?.toDoubleOrNull()?.toInt() ?: optAcTemp
        val fan = a?.optString("fan_mode").orEmpty().ifEmpty { optAcFan }
        return JSONObject()
            .put("entityId", entityId)
            .put("on", on)
            .put("mode", if (on) st else "off")
            .put("curTemp", cur ?: JSONObject.NULL)
            .put("targetTemp", tgt)
            .put("fanMode", fan)
    }

    fun stateJson(rawRole: String): String {
        val role = normRole(rawRole)
        refreshIfNeeded()
        return synchronized(lock) {
            val now = System.currentTimeMillis()
            val tokReady = hasToken()
            val m = liveMap
            val root = JSONObject()
                .put("ok", true)
                .put("role", role)
                .put("tokenReady", tokReady)
                .put("live", tokReady && lastFetchOk)

            if (role == "server" || role == "owner") {
                val ent = acUnitJson(AC_ENTRANCE, optAcEntranceOn, m)
                val inn = acUnitJson(AC_INNER, optAcInnerOn, m)
                val sharedMode = when {
                    ent.optBoolean("on") -> ent.optString("mode", optAcMode)
                    inn.optBoolean("on") -> inn.optString("mode", optAcMode)
                    else -> optAcMode
                }
                root.put(
                    "ac",
                    JSONObject()
                        .put("entrance", ent)
                        .put("inner", inn)
                        .put("mode", sharedMode)
                        .put("targetTemp", if (ent.optBoolean("on")) ent.optInt("targetTemp", optAcTemp) else inn.optInt("targetTemp", optAcTemp))
                        .put("fanMode", if (ent.optBoolean("on")) ent.optString("fanMode", optAcFan) else inn.optString("fanMode", optAcFan))
                )
            }

            if (role == "staff" || role == "owner") {
                val hoodOn = m[SW_HOOD]?.let { it.optString("state") == "on" } ?: optHoodOn
                val noodleOn = m[SW_NOODLE]?.let { it.optString("state") == "on" } ?: optNoodleOn
                val dishOn = m[SCRIPT_DISHWASHER]?.optString("state") == "on" || dishUntilMs > now
                root.put(
                    "kitchen",
                    JSONObject()
                        .put("hood", hoodOn)
                        .put("noodle", noodleOn)
                        .put("dishwasherRunning", dishOn)
                )
            }

            if (role == "owner") {
                val lOn = if (m.isNotEmpty()) HALL_LIGHTS.count { m[it]?.optString("state") == "on" } else optLightsOnCount
                val sOn = if (m.isNotEmpty()) SIGN_SWITCHES.count { m[it]?.optString("state") == "on" } else optSignsOnCount
                root.put(
                    "groups",
                    JSONObject()
                        .put("lightsOn", lOn)
                        .put("lightsTotal", HALL_LIGHTS.size)
                        .put("signsOn", sOn)
                        .put("signsTotal", SIGN_SWITCHES.size)
                )
                val hMode = if (m.containsKey(SW_HEATER_SUJEO) || m.containsKey(SW_HEATER_TEA)) {
                    val hS = m[SW_HEATER_SUJEO]?.optString("state") == "on"
                    val hT = m[SW_HEATER_TEA]?.optString("state") == "on"
                    when {
                        hT && !hS -> "tea"
                        hS && !hT -> "sujeo"
                        else -> "off"
                    }
                } else optHeaterMode
                root.put(
                    "heater",
                    JSONObject()
                        .put("on", hMode != "off")
                        .put("mode", hMode)
                        .put("lastTarget", optHeaterLast)
                )
            }

            root.toString()
        }
    }

    fun execute(rawRole: String, rawBody: String): JSONObject {
        val role = normRole(rawRole)
        val req = runCatching { JSONObject(rawBody) }.getOrNull()
            ?: return JSONObject().put("ok", false).put("error", "잘못된 요청 형식입니다.")
        val op = req.optString("op").trim()
        if (!isAllowed(role, op)) {
            return JSONObject().put("ok", false).put("error", "이 모드에서는 제어 권한이 없습니다.")
        }

        val payload = JSONObject().put("op", op)
        val logLabel: String
        when (op) {
            "ac_mode" -> {
                val mode = req.optString("mode").trim()
                if (mode !in VALID_AC_MODES) return err("지원하지 않는 운전 모드입니다.")
                val targets = sanitizeAcTargets(req.optJSONArray("targets"))
                payload.put("targets", JSONArray(targets)).put("mode", mode)
                logLabel = "에어컨 모드 → $mode"
            }
            "ac_temp" -> {
                val temp = req.optInt("temp", -1)
                if (temp !in 16..30) return err("온도는 16~30도 사이만 설정할 수 있습니다.")
                val targets = sanitizeAcTargets(req.optJSONArray("targets"))
                payload.put("targets", JSONArray(targets)).put("temp", temp)
                logLabel = "에어컨 온도 → ${temp}°"
            }
            "ac_fan" -> {
                val fan = req.optString("fan").trim()
                if (fan !in VALID_FAN_MODES) return err("지원하지 않는 풍량입니다.")
                val targets = sanitizeAcTargets(req.optJSONArray("targets"))
                payload.put("targets", JSONArray(targets)).put("fan", fan)
                logLabel = "에어컨 풍량 → $fan"
            }
            "ac_power" -> {
                val eid = req.optString("entity_id").trim()
                if (eid != AC_ENTRANCE && eid != AC_INNER) return err("허용되지 않은 에어컨 기기입니다.")
                val on = req.optBoolean("on", false)
                payload.put("entity_id", eid).put("on", on)
                logLabel = (if (eid == AC_ENTRANCE) "입구쪽 에어컨 " else "안쪽 에어컨 ") + (if (on) "켜기" else "끄기")
            }
            "switch_set" -> {
                val eid = req.optString("entity_id").trim()
                if (eid != SW_HOOD && eid != SW_NOODLE) return err("허용되지 않은 주방 기기입니다.")
                val on = req.optBoolean("on", false)
                payload.put("entity_id", eid).put("on", on)
                logLabel = (if (eid == SW_HOOD) "후드스위치 " else "누들로보 차단기 ") + (if (on) "켜기" else "끄기")
            }
            "dishwasher_toggle" -> {
                logLabel = "식세기 전원·대기 루틴 실행"
            }
            "group_lights" -> {
                val on = req.optBoolean("on", false)
                payload.put("on", on)
                logLabel = "홀+화장실 조명 전체 " + (if (on) "켜기" else "끄기")
            }
            "group_signs" -> {
                val on = req.optBoolean("on", false)
                payload.put("on", on)
                logLabel = "간판 전체 " + (if (on) "켜기" else "끄기")
            }
            "heater_set" -> {
                val mode = req.optString("mode").trim()
                if (mode !in VALID_HEATER_MODES) return err("잘못된 온수기 모드입니다.")
                payload.put("mode", mode)
                logLabel = when (mode) {
                    "sujeo" -> "온수기 수저물 가열"
                    "tea" -> "온수기 둥굴레차 가열"
                    else -> "온수기 끄기"
                }
            }
            else -> return err("알 수 없는 제어 명령입니다.")
        }

        val sent = postWebhook(payload)
        if (!sent) {
            Diag.add("HA 제어 실패($role): $logLabel")
            return err("홈어시스턴트와 통신하지 못했습니다.")
        }

        applyOptimistic(op, payload)
        Diag.add("HA 제어($role): $logLabel")
        return JSONObject().put("ok", true).put("label", logLabel)
    }

    private fun applyOptimistic(op: String, p: JSONObject) {
        synchronized(lock) {
            cacheAt = 0L
            when (op) {
                "ac_mode" -> {
                    val m = p.optString("mode")
                    val on = m != "off"
                    if (on) optAcMode = m
                    val arr = p.optJSONArray("targets")
                    for (i in 0 until (arr?.length() ?: 0)) {
                        when (arr?.optString(i)) {
                            AC_ENTRANCE -> optAcEntranceOn = on
                            AC_INNER -> optAcInnerOn = on
                        }
                    }
                }
                "ac_temp" -> optAcTemp = p.optInt("temp", optAcTemp).coerceIn(16, 30)
                "ac_fan" -> optAcFan = p.optString("fan", optAcFan)
                "ac_power" -> {
                    val on = p.optBoolean("on")
                    when (p.optString("entity_id")) {
                        AC_ENTRANCE -> optAcEntranceOn = on
                        AC_INNER -> optAcInnerOn = on
                    }
                }
                "switch_set" -> {
                    val on = p.optBoolean("on")
                    when (p.optString("entity_id")) {
                        SW_HOOD -> optHoodOn = on
                        SW_NOODLE -> optNoodleOn = on
                    }
                }
                "dishwasher_toggle" -> dishUntilMs = System.currentTimeMillis() + 12_000L
                "group_lights" -> optLightsOnCount = if (p.optBoolean("on")) HALL_LIGHTS.size else 0
                "group_signs" -> optSignsOnCount = if (p.optBoolean("on")) SIGN_SWITCHES.size else 0
                "heater_set" -> {
                    val m = p.optString("mode", "off")
                    optHeaterMode = m
                    if (m == "sujeo" || m == "tea") optHeaterLast = m
                }
            }
        }
    }

    private fun postWebhook(payload: JSONObject): Boolean = runCatching {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL(WEBHOOK_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setFixedLengthStreamingMode(bytes.size)
            connectTimeout = 2500
            readTimeout = 3500
        }
        try {
            conn.outputStream.use { it.write(bytes); it.flush() }
            conn.responseCode in 200..299
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun sanitizeAcTargets(arr: JSONArray?): List<String> {
        val out = mutableListOf<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if ((id == AC_ENTRANCE || id == AC_INNER) && id !in out) out += id
            }
        }
        return if (out.isEmpty()) listOf(AC_ENTRANCE, AC_INNER) else out
    }

    private fun isAllowed(role: String, op: String): Boolean = when (role) {
        "owner" -> op in setOf("ac_mode", "ac_temp", "ac_fan", "ac_power", "switch_set", "dishwasher_toggle", "group_lights", "group_signs", "heater_set")
        "server" -> op in setOf("ac_mode", "ac_temp", "ac_fan", "ac_power")
        "staff" -> op in setOf("switch_set", "dishwasher_toggle")
        else -> false
    }

    private fun normRole(raw: String): String = when (raw.trim().lowercase()) {
        "owner", "server", "staff" -> raw.trim().lowercase()
        else -> "staff"
    }

    private fun err(msg: String) = JSONObject().put("ok", false).put("error", msg)
}

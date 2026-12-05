package com.chodang.servemark

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 포스기 교체·재설치 대비 핵심 설정 백업 및 복원.
 * (당일 매출·국 바트·로그·임시 캐시는 제외하고 장기 설정·배치·이름만 저장)
 */
object BackupManager {

    fun exportJson(ctx: Context): JSONObject {
        val app = ctx.applicationContext
        val root = JSONObject()
            .put("version", 1)
            .put("app", "servemark")
            .put("exportedAt", System.currentTimeMillis())

        val phoneNames = JSONObject()
        app.getSharedPreferences("phone_names", Context.MODE_PRIVATE).all.forEach { (k, v) ->
            if (v != null) phoneNames.put(k, v.toString())
        }
        root.put("phone_names", phoneNames)

        val todosSp = app.getSharedPreferences("todos", Context.MODE_PRIVATE)
        root.put("todos", JSONObject()
            .put("items", todosSp.getString("items", "[]") ?: "[]")
            .put("schedules", todosSp.getString("schedules", "[]") ?: "[]")
            .put("notice", todosSp.getString("notice", "") ?: "")
            .put("notice_at", todosSp.getLong("notice_at", 0L)))

        val marksSp = app.getSharedPreferences("marks", Context.MODE_PRIVATE)
        root.put("marks", JSONObject()
            .put("menu_shorts", marksSp.getString("menu_shorts", "") ?: "")
            .put("tts_rate", marksSp.getFloat("tts_rate", 1.2f).toDouble())
            .put("announce_menu", marksSp.getBoolean("announce_menu", false))
            .put("receipt_skip_sec", marksSp.getInt("receipt_skip_sec", 5))
            .put("target", marksSp.getString("target", "") ?: "")
            .put("diag", marksSp.getBoolean("diag", false)))

        val pinSp = app.getSharedPreferences("owner_pin", Context.MODE_PRIVATE)
        root.put("owner_pin", JSONObject()
            .put("salt", pinSp.getString("salt", "") ?: "")
            .put("hash", pinSp.getString("hash", "") ?: ""))

        val annSp = app.getSharedPreferences("announce", Context.MODE_PRIVATE)
        root.put("announce", JSONObject().put("on", annSp.getBoolean("on", true)))

        val tabSp = app.getSharedPreferences("tablet", Context.MODE_PRIVATE)
        root.put("tablet", JSONObject()
            .put("slots", tabSp.getString("slots", "[]") ?: "[]")
            .put("settings", tabSp.getString("settings", "{}") ?: "{}")
            .put("soldOut", tabSp.getString("soldOut", "[]") ?: "[]")
            .put("daily", tabSp.getString("daily", "{}") ?: "{}")
            .put("mpb", tabSp.getFloat("mpb", 0f).toDouble()))

        val floorFile = File(app.filesDir, "floor_layout.json")
        if (floorFile.exists()) {
            runCatching { root.put("floor_layout", JSONArray(floorFile.readText())) }
        }
        return root
    }

    fun importJson(ctx: Context, raw: String): Pair<Boolean, String> {
        val root = runCatching { JSONObject(raw) }.getOrNull()
            ?: return false to "올바른 백업 파일(JSON)이 아니에요."
        if (root.optInt("version", 0) != 1 || root.optString("app") != "servemark") {
            return false to "서빙매니저 백업 파일 형식이 맞지 않아요."
        }
        val app = ctx.applicationContext
        var restored = 0

        root.optJSONObject("phone_names")?.let { pn ->
            val ed = app.getSharedPreferences("phone_names", Context.MODE_PRIVATE).edit().clear()
            pn.keys().forEach { k -> ed.putString(k, pn.optString(k)) }
            ed.apply()
            restored++
        }
        root.optJSONObject("todos")?.let { td ->
            app.getSharedPreferences("todos", Context.MODE_PRIVATE).edit()
                .putString("items", td.optString("items", "[]"))
                .putString("schedules", td.optString("schedules", "[]"))
                .putString("notice", td.optString("notice", ""))
                .putLong("notice_at", td.optLong("notice_at", 0L))
                .apply()
            restored++
        }
        root.optJSONObject("marks")?.let { mk ->
            app.getSharedPreferences("marks", Context.MODE_PRIVATE).edit()
                .putString("menu_shorts", mk.optString("menu_shorts", ""))
                .putFloat("tts_rate", mk.optDouble("tts_rate", 1.2).toFloat().coerceIn(0.5f, 2.0f))
                .putBoolean("announce_menu", mk.optBoolean("announce_menu", false))
                .putInt("receipt_skip_sec", mk.optInt("receipt_skip_sec", 5).coerceIn(0, 30))
                .putString("target", mk.optString("target", ""))
                .putBoolean("diag", mk.optBoolean("diag", false))
                .apply()
            restored++
        }
        root.optJSONObject("owner_pin")?.let { pin ->
            val h = pin.optString("hash", "")
            val slt = pin.optString("salt", "")
            if (h.isNotEmpty() && slt.isNotEmpty()) {
                app.getSharedPreferences("owner_pin", Context.MODE_PRIVATE).edit()
                    .putString("salt", slt).putString("hash", h)
                    .putInt("fails", 0).putLong("lockUntil", 0L).apply()
                restored++
            }
        }
        root.optJSONObject("announce")?.let { ann ->
            app.getSharedPreferences("announce", Context.MODE_PRIVATE).edit()
                .putBoolean("on", ann.optBoolean("on", true)).apply()
            restored++
        }
        root.optJSONObject("tablet")?.let { tb ->
            app.getSharedPreferences("tablet", Context.MODE_PRIVATE).edit()
                .putString("slots", tb.optString("slots", "[]"))
                .putString("settings", tb.optString("settings", "{}"))
                .putString("soldOut", tb.optString("soldOut", "[]"))
                .putString("daily", tb.optString("daily", "{}"))
                .putFloat("mpb", tb.optDouble("mpb", 0.0).toFloat())
                .apply()
            restored++
        }
        root.optJSONArray("floor_layout")?.let { fl ->
            runCatching {
                File(app.filesDir, "floor_layout.json").writeText(fl.toString())
                restored++
            }
        }
        Diag.add("설정 백업 복원 완료 (${restored}개 항목)")
        return true to "복원 완료! 포스기의 서빙매니저 앱을 한 번 껐다 켜면 새 설정이 반영됩니다."
    }
}

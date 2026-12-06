package com.chodang.unified.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 매장별 동적 메뉴판 카탈로그 (음성인식·주방 KDS·태블릿 주문 공용).
 * 하드코딩된 특정 매장 메뉴 대신 SQLite 및 presets/default_menu.json 에서 읽습니다.
 */
data class MenuItemSpec(
    val id: String,
    val name: String,
    val posName: String,
    val price: Int,
    val desc: String = "",
    val extra: Boolean = false,
    val low: Boolean = false,
    val batch: Boolean = false,
    val aliases: List<String> = emptyList()
)

data class MenuCatalog(
    val storeTitle: String,
    val delayNoticeMin: Int,
    val categories: JSONArray,
    val items: List<MenuItemSpec>,
    val quickRequests: List<String>,
    val rawJson: JSONObject
) {
    val extraNames: List<String> get() = items.filter { it.extra }.map { it.name }
    val lowNames: List<String> get() = items.filter { it.low }.map { it.name }
    val batchNames: List<String> get() = items.filter { it.batch }.map { it.name }

    companion object {
        fun fromJson(obj: JSONObject): MenuCatalog {
            val cats = obj.optJSONArray("categories") ?: JSONArray()
            val list = mutableListOf<MenuItemSpec>()
            for (i in 0 until cats.length()) {
                val cat = cats.optJSONObject(i) ?: continue
                val arr = cat.optJSONArray("items") ?: continue
                for (j in 0 until arr.length()) {
                    val it = arr.optJSONObject(j) ?: continue
                    val name = it.optString("name").trim()
                    if (name.isEmpty()) continue
                    val al = mutableListOf<String>()
                    it.optJSONArray("aliases")?.let { a ->
                        for (k in 0 until a.length()) {
                            a.optString(k).trim().takeIf { s -> s.isNotEmpty() }?.let { al += it }
                        }
                    }
                    list += MenuItemSpec(
                        id = it.optString("id", "item_${i}_$j"),
                        name = name,
                        posName = it.optString("posName", name).ifBlank { name },
                        price = it.optInt("price", 0),
                        desc = it.optString("desc", ""),
                        extra = it.optBoolean("extra", false),
                        low = it.optBoolean("low", false),
                        batch = it.optBoolean("batch", false),
                        aliases = al
                    )
                }
            }
            val reqs = mutableListOf<String>()
            obj.optJSONArray("quickRequests")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { reqs += it }
                }
            }
            return MenuCatalog(
                storeTitle = obj.optString("storeTitle", "스마트 매장 메뉴판"),
                delayNoticeMin = obj.optInt("delayNoticeMin", 20),
                categories = cats,
                items = list,
                quickRequests = reqs,
                rawJson = obj
            )
        }
    }
}

object MenuCatalogStore {
    @Volatile
    private var cached: MenuCatalog? = null

    fun current(context: Context): MenuCatalog {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val db = PosLedgerDb.get(context)
            val saved = db.getKv(PosLedgerDb.KV_MENU_CATALOG)
            val jsonStr = if (saved.isNotBlank()) saved else loadPreset(context)
            val catalog = runCatching { MenuCatalog.fromJson(JSONObject(jsonStr)) }
                .getOrElse { MenuCatalog.fromJson(JSONObject(loadPreset(context))) }
            if (saved.isBlank() && jsonStr.isNotBlank()) {
                db.putKv(PosLedgerDb.KV_MENU_CATALOG, jsonStr)
            }
            cached = catalog
            return catalog
        }
    }

    fun update(context: Context, jsonStr: String): Result<MenuCatalog> = runCatching {
        val parsed = MenuCatalog.fromJson(JSONObject(jsonStr))
        PosLedgerDb.get(context).putKv(PosLedgerDb.KV_MENU_CATALOG, parsed.rawJson.toString(2))
        cached = parsed
        parsed
    }

    private fun loadPreset(context: Context): String = runCatching {
        context.assets.open("presets/default_menu.json").bufferedReader().use { it.readText() }
    }.getOrDefault("""{"storeTitle":"스마트 매장 메뉴판","categories":[],"quickRequests":[]}""")
}

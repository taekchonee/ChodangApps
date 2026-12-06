package com.chodang.unified.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 통합 2세대 단일 SQLite 장부 (pos_ledger.db, WAL 모드).
 * 기존 10여 개 SharedPreferences/JSON 분산 저장을 한 곳으로 통합합니다.
 */
class PosLedgerDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS kitchen_tickets (
                id INTEGER PRIMARY KEY,
                table_name TEXT NOT NULL,
                kind TEXT NOT NULL,
                items_json TEXT NOT NULL,
                adds_json TEXT NOT NULL,
                cancelled_json TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                cooked_at INTEGER NOT NULL DEFAULT 0,
                served_at INTEGER NOT NULL DEFAULT 0,
                voided_at INTEGER NOT NULL DEFAULT 0,
                cancel_at INTEGER NOT NULL DEFAULT 0,
                prepaid INTEGER NOT NULL DEFAULT 0,
                moved_from TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS serve_marks (
                table_name TEXT PRIMARY KEY,
                marked INTEGER NOT NULL DEFAULT 0,
                prepaid INTEGER NOT NULL DEFAULT 0,
                order_since INTEGER NOT NULL DEFAULT 0,
                amount INTEGER NOT NULL DEFAULT 0,
                priority_at INTEGER NOT NULL DEFAULT 0,
                memo TEXT NOT NULL DEFAULT '',
                work_day TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tablet_orders (
                id TEXT PRIMARY KEY,
                table_name TEXT NOT NULL,
                slot INTEGER NOT NULL DEFAULT 1,
                status TEXT NOT NULL,
                lines_json TEXT NOT NULL,
                requests_json TEXT NOT NULL,
                reason TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS floor_layout (
                table_name TEXT PRIMARY KEY,
                x REAL NOT NULL,
                y REAL NOT NULL,
                w REAL NOT NULL,
                h REAL NOT NULL,
                zone TEXT NOT NULL DEFAULT 'main'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS store_todos (
                id TEXT PRIMARY KEY,
                text TEXT NOT NULL,
                done INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                done_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS store_notices (
                id INTEGER PRIMARY KEY,
                message TEXT NOT NULL,
                author TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                role TEXT NOT NULL,
                sub_role TEXT NOT NULL DEFAULT '',
                ip TEXT NOT NULL DEFAULT '',
                last_seen INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS app_kv (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun getKv(key: String, default: String = ""): String {
        readableDatabase.rawQuery("SELECT v FROM app_kv WHERE k = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: default
        }
        return default
    }

    fun putKv(key: String, value: String) {
        val cv = ContentValues().apply {
            put("k", key)
            put("v", value)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("app_kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getEntitlement(): ModuleEntitlement {
        val raw = getKv(KV_MODULES)
        if (raw.isBlank()) return ModuleEntitlement()
        return runCatching { ModuleEntitlement.fromJson(JSONObject(raw)) }.getOrDefault(ModuleEntitlement())
    }

    fun setEntitlement(entitlement: ModuleEntitlement) {
        putKv(KV_MODULES, entitlement.toJson().toString())
    }

    fun getNotice(): JSONObject {
        readableDatabase.rawQuery("SELECT message, author, updated_at FROM store_notices WHERE id = 1", null).use { c ->
            if (c.moveToFirst()) {
                return JSONObject()
                    .put("text", c.getString(0) ?: "")
                    .put("author", c.getString(1) ?: "")
                    .put("at", c.getLong(2))
            }
        }
        return JSONObject().put("text", "").put("author", "").put("at", 0L)
    }

    fun setNotice(text: String, author: String = "사장님") {
        val cv = ContentValues().apply {
            put("id", 1)
            put("message", text)
            put("author", author)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("store_notices", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listTodos(): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT id, text, done, created_at, done_at FROM store_todos ORDER BY done ASC, created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                arr.put(
                    JSONObject()
                        .put("id", c.getString(0))
                        .put("text", c.getString(1))
                        .put("done", c.getInt(2) == 1)
                        .put("at", c.getLong(3))
                        .put("doneAt", c.getLong(4))
                )
            }
        }
        return arr
    }

    fun addTodo(id: String, text: String) {
        val cv = ContentValues().apply {
            put("id", id)
            put("text", text)
            put("done", 0)
            put("created_at", System.currentTimeMillis())
            put("done_at", 0L)
        }
        writableDatabase.insertWithOnConflict("store_todos", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun toggleTodo(id: String, done: Boolean) {
        val cv = ContentValues().apply {
            put("done", if (done) 1 else 0)
            put("done_at", if (done) System.currentTimeMillis() else 0L)
        }
        writableDatabase.update("store_todos", cv, "id = ?", arrayOf(id))
    }

    fun deleteTodo(id: String) {
        writableDatabase.delete("store_todos", "id = ?", arrayOf(id))
    }

    fun upsertDevice(deviceId: String, name: String, role: String, subRole: String, ip: String) {
        if (deviceId.isBlank()) return
        val cv = ContentValues().apply {
            put("device_id", deviceId)
            put("name", name)
            put("role", role)
            put("sub_role", subRole)
            put("ip", ip)
            put("last_seen", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("devices", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listDevices(onlineWindowMs: Long = 90_000L): JSONArray {
        val now = System.currentTimeMillis()
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "SELECT device_id, name, role, sub_role, ip, last_seen FROM devices ORDER BY last_seen DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val seen = c.getLong(5)
                arr.put(
                    JSONObject()
                        .put("dev", c.getString(0))
                        .put("name", c.getString(1))
                        .put("role", c.getString(2))
                        .put("subRole", c.getString(3))
                        .put("ip", c.getString(4))
                        .put("lastSeen", seen)
                        .put("online", now - seen <= onlineWindowMs)
                )
            }
        }
        return arr
    }

    fun renameDevice(deviceId: String, newName: String) {
        val cv = ContentValues().apply { put("name", newName.trim()) }
        writableDatabase.update("devices", cv, "device_id = ?", arrayOf(deviceId))
    }

    fun exportBackupJson(): JSONObject {
        val root = JSONObject().put("exportedAt", System.currentTimeMillis()).put("version", DB_VERSION)
        val kv = JSONObject()
        readableDatabase.rawQuery("SELECT k, v FROM app_kv WHERE k != ?", arrayOf(KV_OWNER_PIN_HASH)).use { c ->
            while (c.moveToNext()) kv.put(c.getString(0), c.getString(1))
        }
        root.put("kv", kv)
        root.put("todos", listTodos())
        root.put("notice", getNotice())
        root.put("devices", listDevices(Long.MAX_VALUE / 2))
        return root
    }

    fun importBackupJson(root: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            root.optJSONObject("kv")?.let { kv ->
                val keys = kv.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == KV_OWNER_PIN_HASH) continue
                    putKv(k, kv.optString(k, ""))
                }
            }
            root.optJSONArray("todos")?.let { todos ->
                db.delete("store_todos", null, null)
                for (i in 0 until todos.length()) {
                    val o = todos.getJSONObject(i)
                    val cv = ContentValues().apply {
                        put("id", o.optString("id"))
                        put("text", o.optString("text"))
                        put("done", if (o.optBoolean("done", false)) 1 else 0)
                        put("created_at", o.optLong("at", System.currentTimeMillis()))
                        put("done_at", o.optLong("doneAt", 0L))
                    }
                    db.insertWithOnConflict("store_todos", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            root.optJSONObject("notice")?.let { n ->
                setNotice(n.optString("text", ""), n.optString("author", "사장님"))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- 관리자 4자리 PIN 관리 (해시만 저장) ----

    fun hasPin(): Boolean = getKv(KV_OWNER_PIN_HASH).isNotBlank()

    fun setPin(pin4: String): Boolean {
        val clean = pin4.filter { it.isDigit() }
        if (clean.length != 4) return false
        putKv(KV_OWNER_PIN_HASH, sha256(clean))
        putKv(KV_PIN_FAILS, "0")
        putKv(KV_PIN_LOCK_UNTIL, "0")
        return true
    }

    fun verifyPin(pin4: String): Pair<Boolean, Int> {
        val now = System.currentTimeMillis()
        val lockUntil = getKv(KV_PIN_LOCK_UNTIL, "0").toLongOrNull() ?: 0L
        if (lockUntil > now) {
            return false to ((lockUntil - now) / 1000L).toInt().coerceAtLeast(1)
        }
        val stored = getKv(KV_OWNER_PIN_HASH)
        if (stored.isBlank()) return true to 0
        val ok = stored == sha256(pin4.filter { it.isDigit() })
        if (ok) {
            putKv(KV_PIN_FAILS, "0")
            putKv(KV_PIN_LOCK_UNTIL, "0")
            return true to 0
        }
        val fails = (getKv(KV_PIN_FAILS, "0").toIntOrNull() ?: 0) + 1
        putKv(KV_PIN_FAILS, fails.toString())
        if (fails >= 5) {
            putKv(KV_PIN_LOCK_UNTIL, (now + 60_000L).toString())
            return false to 60
        }
        return false to 0
    }

    private fun sha256(s: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(("unified-pin:" + s).toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val DB_NAME = "pos_ledger.db"
        private const val DB_VERSION = 1
        const val KV_MODULES = "modules"
        const val KV_POS_CONFIG = "pos_config_json"
        const val KV_MENU_CATALOG = "menu_catalog_json"
        const val KV_TABLET_SETTINGS = "tablet_settings_json"
        const val KV_FLOOR_LAYOUT = "floor_layout_json"
        const val KV_SERVE_MARKS = "serve_marks_json"
        const val KV_KITCHEN_STATE = "kitchen_state_json"
        const val KV_TABLET_STATE = "tablet_state_json"
        const val KV_OWNER_PIN_HASH = "owner_pin_hash"
        private const val KV_PIN_FAILS = "owner_pin_fails"
        private const val KV_PIN_LOCK_UNTIL = "owner_pin_lock_until"

        @Volatile
        private var instance: PosLedgerDb? = null

        fun get(context: Context): PosLedgerDb =
            instance ?: synchronized(this) {
                instance ?: PosLedgerDb(context).also { instance = it }
            }
    }
}

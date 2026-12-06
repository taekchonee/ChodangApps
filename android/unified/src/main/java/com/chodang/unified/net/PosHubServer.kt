package com.chodang.unified.net

import android.content.Context
import com.chodang.unified.core.ExtensionRegistry
import com.chodang.unified.core.MenuCatalogStore
import com.chodang.unified.core.ModuleEntitlement
import com.chodang.unified.core.PosConfigStore
import com.chodang.unified.core.PosLedgerDb
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.pos.DiagLog
import com.chodang.unified.pos.PosCoreRuntime
import com.chodang.unified.pos.ServeAccessibilityService
import com.chodang.unified.pos.VoiceOrderRunner
import com.chodang.unified.scout.PosScoutStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 통합 2세대 로컬 HTTP + 실시간 SSE(/api/events) 허브 서버.
 * - 기존 1.5~10초 주기 폴링을 실시간 푸시(SSE)로 전환하면서 하위 호환 REST API도 그대로 제공합니다.
 * - 오프라인 안전을 위해 웹 화면(/web/ 경로)을 APK assets 및 로컬 캐시에서 직접 서빙합니다.
 */
class PosHubServer(
    private val context: Context,
    private val port: Int = 8080
) {
    private val app = context.applicationContext
    private val runtime = PosCoreRuntime.get(app)
    private val prefs = RolePrefs(app)
    private val db = PosLedgerDb.get(app)
    private val executor = Executors.newCachedThreadPool()
    private val sseClients = CopyOnWriteArrayList<SseClient>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    @Volatile
    var boundPort: Int = port
        private set

    private class SseClient(val socket: Socket, val out: OutputStream) {
        @Synchronized
        fun send(event: String, dataJson: String): Boolean = runCatching {
            val payload = "event: $event\ndata: $dataJson\n\n".toByteArray(StandardCharsets.UTF_8)
            out.write(payload)
            out.flush()
            true
        }.getOrDefault(false)

        @Synchronized
        fun ping(): Boolean = runCatching {
            out.write(": ping\n\n".toByteArray(StandardCharsets.UTF_8))
            out.flush()
            true
        }.getOrDefault(false)
    }

    fun start(): Int {
        if (running) return boundPort
        running = true
        runtime.onPushStateChanged = { broadcastSse("state", buildStateString()) }
        runtime.announcer.onEventEmitted = { evt -> broadcastSse("announce", evt.toString()) }

        // 기본 포트(예: 8080)가 다른 앱에 점유되어 있으면 자동으로 다음 빈 포트를 바인딩합니다.
        val candidates = linkedSetOf(port, 8081, 8082, 8083, 8084, 8085, 8088, 8089, 8090, 0)
        var boundSocket: ServerSocket? = null
        for (candidate in candidates) {
            val attempt = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(candidate))
                }
            }.getOrNull()
            if (attempt != null) {
                boundSocket = attempt
                boundPort = attempt.localPort
                break
            }
        }
        serverSocket = boundSocket

        if (boundSocket != null) {
            Thread {
                runCatching {
                    while (running) {
                        val client = boundSocket.accept()
                        executor.execute { handleClient(client) }
                    }
                }
            }.start()
        }

        // SSE 연결 유지용 15초 핑
        Thread {
            while (running) {
                Thread.sleep(15_000L)
                sseClients.removeIf { !it.ping() }
            }
        }.start()

        return boundPort
    }

    fun stop() {
        running = false
        runtime.onPushStateChanged = null
        runtime.announcer.onEventEmitted = null
        sseClients.forEach { runCatching { it.socket.close() } }
        sseClients.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    fun broadcastSse(event: String, dataJson: String) {
        if (sseClients.isEmpty()) return
        executor.execute {
            sseClients.removeIf { !it.send(event, dataJson) }
        }
    }

    private fun handleClient(sock: Socket) {
        var isSse = false
        try {
            sock.soTimeout = 35_000
            val input = BufferedInputStream(sock.getInputStream())
            val rawHeader = readHeaderBytes(input) ?: return
            val headerText = String(rawHeader, StandardCharsets.UTF_8)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) return
            val reqParts = lines[0].split(" ")
            if (reqParts.size < 2) return
            val method = reqParts[0].uppercase()
            val fullTarget = reqParts[1]
            val path = fullTarget.substringBefore('?')
            val query = parseQuery(fullTarget.substringAfter('?', ""))
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
            }
            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 8 * 1024 * 1024) ?: 0
            val bodyBytes = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
            val remoteIp = (sock.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress.orEmpty()

            if (method == "OPTIONS") {
                writeResponse(sock.getOutputStream(), 204, "text/plain", ByteArray(0))
                return
            }

            if (path == "/api/events") {
                isSse = true
                sock.soTimeout = 0
                val out = sock.getOutputStream()
                val hdr = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: keep-alive\r\n" +
                        "Access-Control-Allow-Origin: *\r\n\r\n"
                    ).toByteArray(StandardCharsets.UTF_8)
                out.write(hdr)
                out.flush()
                val sse = SseClient(sock, out)
                if (sse.send("state", buildStateString())) {
                    sseClients.add(sse)
                    while (running && !sock.isClosed) {
                        Thread.sleep(5_000L)
                    }
                }
                sseClients.remove(sse)
                return
            }

            val out = sock.getOutputStream()
            route(method, path, query, bodyBytes, headers, remoteIp, out)
        } catch (_: Exception) {
        } finally {
            if (!isSse) runCatching { sock.close() }
        }
    }

    private fun route(
        method: String,
        path: String,
        query: Map<String, String>,
        bodyBytes: ByteArray,
        headers: Map<String, String>,
        remoteIp: String,
        out: OutputStream
    ) {
        val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)
        when {
            path == "/" || path == "/kds" -> serveWebAsset(out, "kds.html")
            path == "/pos" -> serveWebAsset(out, "pos.html")
            path == "/staff" -> serveWebAsset(out, "staff.html")
            path == "/tablet" -> serveWebAsset(out, "tablet.html")
            path == "/setup" -> serveWebAsset(out, "setup.html")
            path.startsWith("/web/") -> serveWebAsset(out, path.removePrefix("/web/"))

            path == "/api/health" -> {
                val ips = LanFallbackScanner.localIpv4Addresses()
                val o = JSONObject()
                    .put("ok", true)
                    .put("unified", true)
                    .put("version", "2.0")
                    .put("storeId", prefs.storeId)
                    .put("storeName", prefs.storeName)
                    .put("role", prefs.role.id)
                    .put("port", boundPort)
                    .put("ips", JSONArray(ips))
                    .put("accessibilityConnected", ServeAccessibilityService.instance != null)
                    .put("posConfigured", PosConfigStore.isConfigured(app))
                    .put("modules", db.getEntitlement().toJson())
                writeJson(out, 200, o.toString())
            }

            path == "/api/pair/info" -> {
                val host = LanFallbackScanner.localIpv4Addresses().firstOrNull().orEmpty()
                val pairUri = if (host.isNotBlank()) {
                    "storepos://pair?host=${enc(host)}&port=$boundPort&token=${enc(prefs.pairToken)}&storeId=${enc(prefs.storeId)}&storeName=${enc(prefs.storeName)}"
                } else ""
                writeJson(
                    out, 200,
                    JSONObject()
                        .put("ok", true)
                        .put("host", host)
                        .put("port", boundPort)
                        .put("token", prefs.pairToken)
                        .put("storeId", prefs.storeId)
                        .put("storeName", prefs.storeName)
                        .put("pairUri", pairUri)
                        .toString()
                )
            }

            path == "/api/state" -> writeJson(out, 200, buildStateString())

            path == "/api/cook" && method == "POST" -> {
                val id = query["id"]?.toLongOrNull() ?: parseJsonOpt(bodyStr)?.optLong("id", -1L) ?: -1L
                val table = runtime.kitchen.cook(id)
                if (table != null) {
                    runtime.announcer.say("${table}번 조리 완료", target = "server", kind = "ready")
                }
                writeJson(out, 200, JSONObject().put("ok", table != null).put("table", table ?: "").toString())
            }

            path == "/api/cook_voice" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                val id = o.optLong("id", -1L)
                val item = o.optString("item")
                val qty = o.optInt("qty", 1)
                val ok = runtime.kitchen.partialCook(id, item, qty)
                writeJson(out, 200, JSONObject().put("ok", ok).toString())
            }

            path == "/api/undo" && method == "POST" -> {
                val id = query["id"]?.toLongOrNull() ?: parseJsonOpt(bodyStr)?.optLong("id", -1L) ?: -1L
                runtime.kitchen.undo(id)
                writeJson(out, 200, """{"ok":true}""")
            }

            path == "/api/announce" -> {
                val since = query["since"]?.toLongOrNull() ?: -1L
                val wait = (query["wait"]?.toLongOrNull() ?: 25_000L).coerceIn(0L, 28_000L)
                val res = runtime.announcer.poll(
                    since = since,
                    ip = remoteIp,
                    waitMs = wait,
                    dev = query["dev"].orEmpty(),
                    role = query["role"].orEmpty(),
                    model = query["model"].orEmpty(),
                    mode = query["mode"].orEmpty(),
                    probe = query["probe"] == "1"
                )
                writeJson(out, 200, res.toString())
            }

            path == "/api/say" -> {
                val text = query["text"]?.takeIf { it.isNotBlank() } ?: parseJsonOpt(bodyStr)?.optString("text").orEmpty()
                val target = query["to"]?.takeIf { it.isNotBlank() } ?: parseJsonOpt(bodyStr)?.optString("target", "all") ?: "all"
                val kind = query["kind"].orEmpty().ifBlank { "cast" }
                val s = if (text.isNotBlank()) runtime.announcer.say(text, target = target, kind = kind) else runtime.announcer.currentSeq()
                writeJson(out, 200, JSONObject().put("ok", text.isNotBlank()).put("seq", s).toString())
            }

            path == "/api/tts" -> {
                val text = query["text"].orEmpty()
                val wav = if (text.isNotBlank()) runtime.posTts.synthesize(text) else null
                if (wav != null) writeResponse(out, 200, "audio/wav", wav)
                else writeResponse(out, 404, "text/plain", "TTS unavailable".toByteArray())
            }

            path == "/api/walkie/upload" && method == "POST" -> {
                val mime = headers["content-type"] ?: "audio/mp4"
                val id = runtime.announcer.putClip(mime, bodyBytes)
                val sender = query["sender"].orEmpty().ifBlank { "직원" }
                val target = query["to"].orEmpty().ifBlank { "all" }
                val seq = runtime.announcer.say("$sender 무전", target = target, audioId = id, kind = "cast")
                writeJson(out, 200, JSONObject().put("ok", true).put("id", id).put("seq", seq).toString())
            }

            path == "/api/walkie/clip" -> {
                val id = query["id"].orEmpty()
                val clip = runtime.announcer.getClip(id)
                if (clip != null) writeResponse(out, 200, clip.first, clip.second)
                else writeResponse(out, 404, "text/plain", ByteArray(0))
            }

            path == "/api/walkie/live/start" && method == "POST" -> {
                val id = runtime.announcer.startLiveWalkie(
                    sender = query["sender"].orEmpty().ifBlank { "직원" },
                    target = query["to"].orEmpty().ifBlank { "all" }
                )
                writeJson(out, 200, JSONObject().put("ok", true).put("id", id).toString())
            }

            path == "/api/walkie/live/chunk" && method == "POST" -> {
                val ok = runtime.announcer.pushLiveChunk(query["id"].orEmpty(), bodyBytes)
                writeJson(out, 200, JSONObject().put("ok", ok).toString())
            }

            path == "/api/walkie/live/end" && method == "POST" -> {
                val ok = runtime.announcer.endLiveWalkie(query["id"].orEmpty())
                writeJson(out, 200, JSONObject().put("ok", ok).toString())
            }

            path == "/api/walkie/live/pull" -> {
                val res = runtime.announcer.pullLiveChunks(
                    id = query["id"].orEmpty(),
                    fromIndex = query["from"]?.toIntOrNull() ?: 0
                )
                writeJson(out, 200, res.toString())
            }

            path == "/api/phones" -> writeJson(out, 200, JSONObject().put("phones", db.listDevices()).toString())

            path == "/api/phones/rename" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                db.renameDevice(o.optString("dev"), o.optString("name"))
                writeJson(out, 200, """{"ok":true}""")
            }

            path == "/api/todos" -> {
                if (method == "POST") {
                    val o = parseJsonOpt(bodyStr) ?: JSONObject()
                    when (o.optString("action", "add")) {
                        "toggle" -> db.toggleTodo(o.optString("id"), o.optBoolean("done", true))
                        "delete" -> db.deleteTodo(o.optString("id"))
                        else -> {
                            val txt = o.optString("text").trim()
                            if (txt.isNotEmpty()) db.addTodo("td-" + System.currentTimeMillis(), txt)
                        }
                    }
                    broadcastSse("state", buildStateString())
                }
                writeJson(out, 200, JSONObject().put("todos", db.listTodos()).toString())
            }

            path == "/api/notice" -> {
                if (method == "POST") {
                    val o = parseJsonOpt(bodyStr) ?: JSONObject()
                    db.setNotice(o.optString("text"), o.optString("author", "사장님"))
                    broadcastSse("state", buildStateString())
                }
                writeJson(out, 200, db.getNotice().toString())
            }

            path == "/api/pin/status" -> writeJson(out, 200, JSONObject().put("set", db.hasPin()).toString())

            path == "/api/pin/set" && method == "POST" -> {
                val pin = query["pin"] ?: parseJsonOpt(bodyStr)?.optString("pin").orEmpty()
                val ok = db.setPin(pin)
                writeJson(out, 200, JSONObject().put("ok", ok).toString())
            }

            path == "/api/pin/verify" && method == "POST" -> {
                val pin = query["pin"] ?: parseJsonOpt(bodyStr)?.optString("pin").orEmpty()
                val (ok, lock) = db.verifyPin(pin)
                writeJson(out, 200, JSONObject().put("ok", ok).put("lock", lock).toString())
            }

            path == "/api/backup/export" -> writeJson(out, 200, db.exportBackupJson().toString(2))

            path == "/api/backup/import" && method == "POST" -> {
                val ok = runCatching { db.importBackupJson(JSONObject(bodyStr)) }.isSuccess
                if (ok) broadcastSse("state", buildStateString())
                writeJson(out, 200, JSONObject().put("ok", ok).toString())
            }

            path == "/api/voice_order" -> {
                if (method == "POST") {
                    val o = parseJsonOpt(bodyStr) ?: JSONObject()
                    val table = o.optString("table").trim()
                    val arr = o.optJSONArray("items") ?: JSONArray()
                    val items = mutableListOf<VoiceOrderRunner.Item>()
                    for (i in 0 until arr.length()) {
                        val it = arr.optJSONObject(i) ?: continue
                        val name = it.optString("name").trim()
                        val qty = it.optInt("qty", 1)
                        if (name.isNotEmpty() && qty > 0) items += VoiceOrderRunner.Item(name, qty)
                    }
                    val runner = runtime.orderRunner
                    val queued = if (runner != null && table.isNotEmpty() && items.isNotEmpty()) {
                        runner.enqueue(table, items, o.optString("raw"))
                        true
                    } else false
                    writeJson(out, 200, JSONObject().put("ok", queued).toString())
                } else {
                    writeJson(out, 200, (runtime.orderRunner?.statusJson() ?: JSONObject().put("executing", false)).toString())
                }
            }

            path == "/api/voice_checkout" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                val table = o.optString("table").trim()
                val runner = runtime.orderRunner
                val ok = if (runner != null && table.isNotEmpty()) {
                    runner.enqueue(table, emptyList(), o.optString("raw"), checkout = true)
                    true
                } else false
                writeJson(out, 200, JSONObject().put("ok", ok).toString())
            }

            path == "/api/tablet/menu" -> writeJson(out, 200, runtime.tabletHub.menuBundleJson().toString())
            path == "/api/tablet/admin" -> writeJson(out, 200, runtime.tabletHub.adminJson().toString())
            path == "/api/tablet/claim" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                writeJson(out, 200, runtime.tabletHub.claimSlot(o.optInt("slot", 1), o.optString("device"), o.optString("name")).toString())
            }
            path == "/api/tablet/heartbeat" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                runtime.tabletHub.heartbeat(o.optInt("slot", 1), o.optString("device"))
                writeJson(out, 200, """{"ok":true}""")
            }
            path == "/api/tablet/release" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                runtime.tabletHub.releaseSlot(o.optInt("slot", 1))
                writeJson(out, 200, """{"ok":true}""")
            }
            path == "/api/tablet/order" -> {
                if (method == "POST") {
                    val o = parseJsonOpt(bodyStr) ?: JSONObject()
                    writeJson(out, 200, runtime.tabletHub.submitOrder(o).toString())
                } else {
                    writeJson(out, 200, runtime.tabletHub.orderStatus(query["id"].orEmpty()).toString())
                }
            }
            path == "/api/tablet/soldout" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                runtime.tabletHub.toggleSoldOut(o.optString("name"), o.optBoolean("out", false))
                writeJson(out, 200, """{"ok":true}""")
            }
            path == "/api/tablet/admin/settings" && method == "POST" -> {
                val o = parseJsonOpt(bodyStr) ?: JSONObject()
                runtime.tabletHub.updateSettings(o)
                writeJson(out, 200, """{"ok":true}""")
            }

            path == "/api/floor/state" -> writeJson(out, 200, runtime.floorStateJson)
            path == "/api/floor/layout" -> {
                if (method == "POST") {
                    runtime.saveFloorLayout(bodyStr)
                    writeJson(out, 200, """{"ok":true}""")
                } else {
                    writeJson(out, 200, runtime.getFloorLayout().toString())
                }
            }

            path == "/api/pos/config" -> {
                if (method == "POST") {
                    val res = PosConfigStore.reloadFromJson(app, bodyStr)
                    writeJson(
                        out,
                        if (res.isSuccess) 200 else 400,
                        JSONObject()
                            .put("ok", res.isSuccess)
                            .put("error", res.exceptionOrNull()?.message.orEmpty())
                            .put("config", PosConfigStore.current(app).toJson())
                            .toString()
                    )
                } else {
                    writeJson(out, 200, PosConfigStore.current(app).toJson().toString(2))
                }
            }

            path == "/api/pos/config/clear" && method == "POST" -> {
                val cfg = PosConfigStore.clearConfig(app)
                writeJson(out, 200, JSONObject().put("ok", true).put("config", cfg.toJson()).toString())
            }

            path == "/api/scout/report" -> {
                writeJson(out, 200, PosScoutStore.getReport(app).toJson().toString(2))
            }

            path == "/api/scout/session" -> {
                writeJson(out, 200, PosScoutStore.getSessionJson(app).toString(2))
            }

            path == "/api/scout/clear" && method == "POST" -> {
                PosScoutStore.clear(app)
                writeJson(out, 200, """{"ok":true}""")
            }

            path == "/api/scout/start" && method == "POST" -> {
                val svc = ServeAccessibilityService.instance
                if (svc != null) {
                    svc.startScoutOverlay()
                    writeJson(out, 200, """{"ok":true}""")
                } else {
                    writeJson(out, 200, """{"ok":false,"reason":"먼저 접근성 권한을 켜 주세요."}""")
                }
            }

            path == "/api/scout/stop" && method == "POST" -> {
                ServeAccessibilityService.instance?.stopScoutOverlay()
                writeJson(out, 200, """{"ok":true}""")
            }

            path == "/api/pos/scan" -> {
                val svc = ServeAccessibilityService.instance
                val tree = if (method == "POST" && svc != null) svc.captureCurrentUiTree() else svc?.lastScannedTree()
                    ?: JSONObject().put("ok", false).put("reason", "포스 접근성 서비스가 꺼져 있습니다.")
                writeJson(out, 200, tree.toString(2))
            }

            path == "/api/pos/diag" -> {
                writeJson(
                    out, 200,
                    JSONObject()
                        .put("logs", JSONArray(DiagLog.recent()))
                        .put("accessibilityConnected", ServeAccessibilityService.instance != null)
                        .toString()
                )
            }

            path == "/api/modules" -> {
                if (method == "POST") {
                    val next = ModuleEntitlement.fromJson(parseJsonOpt(bodyStr))
                    db.setEntitlement(next)
                    broadcastSse("state", buildStateString())
                }
                writeJson(out, 200, db.getEntitlement().toJson().toString())
            }

            path == "/api/menu" -> {
                if (method == "POST") {
                    val res = MenuCatalogStore.update(app, bodyStr)
                    broadcastSse("state", buildStateString())
                    writeJson(
                        out,
                        if (res.isSuccess) 200 else 400,
                        JSONObject().put("ok", res.isSuccess).put("error", res.exceptionOrNull()?.message.orEmpty()).toString()
                    )
                } else {
                    writeJson(out, 200, MenuCatalogStore.current(app).rawJson.toString(2))
                }
            }

            else -> {
                val ext = ExtensionRegistry.active.handleCustomApi(method, path, bodyStr)
                if (ext != null) {
                    writeJson(out, ext.first, ext.second)
                } else {
                    writeResponse(out, 404, "text/plain", "Not Found".toByteArray())
                }
            }
        }
    }

    private fun buildStateString(): String {
        val kJson = JSONObject(runtime.kitchen.json { tbl -> runtime.tabletHub.memosFor(tbl) })
        kJson.put("notice", db.getNotice())
        kJson.put("todos", db.listTodos())
        kJson.put("modules", db.getEntitlement().toJson())
        kJson.put("storeName", prefs.storeName)
        kJson.put("floorState", runCatching { JSONObject(runtime.floorStateJson) }.getOrDefault(JSONObject()))
        ExtensionRegistry.active.onEnrichState(kJson)
        return kJson.toString()
    }

    private fun serveWebAsset(out: OutputStream, name: String) {
        val clean = name.trimStart('/').replace("..", "")
        val cached = File(app.filesDir, "web_cache/$clean")
        val bytes = if (cached.exists() && cached.isFile) {
            runCatching { cached.readBytes() }.getOrNull()
        } else {
            runCatching { app.assets.open("web/$clean").use { it.readBytes() } }.getOrNull()
        }
        if (bytes == null) {
            writeResponse(out, 404, "text/plain", "Asset not found: $clean".toByteArray())
            return
        }
        val mime = when {
            clean.endsWith(".html") -> "text/html; charset=utf-8"
            clean.endsWith(".js") -> "application/javascript; charset=utf-8"
            clean.endsWith(".css") -> "text/css; charset=utf-8"
            clean.endsWith(".json") -> "application/json; charset=utf-8"
            clean.endsWith(".svg") -> "image/svg+xml"
            clean.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
        writeResponse(out, 200, mime, bytes)
    }

    private fun writeJson(out: OutputStream, code: Int, json: String) {
        writeResponse(out, code, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeResponse(out: OutputStream, code: Int, contentType: String, body: ByteArray) {
        val reason = when (code) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val hdr = (
            "HTTP/1.1 $code $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(hdr)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun readHeaderBytes(input: InputStream): ByteArray? {
        val buf = ByteArrayOutputStream()
        var prev = 0
        var count = 0
        while (count < 32 * 1024) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toByteArray()
            buf.write(b)
            count++
            if (prev == '\r'.code && b == '\n'.code) {
                val arr = buf.toByteArray()
                val n = arr.size
                if (n >= 4 && arr[n - 4] == '\r'.code.toByte() && arr[n - 3] == '\n'.code.toByte()) {
                    return arr
                }
            }
            prev = b
        }
        return buf.toByteArray()
    }

    private fun readExactBytes(input: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(out, off, len - off)
            if (r <= 0) break
            off += r
        }
        return if (off == len) out else out.copyOf(off)
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        q.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = dec(pair.substring(0, idx))
                val v = dec(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun parseJsonOpt(s: String): JSONObject? =
        if (s.isBlank()) null else runCatching { JSONObject(s) }.getOrNull()

    private fun dec(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    private fun enc(s: String): String = runCatching { URLEncoder.encode(s, "UTF-8") }.getOrDefault(s)
}

package com.chodang.staff.balju

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.chodang.staff.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

/** 내장 발주에이전트 구글시트 웹앱(Apps Script) 클라이언트 */
object BaljuNet {
    private val io = Executors.newFixedThreadPool(3)
    private val ui = Handler(Looper.getMainLooper())

    fun prefs(ctx: Context): SharedPreferences {
        val p = ctx.applicationContext.getSharedPreferences("balju_cfg", Context.MODE_PRIVATE)
        if (p.getString("url", "").isNullOrEmpty() && BuildConfig.BALJU_WEB_APP_URL.isNotEmpty()) {
            p.edit()
                .putString("url", BuildConfig.BALJU_WEB_APP_URL)
                .putString("token", BuildConfig.BALJU_TOKEN)
                .apply()
        }
        if (!p.contains("storeName")) {
            p.edit().putString("storeName", BuildConfig.BALJU_STORE_NAME.ifEmpty { "초당예반" }).apply()
        }
        if (!p.contains("defaultRecipient") && BuildConfig.BALJU_RECIPIENT.isNotEmpty()) {
            p.edit().putString("defaultRecipient", BuildConfig.BALJU_RECIPIENT).apply()
        }
        return p
    }

    fun hasConfig(ctx: Context): Boolean = !prefs(ctx).getString("url", "").isNullOrBlank()

    fun storeName(ctx: Context): String =
        prefs(ctx).getString("storeName", null)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: BuildConfig.BALJU_STORE_NAME.ifEmpty { "초당예반" }

    fun defaultRecipient(ctx: Context): String =
        prefs(ctx).getString("defaultRecipient", null)?.trim().orEmpty()
            .ifEmpty { BuildConfig.BALJU_RECIPIENT }

    /** 비동기 호출 (결과는 메인 스레드로 전달) */
    fun call(
        ctx: Context,
        action: String,
        id: String? = null,
        body: JSONObject? = null,
        onOk: ((JSONObject) -> Unit)? = null,
        onErr: ((String) -> Unit)? = null
    ) {
        val app = ctx.applicationContext
        io.execute {
            try {
                val res = request(app, action, id, body)
                ui.post { onOk?.invoke(res) }
            } catch (e: Exception) {
                val msg = friendly(e)
                ui.post { onErr?.invoke(msg) }
            }
        }
    }

    fun friendly(e: Exception): String = when (e) {
        is UnknownHostException, is ConnectException, is NoRouteToHostException ->
            "인터넷에 연결되어 있지 않아요. 와이파이나 데이터를 켜고 새로고침을 눌러 주세요."
        is SocketTimeoutException ->
            "응답이 늦어요. 잠시 뒤 새로고침을 눌러 주세요."
        is SSLException ->
            "연결이 불안정해요. 잠시 뒤 다시 시도해 주세요."
        else -> e.message ?: e.toString()
    }

    /** 동기 호출 (백그라운드 스레드 전용) */
    @Throws(Exception::class)
    fun request(ctx: Context, action: String, id: String? = null, body: JSONObject? = null): JSONObject {
        val p = prefs(ctx)
        val base = p.getString("url", "")?.trim().orEmpty()
        if (base.isEmpty()) throw IllegalStateException("발주 설정에서 웹앱 주소를 먼저 입력해 주세요.")
        val token = p.getString("token", "")?.trim().orEmpty()
        val u = buildString {
            append(base)
            append(if (base.contains("?")) "&" else "?")
            append("action=").append(URLEncoder.encode(action, "UTF-8"))
            append("&token=").append(URLEncoder.encode(token, "UTF-8"))
            if (id != null) append("&id=").append(URLEncoder.encode(id, "UTF-8"))
        }
        val text = if (body == null) {
            read(open(u, follow = true))
        } else {
            val c1 = open(u, follow = false)
            c1.requestMethod = "POST"
            c1.doOutput = true
            c1.setRequestProperty("Content-Type", "text/plain;charset=utf-8")
            c1.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = c1.responseCode
            val loc = c1.getHeaderField("Location")
            if (code in 300..399 && !loc.isNullOrEmpty()) {
                c1.disconnect()
                read(open(loc, follow = true))
            } else {
                read(c1)
            }
        }
        val r = try {
            JSONObject(text)
        } catch (_: Exception) {
            throw IllegalStateException("웹앱 응답 오류 (주소 또는 토큰을 확인해 주세요)")
        }
        if (!r.optBoolean("ok")) {
            throw IllegalStateException("서버 오류: " + r.optString("error"))
        }
        return r
    }

    private fun open(u: String, follow: Boolean): HttpURLConnection =
        (URL(u).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = follow
            connectTimeout = 15_000
            readTimeout = 30_000
        }

    private fun read(c: HttpURLConnection): String {
        try {
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
                ?: throw IllegalStateException("HTTP $code")
            val bo = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            stream.use { ins ->
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    bo.write(buf, 0, n)
                }
            }
            return bo.toString("UTF-8")
        } finally {
            c.disconnect()
        }
    }
}

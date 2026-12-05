package com.chodang.staff

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 홈 화면 공기밥 잔량 위젯 (One UI / iOS 플래그십 스타일 20dp 라운드 카드).
 * 저장된 포스기 주소(또는 LTE 외부 주소)로 `/api/soup`을 읽어 위젯 UI와 고해상도 미니 밥솥 그래픽을 갱신한다.
 */
class RiceWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_RICE_REFRESH = "com.chodang.staff.ACTION_RICE_REFRESH"

        fun refreshAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, RiceWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                ctx.sendBroadcast(Intent(ctx, RiceWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                })
            }
        }
    }

    private data class PotDraw(val pct: Int, val cookingMin: Int? = null)

    private data class RiceState(
        val ready: Boolean,
        val started: Boolean,
        val remain: Int,
        val potsNow: Double,
        val low: Boolean,
        val say: String,
        val cookerPhase: String,
        val cookerRemainMin: Int,
        val cookerWarmMin: Int,
        val pots: List<PotDraw>
    )

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        refreshAsync(ctx, mgr, ids)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, newOptions: Bundle) {
        refreshAsync(ctx, mgr, intArrayOf(id))
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_RICE_REFRESH) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, RiceWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                val loading = RemoteViews(ctx.packageName, R.layout.widget_rice).apply {
                    setTextViewText(R.id.widget_sub, "업데이트 중...")
                }
                bindActions(ctx, loading)
                mgr.partiallyUpdateAppWidget(id, loading)
            }
            refreshAsync(ctx, mgr, ids)
        }
    }

    private fun refreshAsync(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        thread(isDaemon = true) {
            try {
                runCatching {
                    val state = loadRiceState(ctx)
                    for (id in ids) {
                        val opts = mgr.getAppWidgetOptions(id)
                        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                        val views = buildViews(ctx, state, compact = minW < 180)
                        mgr.updateAppWidget(id, views)
                    }
                }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    private fun loadRiceState(ctx: Context): RiceState? {
        val prefs = Prefs(ctx)
        val candidates = linkedSetOf<String>()
        if (prefs.activeBase.isNotEmpty()) candidates += prefs.activeBase
        val prefix = wifiPrefix(ctx)
        if (prefix != null && prefs.host.startsWith("$prefix.")) candidates += "http://${prefs.host}:${AlertService.PORT}"
        if (prefs.lteEnabled && prefs.extHost.isNotBlank() && prefs.extPort > 0) candidates += "http://${prefs.extHost.trim()}:${prefs.extPort}"

        var raw: String? = null
        var activeBase: String? = null
        for (base in candidates) {
            raw = fetchSoupBase(base)
            if (raw != null) {
                activeBase = base
                break
            }
        }
        raw ?: return null
        val items = runCatching { JSONObject(raw).optJSONArray("items") }.getOrNull() ?: return null
        val rice = (0 until items.length())
            .map { items.getJSONObject(it) }
            .firstOrNull { it.optString("kind") == "rice" } ?: return null

        val started = rice.optBoolean("started", false)
        val cookMin = rice.optInt("cookMin", 40).coerceAtLeast(1)
        val doneAt = rice.optLong("riceDoneAt", 0L)
        val rawDoneMin = if (doneAt > 0L) {
            ((System.currentTimeMillis() - doneAt) / 60_000L).toInt().coerceAtLeast(0)
        } else {
            rice.optInt("riceDoneMin", -1)
        }
        val cookerStatus = if (rice.has("cookerStatus")) {
            rice.optString("cookerStatus", "").trim()
        } else {
            activeBase?.let { fetchDashCooker(it) }.orEmpty()
        }
        val cookArr = rice.optJSONArray("cooking")
        val firstManualCook = if (cookArr != null && cookArr.length() > 0) cookArr.optInt(0, -1) else -1
        var cookerPhase = rice.optString("cookerPhase", "").trim()
        if (cookerPhase != "cooking" && cookerPhase != "warming" && cookerPhase != "idle") {
            cookerPhase = when {
                (cookerStatus.contains("취사") && !cookerStatus.contains("완료")) || firstManualCook >= 0 -> "cooking"
                cookerStatus.contains("보온") || cookerStatus.contains("완료") -> "warming"
                else -> "idle"
            }
        }
        val sinceAt = rice.optLong("cookerSince", 0L)
        var remainMin = if (rice.has("cookerRemainMin")) rice.optInt("cookerRemainMin", -1) else -1
        if (cookerPhase == "cooking" && remainMin < 0) {
            remainMin = when {
                firstManualCook >= 0 -> firstManualCook
                sinceAt > 0L -> kotlin.math.ceil(((sinceAt + cookMin * 60_000L - System.currentTimeMillis()) / 60_000.0).coerceAtLeast(0.0)).toInt()
                else -> -1
            }
        }
        var warmMin = if (rice.has("cookerWarmMin")) rice.optInt("cookerWarmMin", -1) else -1
        if (cookerPhase == "warming" && warmMin < 0) {
            warmMin = when {
                sinceAt > 0L -> ((System.currentTimeMillis() - sinceAt) / 60_000L).toInt().coerceAtLeast(0)
                rawDoneMin >= 0 -> rawDoneMin
                else -> 0
            }
        }

        val potsArr = rice.optJSONArray("pots")
        val pots = mutableListOf<PotDraw>()
        if (cookerPhase == "cooking") {
            pots += PotDraw(pct = 0, cookingMin = remainMin)
        }
        if (potsArr != null) {
            // 서버는 다 쓴 빈 솥도 목록에 남겨 주지만, 위젯은 자리가 좁아 밥이 남은 솥만 그림 (하나도 없으면 빈 솥 하나)
            for (i in 0 until potsArr.length()) {
                val pct = potsArr.optInt(i, 0)
                if (pct > 0) pots += PotDraw(pct = pct)
            }
            if (pots.isEmpty() && potsArr.length() > 0) pots += PotDraw(pct = 0)
        }

        return RiceState(
            ready = rice.optBoolean("ready", false),
            started = started,
            remain = rice.optInt("remain", 0),
            potsNow = rice.optDouble("potsNow", 0.0),
            low = rice.optBoolean("low", false),
            say = rice.optString("say", ""),
            cookerPhase = cookerPhase,
            cookerRemainMin = remainMin,
            cookerWarmMin = warmMin,
            pots = pots
        )
    }

    private fun fetchDashCooker(base: String, timeoutMs: Int = 2000): String = runCatching {
        (URL("$base/api/state").openConnection() as HttpURLConnection).run {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            try {
                if (responseCode != 200) return@runCatching ""
                val txt = inputStream.bufferedReader().readText()
                JSONObject(txt).optJSONObject("dash")?.optString("cooker", "").orEmpty().trim()
            } finally {
                disconnect()
            }
        }
    }.getOrDefault("")

    private fun fetchSoupBase(base: String, timeoutMs: Int = 2500): String? = runCatching {
        (URL("$base/api/soup").openConnection() as HttpURLConnection).run {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            try {
                if (responseCode != 200) return@runCatching null
                val txt = inputStream.bufferedReader().readText()
                if (runCatching { JSONObject(txt).has("items") }.getOrDefault(false)) txt else null
            } finally {
                disconnect()
            }
        }
    }.getOrNull()

    private fun wifiPrefix(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        return cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress?.substringBeforeLast('.')
    }

    private fun buildViews(ctx: Context, state: RiceState?, compact: Boolean): RemoteViews {
        val views = RemoteViews(ctx.packageName, R.layout.widget_rice)
        bindActions(ctx, views)

        if (state == null) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_offline)
            views.setTextColor(R.id.widget_title, Color.parseColor("#64748B"))
            views.setViewVisibility(R.id.widget_badge, View.GONE)
            views.setTextViewText(R.id.widget_remain, "연결 대기")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 16.5f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#475569"))
            views.setTextViewText(R.id.widget_sub, if (compact) "연결 확인" else "Wi-Fi·LTE 확인 · 새로고침")
            views.setTextColor(R.id.widget_sub, Color.parseColor("#94A3B8"))
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
            return views
        }

        if (!state.ready) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_warn)
            views.setTextColor(R.id.widget_title, Color.parseColor("#64748B"))
            views.setViewVisibility(R.id.widget_badge, View.GONE)
            views.setTextViewText(R.id.widget_remain, "설정 필요")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 17f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#B45309"))
            views.setTextViewText(R.id.widget_sub, "앱에서 설정을 확인해 주세요")
            views.setTextColor(R.id.widget_sub, Color.parseColor("#64748B"))
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
            return views
        }

        val isCooking = state.cookerPhase == "cooking"
        val isWarming = state.cookerPhase == "warming"
        fun fmtWarm(m: Int): String = if (m >= 60) {
            val h = m / 60; val r = m % 60
            if (r > 0) "${h}시간 ${r}분 경과" else "${h}시간 경과"
        } else "${m}분 경과"
        fun fmtCook(m: Int): String = when {
            m > 0 -> "${m}분 남음"
            m == 0 -> "곧 완료"
            else -> ""
        }

        if (!state.started) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_warn)
            views.setTextColor(R.id.widget_title, Color.parseColor("#64748B"))
            when {
                isCooking -> {
                    views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
                    views.setInt(R.id.widget_badge, "setBackgroundResource", R.drawable.widget_badge_cook)
                    val remTxt = fmtCook(state.cookerRemainMin)
                    views.setTextViewText(
                        R.id.widget_badge,
                        if (compact) (if (state.cookerRemainMin >= 0) "${state.cookerRemainMin}분" else "취사중")
                        else (if (remTxt.isNotEmpty()) "취사중 $remTxt" else "취사중")
                    )
                    views.setTextColor(R.id.widget_badge, Color.parseColor("#B45309"))
                }
                isWarming -> {
                    views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
                    views.setInt(R.id.widget_badge, "setBackgroundResource", R.drawable.widget_badge_done)
                    views.setTextViewText(
                        R.id.widget_badge,
                        if (compact) "보온 ${state.cookerWarmMin}분" else "보온중 ${fmtWarm(state.cookerWarmMin)}"
                    )
                    views.setTextColor(R.id.widget_badge, Color.parseColor("#0F766E"))
                }
                else -> views.setViewVisibility(R.id.widget_badge, View.GONE)
            }
            views.setTextViewText(R.id.widget_remain, "수량 설정 전")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 17f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#B45309"))
            views.setTextViewText(
                R.id.widget_sub,
                when {
                    isCooking && state.cookerRemainMin >= 0 -> "취사중 ${fmtCook(state.cookerRemainMin)} · 수량 맞춤 필요"
                    isCooking -> "취사중 · 수량 맞춤 필요"
                    isWarming -> "보온중 ${fmtWarm(state.cookerWarmMin)} · 수량 맞춤 필요"
                    compact -> "앱에서 수량 맞춤"
                    else -> "앱에서 오늘 밥 수량을 맞춰 주세요"
                }
            )
            views.setTextColor(R.id.widget_sub, Color.parseColor("#64748B"))
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
            return views
        }

        val timeStr = SimpleDateFormat("HH:mm", Locale.KOREA).format(Date())
        val remainSp = if (compact) 17.5f else 19.5f

        if (state.low) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_low)
            views.setTextColor(R.id.widget_title, Color.parseColor("#B91C1C"))
            views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
            views.setInt(R.id.widget_badge, "setBackgroundResource", R.drawable.widget_badge_low)
            val lowBadge = when {
                state.remain <= 4 && isCooking -> if (compact) "즉석밥·취사" else "즉석밥 안내 · 취사"
                state.remain <= 4 -> if (compact) "즉석밥 안내" else "즉석밥 · 밥 지으세요"
                isCooking -> if (compact) "취사중" else "취사중 · 잔량 부족"
                else -> if (compact) "지으세요" else "밥 지으세요"
            }
            views.setTextViewText(R.id.widget_badge, lowBadge)
            views.setTextColor(R.id.widget_badge, Color.parseColor("#B91C1C"))
            views.setTextViewText(R.id.widget_remain, "약 ${state.remain}공기")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, remainSp)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#DC2626"))
            val sub = when {
                isCooking && state.cookerRemainMin >= 0 -> "취사중 ${fmtCook(state.cookerRemainMin)} · $timeStr"
                isCooking -> "취사중 · $timeStr"
                isWarming -> "보온중 ${fmtWarm(state.cookerWarmMin)} · $timeStr"
                state.remain <= 4 -> "즉석밥 안내 · ${"%.1f".format(Locale.US, state.potsNow)}솥 · $timeStr"
                else -> "${"%.1f".format(Locale.US, state.potsNow)}솥 · $timeStr"
            }
            views.setTextViewText(R.id.widget_sub, sub)
            views.setTextColor(R.id.widget_sub, Color.parseColor("#991B1B"))
        } else {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_normal)
            views.setTextColor(R.id.widget_title, Color.parseColor("#64748B"))
            when {
                isCooking -> {
                    views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
                    views.setInt(R.id.widget_badge, "setBackgroundResource", R.drawable.widget_badge_cook)
                    val remTxt = fmtCook(state.cookerRemainMin)
                    views.setTextViewText(
                        R.id.widget_badge,
                        if (compact) (if (state.cookerRemainMin >= 0) "${state.cookerRemainMin}분" else "취사중")
                        else (if (remTxt.isNotEmpty()) "취사중 $remTxt" else "취사중")
                    )
                    views.setTextColor(R.id.widget_badge, Color.parseColor("#B45309"))
                }
                isWarming -> {
                    views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
                    views.setInt(R.id.widget_badge, "setBackgroundResource", R.drawable.widget_badge_done)
                    views.setTextViewText(
                        R.id.widget_badge,
                        if (compact) "보온 ${state.cookerWarmMin}분" else "보온중 ${fmtWarm(state.cookerWarmMin)}"
                    )
                    views.setTextColor(R.id.widget_badge, Color.parseColor("#0F766E"))
                }
                else -> {
                    views.setViewVisibility(R.id.widget_badge, View.GONE)
                }
            }
            views.setTextViewText(R.id.widget_remain, "약 ${state.remain}공기")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, remainSp)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#0F172A"))
            val sub = when {
                isWarming -> "보온중 ${fmtWarm(state.cookerWarmMin)} · $timeStr"
                else -> "${"%.1f".format(Locale.US, state.potsNow)}솥 · $timeStr"
            }
            views.setTextViewText(R.id.widget_sub, sub)
            views.setTextColor(
                R.id.widget_sub,
                if (isWarming) Color.parseColor("#0F766E") else Color.parseColor("#64748B")
            )
        }

        val shownPots = state.pots.take(3)
        if (!compact && shownPots.isNotEmpty()) {
            views.setImageViewBitmap(R.id.widget_pots_img, renderPotsBitmap(ctx, shownPots))
            views.setViewVisibility(R.id.widget_pots_img, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
        }

        return views
    }

    private fun bindActions(ctx: Context, views: RemoteViews) {
        val openIntent = Intent(ctx, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            ctx, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, openPending)

        val refreshIntent = Intent(ctx, RiceWidgetProvider::class.java).apply {
            action = ACTION_RICE_REFRESH
        }
        val refreshPending = PendingIntent.getBroadcast(
            ctx, 1, refreshIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_refresh_btn, refreshPending)
    }

    /** 고해상도 미니 밥솥 그래픽 비트맵 생성 (최대 3개, 2x 슈퍼샘플링 + 그라데이션 밥 채움) */
    private fun renderPotsBitmap(ctx: Context, pots: List<PotDraw>): Bitmap {
        val d = ctx.resources.displayMetrics.density.coerceIn(1.5f, 3.5f) * 1.35f
        val hPx = (38 * d).toInt().coerceAtLeast(1)
        val topPad = 5.5f * d
        val potH = hPx - topPad - 2 * d
        val potW = 34 * d
        val gap = 5 * d
        val totalW = (pots.size * potW + (pots.size - 1) * gap + 4 * d).toInt().coerceAtLeast(1)

        val bmp = Bitmap.createBitmap(totalW, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * d }
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val dash = DashPathEffect(floatArrayOf(3.5f * d, 2.5f * d), 0f)

        var x = 2 * d
        pots.forEachIndexed { idx, p ->
            val cook = p.cookingMin != null
            val active = idx == 0 && !cook
            val body = RectF(x + 1.5f * d, topPad + 2.5f * d, x + potW - 1.5f * d, topPad + potH)
            val corner = 8 * d

            // 내부 베이스
            fill.shader = null
            fill.color = if (cook) Color.parseColor("#FFFBEB") else Color.parseColor("#F8FAFC")
            c.drawRoundRect(body, corner, corner, fill)

            // 밥 채움 그라데이션
            val ratio = p.pct.coerceIn(0, 100) / 100f
            if (!cook && ratio > 0f) {
                val fy = body.bottom - (body.height() - 2.5f * d) * ratio
                val clipPath = Path().apply { addRoundRect(body, corner, corner, Path.Direction.CW) }
                c.save()
                c.clipPath(clipPath)
                fill.shader = LinearGradient(
                    body.left, fy, body.left, body.bottom,
                    Color.parseColor("#FDF8E7"),
                    Color.parseColor("#E5D5AE"),
                    Shader.TileMode.CLAMP
                )
                c.drawRect(body.left, fy, body.right, body.bottom, fill)
                fill.shader = null
                fill.color = Color.parseColor("#FFFDF7")
                c.drawRect(body.left, fy, body.right, fy + 2 * d, fill)
                c.restore()
            }

            // 외곽선
            stroke.color = when {
                cook -> Color.parseColor("#F59E0B")
                active -> Color.parseColor("#0D9488")
                else -> Color.parseColor("#C7B485")
            }
            stroke.pathEffect = if (cook) dash else null
            c.drawRoundRect(body, corner, corner, stroke)

            // 뚜껑 & 손잡이
            val lid = RectF(x, topPad - 1 * d, x + potW, topPad + 2.5f * d)
            val knob = RectF(x + potW / 2f - 5.5f * d, topPad - 4.5f * d, x + potW / 2f + 5.5f * d, topPad - 1 * d)
            if (cook) {
                c.drawRoundRect(lid, 2 * d, 2 * d, stroke)
                c.drawRoundRect(knob, 2 * d, 2 * d, stroke)
            } else {
                fill.shader = LinearGradient(
                    lid.left, lid.top, lid.left, lid.bottom,
                    if (active) Color.parseColor("#14B8A6") else Color.parseColor("#D4C296"),
                    if (active) Color.parseColor("#0F766E") else Color.parseColor("#B59F6E"),
                    Shader.TileMode.CLAMP
                )
                c.drawRoundRect(lid, 2 * d, 2 * d, fill)
                c.drawRoundRect(knob, 2 * d, 2 * d, fill)
                fill.shader = null
            }
            stroke.pathEffect = null

            // 중앙 가독성 배지
            val label = when {
                cook && (p.cookingMin ?: -1) >= 0 -> "${p.cookingMin}분"
                cook -> "취사"
                p.pct <= 0 -> "0%"
                else -> "${p.pct}%"
            }
            textPaint.textSize = 9.5f * d
            textPaint.color = when {
                cook -> Color.parseColor("#B45309")
                p.pct <= 0 -> Color.parseColor("#94A3B8")
                else -> Color.parseColor("#0F172A")
            }
            val tw = textPaint.measureText(label)
            val fm = textPaint.fontMetrics
            val th = fm.descent - fm.ascent
            val cy = body.centerY() + 0.5f * d
            val pill = RectF(
                x + potW / 2f - tw / 2f - 3 * d,
                cy - th / 2f - 1.5f * d,
                x + potW / 2f + tw / 2f + 3 * d,
                cy + th / 2f + 1.5f * d
            )
            pillPaint.color = if (cook) Color.parseColor("#E6FEF3C7") else Color.parseColor("#E6FFFFFF")
            c.drawRoundRect(pill, 999f, 999f, pillPaint)
            c.drawText(label, x + potW / 2f, cy - (fm.ascent + fm.descent) / 2f, textPaint)

            x += potW + gap
        }
        return bmp
    }
}

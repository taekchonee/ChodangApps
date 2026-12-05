package com.chodang.staff.kds

import android.annotation.SuppressLint
import com.chodang.staff.R
import com.chodang.staff.ModeSwitch
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 주방 태블릿 전용 앱: 포스기의 주방 화면을 전체 화면으로 계속 켜 둡니다.
 * - 화면 표시와 홈미니 블루투스 연결 유지에 집중하며, 모든 소리/TTS 재생은 초당예반 앱이 전담
 * - 포스기 주소를 기억하고, 끊기면 같은 와이파이에서 포스기(8080 포트)를 다시 찾음
 */
class KdsActivity : Activity() {

    private val port = 8080
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private lateinit var loadingOverlay: FrameLayout
    private lateinit var msgSpinner: ProgressBar
    private lateinit var msgAlertIcon: ImageView
    private lateinit var msgTitle: TextView
    private lateinit var msgSub: TextView
    private lateinit var msgHint: TextView
    private lateinit var banner: LinearLayout
    private lateinit var btBanner: LinearLayout
    private lateinit var btBannerText: TextView
    private lateinit var upd: LinearLayout
    private lateinit var updText: TextView
    private val updater by lazy { com.chodang.staff.Updater(this, "staff-alert.apk") }
    @Volatile private var lastBtStatus = BluetoothAudioGuard.BtStatus("disconnected", "매장주방홈미니")
    private val btGuard by lazy {
        BluetoothAudioGuard(
            this,
            port,
            { host?.takeIf { !it.contains(':') } },
            onBanner = { show, text ->
                btBannerText.text = text.ifEmpty { "주방 스피커 블루투스 연결 끊김 · 터치해 재연결" }
                btBanner.visibility = if (show) View.VISIBLE else View.GONE
            },
            onStatus = { st ->
                lastBtStatus = st
                pushBtStatusToWeb(st)
            }
        )
    }

    private inner class KdsBtBridge {
        @JavascriptInterface
        fun getStatusJson(): String = JSONObject()
            .put("state", lastBtStatus.state)
            .put("name", lastBtStatus.name)
            .toString()

        @JavascriptInterface
        fun reconnect() {
            handler.post {
                btGuard.connectHomeMini("상단 인디케이터 재연결")
            }
        }

        @JavascriptInterface
        fun refresh() {
            handler.post {
                btGuard.refreshStatus()
                pushBtStatusToWeb(btGuard.currentStatus())
            }
        }

        @JavascriptInterface
        fun exitToStaff() {
            handler.post { confirmExitToStaff() }
        }
    }

    private fun confirmExitToStaff() {
        android.app.AlertDialog.Builder(this@KdsActivity)
            .setTitle("주방 모드로 바꿀까요?")
            .setMessage("이 기기가 주방 모드 화면으로 돌아갑니다.")
            .setPositiveButton("바꾸기") { _, _ -> ModeSwitch.toStaff(this@KdsActivity) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun pushBtStatusToWeb(st: BluetoothAudioGuard.BtStatus) {
        if (!::web.isInitialized || !pageLoaded) return
        val js = "window.setKdsBtStatus&&window.setKdsBtStatus(${JSONObject.quote(st.state)},${JSONObject.quote(st.name)})"
        handler.post {
            runCatching { web.evaluateJavascript(js, null) }
        }
    }
    private val updateCheck = object : Runnable {
        override fun run() {
            updater.check { latest, cur -> upd.visibility = if (latest != null && latest > cur) View.VISIBLE else View.GONE }
            handler.postDelayed(this, 30 * 60_000L)
        }
    }
    private var host: String? = null

    /** 같은 와이파이 주소("192.168.0.9")면 8080 포트, 외부 주소("이름:포트")면 그대로 */
    private fun baseOf(h: String): String = if (h.contains(':')) "http://$h" else "http://$h:$port"

    /** 사장님 모드 기기에서만: 외부(LTE) 접속 주소 "호스트:포트" (설정이 없으면 null) */
    private fun extTarget(): String? = runCatching {
        val p = com.chodang.staff.Prefs(this)
        if (p.lteEnabled && p.extHost.isNotBlank() && p.extPort > 0) "${p.extHost.trim()}:${p.extPort}" else null
    }.getOrNull()

    private fun onWifi(): Boolean = runCatching {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(true)

    private var extTick = 0
    @Volatile private var searching = false
    @Volatile private var pageLoaded = false
    private var failCount = 0
    private val prefs get() = getSharedPreferences("kds", Context.MODE_PRIVATE)

    private val watchdog = object : Runnable {
        override fun run() {
            val h = host
            thread {
                val ok = h != null && (alive(h) || alive(h))
                handler.post {
                    if (ok) {
                        failCount = 0
                        banner.visibility = View.GONE
                        // 외부(LTE) 주소로 붙어 있는 동안은 가끔 매장 와이파이가 다시 잡히는지 확인 (조용히)
                        if (h != null && h.contains(':') && ++extTick % 4 == 0) find(true)
                    } else {
                        failCount++
                        if (pageLoaded) banner.visibility = View.VISIBLE
                        if (failCount >= 2) find()
                    }
                }
            }
            handler.postDelayed(this, 20_000)
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun roundRect(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0 && strokeColor != 0) setStroke(dp(strokeDp), strokeColor)
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val bgCanvas = Color.parseColor("#0B0F17")
        val cardSurface = Color.parseColor("#151B26")
        val cardBorder = Color.parseColor("#263042")
        val textPrimary = Color.parseColor("#F8FAFC")
        val textSecondary = Color.parseColor("#94A3B8")
        val emerald = Color.parseColor("#10B981")

        web = WebView(this).apply {
            setBackgroundColor(bgCanvas)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            settings.userAgentString = settings.userAgentString + " ChodangKDS"
            addJavascriptInterface(KdsBtBridge(), "KdsBt")
            // confirm() 창을 띄우려면 WebChromeClient 가 필요함 (없으면 '사장님 호출' 확인창이 조용히 취소됨)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return true
                    val h = uri.host?.lowercase().orEmpty()
                    val allowed = (uri.scheme == "http" || uri.scheme == "https") && (
                        (host != null && h == host!!.substringBefore(':').lowercase()) ||
                            h == "127.0.0.1" || h == "localhost" ||
                            h.startsWith("192.168.") || h.startsWith("10.")
                        )
                    return !allowed
                }
                override fun onPageFinished(v: WebView?, url: String?) {
                    pageLoaded = true
                    failCount = 0
                    banner.visibility = View.GONE
                    pushBtStatusToWeb(lastBtStatus)
                    btGuard.refreshStatus()
                }
                @Deprecated("Deprecated in Java")
                override fun onReceivedError(v: WebView?, code: Int, d: String?, url: String?) {
                    sendLog("화면 오류($code): ${d ?: ""}")
                    if (!pageLoaded) find() else banner.visibility = View.VISIBLE
                }
            }
        }

        // Branded dark loading / searching status card
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@KdsActivity).apply {
                text = "KDS"
                setTextColor(Color.WHITE)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                background = roundRect(emerald, 8)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            })
            addView(TextView(this@KdsActivity).apply {
                text = "주방 주문판"
                setTextColor(textPrimary)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), 0, 0, 0)
            })
        }

        msgSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(emerald)
        }
        msgAlertIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_kds_alert_circle)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
            visibility = View.GONE
        }
        val statusIconSlot = FrameLayout(this).apply {
            addView(msgSpinner, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
            addView(msgAlertIcon, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        }

        msgTitle = TextView(this).apply {
            text = "매장 포스기를 찾고 있어요"
            setTextColor(textPrimary)
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        msgSub = TextView(this).apply {
            text = "포스기와 같은 Wi-Fi에 연결되어 있는지 확인해 주세요"
            setTextColor(textSecondary)
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        msgHint = TextView(this).apply {
            text = "네트워크 자동 검색 중…"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundRect(Color.parseColor("#1C2433"), 999, cardBorder, 1)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundRect(cardSurface, 24, cardBorder, 1)
            elevation = dp(8).toFloat()
            setPadding(dp(36), dp(30), dp(36), dp(30))
            addView(brandRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(statusIconSlot, LinearLayout.LayoutParams(dp(56), dp(56)).apply { topMargin = dp(24) })
            addView(msgTitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
            addView(msgSub, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(msgHint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
            addView(TextView(this@KdsActivity).apply {
                text = "주방 모드로 돌아가기"
                setTextColor(textSecondary)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                background = roundRect(Color.parseColor("#1C2433"), 999, cardBorder, 1)
                setOnClickListener { confirmExitToStaff() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        }

        loadingOverlay = FrameLayout(this).apply {
            setBackgroundColor(bgCanvas)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            val cardW = minOf(dp(440), (resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(dp(260)))
            addView(statusCard, FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            visibility = View.GONE
        }

        // Floating glass-feel top reconnect pill
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(Color.parseColor("#EBDC2626"), 999, Color.parseColor("#66FCA5A5"), 1)
            elevation = dp(8).toFloat()
            setPadding(dp(16), dp(9), dp(18), dp(9))
            addView(ImageView(this@KdsActivity).apply {
                setImageResource(R.drawable.ic_kds_alert_circle)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(TextView(this@KdsActivity).apply {
                text = "포스기 연결 확인 중 · 기존 주문표 유지"
                setTextColor(Color.WHITE)
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            })
            visibility = View.GONE
        }

        // Bluetooth Home Mini disconnected warning banner (tap to reconnect)
        btBannerText = TextView(this).apply {
            text = "매장 홈미니 블루투스 연결 끊김 · 터치해 재연결"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        btBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(Color.parseColor("#EBD97706"), 999, Color.parseColor("#88FDE68A"), 1)
            elevation = dp(8).toFloat()
            setPadding(dp(16), dp(9), dp(18), dp(9))
            addView(ImageView(this@KdsActivity).apply {
                setImageResource(R.drawable.ic_kds_alert_circle)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(btBannerText)
            visibility = View.GONE
            setOnClickListener {
                btBannerText.text = "매장 홈미니 블루투스 재연결 시도 중…"
                btGuard.connectHomeMini("수동 재연결")
            }
        }

        // Floating update toast chip
        updText = TextView(this).apply {
            text = "새 버전 업데이트"
            setTextColor(Color.parseColor("#0F172A"))
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }
        val updBg = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#330F172A")),
            roundRect(Color.parseColor("#F59E0B"), 999, Color.parseColor("#FCD34D"), 1),
            roundRect(Color.WHITE, 999)
        )
        upd = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = updBg
            elevation = dp(8).toFloat()
            setPadding(dp(16), dp(11), dp(18), dp(11))
            addView(ImageView(this@KdsActivity).apply {
                setImageResource(R.drawable.ic_kds_download)
                imageTintList = ColorStateList.valueOf(Color.parseColor("#0F172A"))
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(updText)
            visibility = View.GONE
            setOnClickListener { updater.install { m -> updText.text = m } }
        }

        setContentView(FrameLayout(this).apply {
            setBackgroundColor(bgCanvas)
            addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(loadingOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(banner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(12) })
            addView(btBanner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(58) })
            addView(upd, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(20), dp(86)) })
        })
        handler.post(updateCheck)
        host = prefs.getString("host", null)?.takeIf { !it.contains(':') || extTarget() != null }
        if (host == null && prefs.contains("host")) {
            prefs.edit().remove("host").apply()
        }
        if (host != null) {
            open(host!!)
            if (onWifi()) find(true)
        } else {
            find()
        }
        handler.postDelayed(watchdog, 20_000)
        if (android.os.Build.VERSION.SDK_INT >= 31 && !btGuard.hasBtPermission()) {
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 101)
        } else {
            btGuard.start()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            if (btGuard.hasBtPermission()) btGuard.start() else btGuard.refreshStatus()
        }
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.apply {
                hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        btGuard.refreshStatus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {}

    /** 직원 모드로 돌아가는 숨은 동작: 화면 왼쪽 위 모서리를 3초 안에 5번 누르기 (터치는 화면에도 그대로 전달됨) */
    private val cornerTaps = ArrayList<Long>()
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.action == android.view.MotionEvent.ACTION_DOWN && ev.x < dp(90) && ev.y < dp(90)) {
            val now = System.currentTimeMillis()
            cornerTaps.add(now); cornerTaps.removeAll { now - it > 3000L }
            if (cornerTaps.size >= 5) { cornerTaps.clear(); ModeSwitch.toStaff(this); return true }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() { btGuard.stop(); handler.removeCallbacksAndMessages(null); super.onDestroy() }

    private fun showSearchingState() {
        loadingOverlay.visibility = View.VISIBLE
        msgSpinner.visibility = View.VISIBLE
        msgAlertIcon.visibility = View.GONE
        msgTitle.text = "매장 포스기를 찾고 있어요"
        msgSub.text = "포스기와 같은 Wi-Fi에 연결되어 있는지 확인해 주세요"
        msgHint.text = "네트워크 자동 검색 중…"
        msgHint.setTextColor(Color.parseColor("#34D399"))
    }

    private fun showNotFoundState() {
        loadingOverlay.visibility = View.VISIBLE
        msgSpinner.visibility = View.GONE
        msgAlertIcon.visibility = View.VISIBLE
        msgTitle.text = "포스기를 찾지 못했어요"
        msgSub.text = "포스기의 '서빙 매니저' 앱이 켜져 있는지,\n같은 Wi-Fi에 연결되어 있는지 확인해 주세요"
        msgHint.text = "10초 뒤 자동으로 다시 찾습니다"
        msgHint.setTextColor(Color.parseColor("#FCA5A5"))
    }

    private fun open(h: String) {
        loadingOverlay.visibility = View.GONE
        banner.visibility = View.GONE
        failCount = 0
        web.loadUrl("${baseOf(h)}/")
    }

    /** 같은 와이파이(앞 3자리 같은 주소)에서 주방 화면 서버를 찾고, 못 찾으면(사장님 모드만) 외부(LTE) 주소로 붙어 봅니다. background=true 면 화면 표시 없이 조용히 */
    private fun find(background: Boolean = false) {
        if (searching) return
        searching = true
        if (!background) {
            if (!pageLoaded) {
                showSearchingState()
            } else {
                banner.visibility = View.VISIBLE
            }
        }
        thread {
            val cur = host
            val found = AtomicReference<String?>(if (cur != null && !cur.contains(':') && alive(cur)) cur else null)
            if (found.get() == null && onWifi()) {
                val prefix = myPrefix()
                if (prefix != null) {
                    val pool = Executors.newFixedThreadPool(32)
                    (1..254).forEach { i ->
                        pool.execute { if (found.get() == null && alive("$prefix.$i")) found.compareAndSet(null, "$prefix.$i") }
                    }
                    pool.shutdown()
                    pool.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS)
                    pool.shutdownNow()
                }
            }
            if (found.get() == null) {
                val ext = extTarget()
                if (ext != null && (alive(ext) || alive(ext))) found.set(ext)
            }
            handler.post {
                searching = false
                val h = found.get()
                if (h != null) {
                    val changed = host != h
                    host = h; prefs.edit().putString("host", h).apply()
                    if (changed || !pageLoaded) open(h) else if (!background) { loadingOverlay.visibility = View.GONE; banner.visibility = View.GONE; failCount = 0 }
                    sendLog(if (h.contains(':')) "포스기 연결됨 (외부 LTE)" else "포스기 연결됨 ($h)")
                } else if (!background) {
                    if (!pageLoaded) {
                        showNotFoundState()
                    }
                    handler.postDelayed({ find() }, 10_000)
                }
            }
        }
    }

    private fun alive(h: String): Boolean = try {
        (URL("${baseOf(h)}/api/state").openConnection() as HttpURLConnection).run {
            if (h.contains(':')) { connectTimeout = 2500; readTimeout = 3500 } else { connectTimeout = 700; readTimeout = 1500 }
            val ok = responseCode == 200 && inputStream.bufferedReader().readText().contains("\"tickets\"")
            disconnect(); ok
        }
    } catch (_: Exception) { false }

    private fun sendLog(text: String) {
        val h = host ?: return
        thread(isDaemon = true) {
            runCatching {
                val q = java.net.URLEncoder.encode(text, "UTF-8")
                (URL("${baseOf(h)}/api/log?app=kds&msg=$q").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"; connectTimeout = 1000; readTimeout = 1500
                    responseCode; disconnect()
                }
            }
        }
    }

    private fun myPrefix(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress?.substringBeforeLast('.')
    }.getOrNull()
}

package com.chodang.staff.tablet

import android.annotation.SuppressLint
import com.chodang.staff.ModeSwitch
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 초당메뉴판 (태블릿 주문) 껍데기 앱: 한 번 설치하면 화면·메뉴는 포스기에서 받아 씁니다.
 * - 직원 화면은 가로, 손님 화면은 세로(웹 화면이 알려 주면 자동 전환) · 전체 화면 · 화면 안 꺼짐 · 뒤로가기 막기
 * - 화면 고정(앱 고정): 직원 화면의 '화면 고정' 버튼으로 켜고 끔 (영업 외 시간엔 풀어서 개인 용도로 사용)
 * - 전원 버튼으로 화면을 끄면 즉시 손님 화면을 지우고, 다시 켜면 직원용 대기 화면부터 시작
 * - 포스기 주소를 기억하고, 끊기면 같은 와이파이에서 포스기(8080)를 다시 찾음
 */
class TabletActivity : Activity() {

    private val port = 8080
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private lateinit var loading: FrameLayout
    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var upd: TextView
    private lateinit var connBanner: LinearLayout
    private lateinit var connBannerText: TextView
    private val updater by lazy { com.chodang.staff.Updater(this, "staff-alert.apk") }
    private val prefs get() = getSharedPreferences("tablet", Context.MODE_PRIVATE)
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

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                // 직원이 태블릿을 회수해 전원 버튼으로 끄면 → 손님 주문 내용을 바로 지움
                Intent.ACTION_SCREEN_OFF -> js("window.chodangReset&&window.chodangReset()")
                // 다시 켜면 직원용 대기 화면(이미 리셋됨) + 연결 새로 확인
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    js("window.chodangWake&&window.chodangWake()")
                    hideBars()
                }
            }
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            val h = host
            thread {
                val ok = h != null && (alive(h) || alive(h))
                handler.post {
                    if (ok) {
                        failCount = 0
                        if (h != null && h.contains(':') && (onWifi() || extTarget() == null || ++extTick % 4 == 0)) find(true)   // 외부(LTE) 연결 중: 매장 와이파이가 다시 잡히거나 LTE 꺼지면 LAN 복귀
                    } else { failCount++; if (failCount >= 2) find() }
                }
            }
            handler.postDelayed(this, 30_000)
        }
    }

    private val updateCheck = object : Runnable {
        override fun run() {
            updater.check { latest, cur -> updAvailable = latest != null && latest > cur; refreshUpd() }
            handler.postDelayed(this, 60 * 60_000L)
        }
    }

    /** 웹 화면에서 부르는 기능 */
    inner class Bridge {
        @JavascriptInterface fun deviceId(): String {
            var id = prefs.getString("device", null)
            if (id.isNullOrEmpty()) { id = UUID.randomUUID().toString(); prefs.edit().putString("device", id).apply() }
            return id
        }
        @JavascriptInterface fun version(): String = runCatching { updater.currentCode().toString() }.getOrDefault("")
        @JavascriptInterface fun isPinned(): Boolean = pinned()
        @JavascriptInterface fun togglePin() { handler.post { if (pinned()) runCatching { stopLockTask() } else runCatching { startLockTask() } } }
        @JavascriptInterface fun onScreen(id: String) {
            handler.post {
                curScreen = id; refreshUpd()
                // 직원 화면(s1)은 가로, 손님 화면(s2·s3)은 세로로 자동 전환
                requestedOrientation = if (id == "s1") ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        }
        /** 직원 화면 설정에서 '직원 앱으로 전환' */
        @JavascriptInterface fun exitMode() { handler.post { ModeSwitch.toStaff(this@TabletActivity) } }
        @JavascriptInterface fun changeHost() { handler.post { askHost() } }
    }

    private var curScreen = "s1"
    private var updAvailable = false
    /** 업데이트 버튼은 직원 화면(s1)에서만 보임 */
    private fun refreshUpd() { upd.visibility = if (updAvailable && curScreen == "s1") View.VISIBLE else View.GONE }

    private fun pinned(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return if (Build.VERSION.SDK_INT >= 23) am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        else @Suppress("DEPRECATION") am.isInLockTaskMode
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val hanji = Color.parseColor("#FAF7F2")
        val wood = Color.parseColor("#7A4B2A")
        WebView.setWebContentsDebuggingEnabled(true)
        web = WebView(this).apply {
            setBackgroundColor(hanji)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.textZoom = 100
            settings.userAgentString = settings.userAgentString + " ChodangTablet"
            isLongClickable = false
            setOnLongClickListener { true }
            isHapticFeedbackEnabled = false
            addJavascriptInterface(Bridge(), "TabletShell")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    // 매장 포스기 화면 밖으로는 못 나가게 (손님이 다른 사이트로 새지 않도록)
                    val u = request?.url ?: return true
                    val h = u.host?.lowercase().orEmpty()
                    return !((u.scheme == "http") && (h == host?.substringBefore(':')?.lowercase() || h.startsWith("192.168.") || h.startsWith("10.")))
                }
                override fun onPageFinished(v: WebView?, url: String?) {
                    pageLoaded = true; failCount = 0
                    loading.visibility = View.GONE
                    connBanner.visibility = View.GONE
                }
                @Deprecated("Deprecated in Java")
                override fun onReceivedError(v: WebView?, code: Int, d: String?, url: String?) {
                    if (pageLoaded) {
                        connBannerText.text = "포스기와 연결이 잠시 끊겼어요. 다시 찾고 있습니다"
                        connBanner.visibility = View.VISIBLE
                    } else {
                        showSearching("포스기와 연결이 끊겼어요", "포스기의 '서빙매니저' 앱이 켜져 있는지, 같은 와이파이인지 확인해 주세요")
                    }
                    // WebView 블록 안에서 handler 는 WebView 의 getHandler()(연결 전엔 null)로 잡히므로 액티비티 것을 명시
                    this@TabletActivity.handler.postDelayed({ find(pageLoaded) }, 3000)
                }
            }
        }

        spinner = ProgressBar(this)
        title = TextView(this).apply { textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#1F1D1A")); gravity = Gravity.CENTER }
        sub = TextView(this).apply { textSize = 15f; setTextColor(Color.parseColor("#7C746B")); gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) }
        val brand = TextView(this).apply { text = "초당예반"; textSize = 30f; typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD); setTextColor(wood); gravity = Gravity.CENTER }
        val manual = TextView(this).apply {
            text = "포스기 주소 직접 입력"; textSize = 14.5f; setTextColor(wood); gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setStroke(dp(1), Color.parseColor("#E6DDD2")); setColor(Color.WHITE) }
            setOnClickListener { askHost() }
        }
        // 포스기를 못 찾아도(LTE 등) 항상 보이는 나가기 버튼: 직원 앱으로 돌아감
        val toStaff = TextView(this).apply {
            text = "직원 앱으로 돌아가기"; textSize = 14.5f; setTextColor(wood); gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setStroke(dp(1), Color.parseColor("#E6DDD2")); setColor(Color.WHITE) }
            setOnClickListener { ModeSwitch.toStaff(this@TabletActivity) }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(32), dp(32), dp(32), dp(28))
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Color.WHITE); setStroke(dp(1), Color.parseColor("#E6DDD2")) }
            addView(brand)
            addView(spinner, LinearLayout.LayoutParams(dp(44), dp(44)).apply { topMargin = dp(22) })
            addView(title, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
            addView(sub)
            addView(manual, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(20) })
            addView(toStaff, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
        }
        loading = FrameLayout(this).apply {
            setBackgroundColor(hanji)
            addView(card, FrameLayout.LayoutParams(minOf(dp(460), resources.displayMetrics.widthPixels - dp(48)), -2, Gravity.CENTER))
        }
        upd = TextView(this).apply {
            text = "새 버전 업데이트"; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setColor(wood) }
            visibility = View.GONE
            setOnClickListener { updater.install { m -> text = m } }
        }
        connBannerText = TextView(this).apply {
            textSize = 13.5f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val connRetry = TextView(this).apply {
            text = "다시 연결"; textSize = 13.5f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            minHeight = dp(40); setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setStroke(dp(1), Color.WHITE) }
            setOnClickListener { connBanner.visibility = View.GONE; pageLoaded = false; find(false) }
        }
        connBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#B83B2A"))
            setPadding(dp(16), dp(10), dp(12), dp(10))
            visibility = View.GONE
            addView(connBannerText)
            addView(connRetry)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(hanji)
            addView(web, FrameLayout.LayoutParams(-1, -1))
            addView(connBanner, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(loading, FrameLayout.LayoutParams(-1, -1))
            // 업데이트 버튼은 직원 화면(s1) 상단 중앙에 배치해 하단 바·메뉴와 겹치지 않게 함
            addView(upd, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(0, dp(12), 0, 0) })
        })

        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screenReceiver, f)

        host = prefs.getString("host", null)
        if (host?.contains(':') == true && extTarget() == null) {
            host = null
            prefs.edit().remove("host").apply()
        }
        showSearching("매장 포스기를 찾고 있어요", "포스기와 같은 와이파이에 연결되어 있는지 확인해 주세요")
        if (host != null && !(host!!.contains(':') && onWifi())) open(host!!) else find()
        handler.postDelayed(watchdog, 30_000)
        handler.postDelayed(updateCheck, 10_000)
    }

    private fun isKioskPermitted(): Boolean = runCatching {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        dpm.isLockTaskPermitted(packageName)
    }.getOrDefault(false)

    override fun onResume() {
        super.onResume()
        hideBars()
        if (isKioskPermitted() && !pinned()) runCatching { startLockTask() }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.apply {
                hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    /** 하드웨어 뒤로가기 막기 (손님 화면에서 나가는 방법은 상단 로고 2초 누르기뿐) */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {}
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun js(code: String) {
        if (!::web.isInitialized) return
        handler.post { runCatching { web.evaluateJavascript(code, null) } }
    }

    private fun showSearching(t: String, s: String) {
        if (pageLoaded) return
        loading.visibility = View.VISIBLE
        spinner.visibility = View.VISIBLE
        title.text = t; sub.text = s
    }

    private fun open(h: String) {
        failCount = 0
        web.loadUrl("${baseOf(h)}/tablet")
    }

    private fun askHost() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(host ?: "192.168.0.")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("포스기 주소")
            .setMessage("포스기 '서빙매니저' 앱 화면에 나오는 주소의 숫자 부분 (예: 192.168.0.39)")
            .setView(input)
            .setPositiveButton("연결") { _, _ ->
                val raw = input.text.toString().trim().removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore('?')
                val h = if (raw.endsWith(":8080")) raw.removeSuffix(":8080") else raw
                if (h.isNotEmpty()) { host = h; prefs.edit().putString("host", h).apply(); pageLoaded = false; open(h) }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 같은 와이파이(앞 3자리 같은 주소)에서 포스기 서버를 찾고, 못 찾으면(사장님 모드만) 외부(LTE) 주소로 붙어 봅니다. background=true 면 화면 표시 없이 조용히 */
    private fun find(background: Boolean = false) {
        if (searching) return
        searching = true
        if (!background) showSearching("매장 포스기를 찾고 있어요", "포스기와 같은 와이파이에 연결되어 있는지 확인해 주세요")
        thread {
            val cur = host
            val found = AtomicReference<String?>(if (cur != null && !cur.contains(':') && alive(cur)) cur else null)
            if (found.get() == null && onWifi()) {
                val prefix = myPrefix()
                if (prefix != null) {
                    val pool = Executors.newFixedThreadPool(32)
                    (1..254).forEach { i -> pool.execute { if (found.get() == null && alive("$prefix.$i")) found.compareAndSet(null, "$prefix.$i") } }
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
                    connBanner.visibility = View.GONE
                    val changed = host != h
                    host = h; prefs.edit().putString("host", h).apply()
                    if (changed || !pageLoaded) open(h)
                } else if (!background) {
                    if (!pageLoaded) { spinner.visibility = View.GONE; title.text = "포스기를 찾지 못했어요"; sub.text = "10초 뒤 다시 찾아요. 계속 안 되면 '포스기 주소 직접 입력'을 눌러 주세요" }
                    handler.postDelayed({ find() }, 10_000)
                }
            }
        }
    }

    private fun alive(h: String): Boolean = try {
        (URL("${baseOf(h)}/api/tablet/wait").openConnection() as HttpURLConnection).run {
            if (h.contains(':')) { connectTimeout = 2500; readTimeout = 3500 } else { connectTimeout = 700; readTimeout = 1500 }
            val ok = responseCode == 200 && inputStream.bufferedReader().readText().contains("\"bowls\"")
            disconnect(); ok
        }
    } catch (_: Exception) { false }

    private fun myPrefix(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress?.substringBeforeLast('.')
    }.getOrNull()
}

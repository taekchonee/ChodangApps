package com.chodang.staff

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.chodang.staff.balju.BaljuDailyAlarm
import com.chodang.staff.balju.BaljuScheduledSend
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 초당예반 직원 앱 메인 화면 (하이브리드 WebView + Native Service 아키텍처).
 * - 상단 앱바(연결 상태 필 · 매출 배지 · 소리 확인 · 알림 종 칩 · ⚙️ 설정) 및 설정 화면: Native 유지
 * - 본문 탭(주방 현황 · 레시피 · 직접 방송 · 사장님 전용 발주): WebView(`http://<activeBase>/staff`, 오프라인 시 내장 `staff.html` 폴백)
 * - 백그라운드 롱폴링/TTS(`AlertService`), 위젯(`RiceWidgetProvider`), 자가 업데이트(`Updater`)는 100% Native 유지
 */
class MainActivity : Activity() {

    companion object {
        const val TAB_BALJU = 3
        const val EXTRA_OPEN_TAB = "openTab"
        const val EXTRA_BALJU_REFRESH = "baljuRefresh"
        private const val LOCAL_FALLBACK_URL = "file:///android_asset/staff.html"
        private const val REQ_BACKUP_EXPORT = 7301
        private const val REQ_BACKUP_IMPORT = 7302
    }

    private lateinit var prefs: Prefs

    // 상단 앱바 & WebView
    private lateinit var mainAppBar: View
    private lateinit var statusPill: UiKit.StatusPill
    private lateinit var salesPill: TextView
    private lateinit var bellBtn: FrameLayout
    private lateinit var webView: WebView
    private lateinit var bridge: StaffBridge
    private lateinit var settingsView: View
    /** 화면 맨 위 5개 모드 막대 (직원·서버·KDS·테이블오더·사장님) */
    private var modeBar: UiKit.SegmentedControl? = null
    private var roleApply: ((String) -> Unit)? = null
    private var modeWrap: View? = null
    private var statusTopInset = 0
    /** 사장님 설정 상단 '연결된 직원 폰' 카드·고급 LTE 묶음 (사장님 모드에서만 보임) */
    private var lteBoxView: View? = null
    private var phoneBoxView: View? = null
    private var phoneListView: LinearLayout? = null
    private var phoneCountBadge: TextView? = null
    private lateinit var voiceBannerView: LinearLayout
    private lateinit var voiceBannerTitle: TextView
    private lateinit var voiceBannerSub: TextView
    private lateinit var voiceDockView: LinearLayout
    private lateinit var voiceFab: TextView
    private lateinit var dockOrderBtn: LinearLayout
    private lateinit var dockOrderLabel: TextView
    private lateinit var dockWalkieBtn: LinearLayout
    private lateinit var dockWalkieLabel: TextView
    private var navBottomInset = 0
    private var imeVisible = false
    private var pendingBackupExportJson: String? = null
    private lateinit var settingsBarWrap: View
    private lateinit var settingsScroll: ScrollView

    // 설정 화면 뷰
    private lateinit var settingsConnPill: UiKit.StatusPill
    private lateinit var settingsModeBadge: TextView
    private lateinit var settingsSummarySub: TextView
    private lateinit var setupCard: LinearLayout
    private lateinit var setupNotifBadge: TextView
    private lateinit var setupBatBadge: TextView
    private lateinit var menuSwitch: Switch
    private lateinit var baljuSettingsDivider: View
    private lateinit var baljuSettingsRow: View
    private lateinit var rateText: TextView
    private lateinit var rateBar: SeekBar

    private var showingSettings = false
    private var previewMode = false
    private var loadedBase = ""
    private var usingFallback = false
    private var remoteFailedBase = ""
    private var remoteFailedAt = 0L
    private var pageReady = false
    private var pendingTabOpen: Pair<String, Boolean>? = null
    private var lastPushedSig = ""

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = UiKit.dp(this, v)
    private fun dpF(v: Float) = UiKit.dpF(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        val handlingCrash = java.util.concurrent.atomic.AtomicBoolean(false)
        Thread.setDefaultUncaughtExceptionHandler { threadRef, e ->
            if (handlingCrash.compareAndSet(false, true)) {
                val trace = android.util.Log.getStackTraceString(e).take(400)
                val base = runCatching { AlertService.baseUrl(Prefs(applicationContext)) }.getOrDefault("")
                if (base.isNotEmpty()) {
                    val sender = thread(isDaemon = true, name = "crash-log") {
                        runCatching {
                            val q = URLEncoder.encode("CRASH: ${e.javaClass.simpleName}: ${e.message} | $trace", "UTF-8")
                            (URL("$base/api/log?app=staff&msg=$q").openConnection() as HttpURLConnection).run {
                                requestMethod = "POST"; connectTimeout = 800; readTimeout = 1000
                                responseCode; disconnect()
                            }
                        }
                    }
                    runCatching { sender.join(1200) }
                }
            }
            if (prevCrashHandler != null) {
                prevCrashHandler.uncaughtException(threadRef, e)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        prefs = Prefs(this)
        previewMode = PreviewPosServer.isPreviewEnvironment()
        if (previewMode) {
            PreviewPosServer.start(this)
            val sp = getSharedPreferences("preview_state", Context.MODE_PRIVATE)
            if (!sp.getBoolean("init", false)) {
                prefs.on = true
                prefs.ownerMode = true
                prefs.setupDone = true
                sp.edit().putBoolean("init", true).apply()
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_CANVAS)
        }

        // ---- 상단 브랜드 앱바 (Native 유지) ----
        mainAppBar = buildMainAppBar()
        root.addView(mainAppBar)
        root.addView(buildModeBar())
        voiceBannerView = buildVoiceBanner()
        root.addView(voiceBannerView)

        // ---- 본문 컨테이너 (WebView + Native 설정) ----
        val body = FrameLayout(this)
        webView = buildWebView()
        settingsView = buildSettings()
        body.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(settingsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 워키토키 바: 평소에는 숨겨 두고, 화면을 스크롤할 때만 아래에서 올라온다 (본문 위에 겹침)
        voiceDockView = buildVoiceDock().apply { visibility = View.GONE }
        body.addView(voiceDockView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // 평소에는 작은 마이크 버튼 하나만 보이고, 누르면 워키토키 바가 올라온다
        voiceFab = TextView(this).apply {
            text = "🎙"
            gravity = Gravity.CENTER
            textSize = 22f
            setTextColor(UiColors.BG_SURFACE)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(UiColors.PRIMARY)
            }
            elevation = dpF(4f)
            setOnClickListener { toggleVoiceDock() }
            visibility = View.GONE
        }
        body.addView(voiceFab, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.BOTTOM or Gravity.END).apply { rightMargin = dp(14); bottomMargin = dp(14) })
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        runCatching {
            UiKit.setupLightStatusBar(this)
            // 설정 화면에서는 위 앱바가 숨겨지고 모드 막대가 맨 위가 되므로, 그때는 모드 막대가 상태 표시줄 높이를 비켜 가야 함
            // (설정 제목 줄은 모드 막대 아래라서 따로 비키지 않음)
            UiKit.applyEdgeToEdgeInsets(
                root = root,
                topViews = listOf(mainAppBar),
                bottomViews = listOf(voiceDockView, settingsScroll),
                onTop = { top -> statusTopInset = top; applyModeBarInset() },
                onBottom = { bot, ime ->
                    navBottomInset = bot
                    imeVisible = ime
                    updateVoiceChrome(AlertService.voiceState)
                }
            )
        }

        bridge.register()
        syncOwnerFeatures()
        BaljuScheduledSend.arm(this)
        showSettings(needsSetup())
        loadStaffPage(force = true)
        handleLaunchIntent(intent)
        if (prefs.on && !previewMode) startAlerts()
        refresh()
    }

    private fun isTrustedWebUri(uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "file") {
            return uri.toString().startsWith("file:///android_asset/staff.html")
        }
        if (scheme != "http" && scheme != "https") return false
        val h = uri.host?.lowercase().orEmpty()
        val ext = prefs.extHost.trim().lowercase()
        val lanHost = prefs.host.trim().lowercase()
        return h == "127.0.0.1" || h == "localhost" ||
            h.startsWith("192.168.") || h.startsWith("10.") ||
            (lanHost.isNotEmpty() && h == lanHost) ||
            (ext.isNotEmpty() && h == ext)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(): WebView {
        val wv = WebView(this).apply {
            setBackgroundColor(UiColors.BG_CANVAS)
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            webChromeClient = WebChromeClient()
        }
        bridge = StaffBridge(
            act = this,
            prefs = prefs,
            webView = wv,
            isConnected = { connected() },
            getActiveBaseUrl = { activeBaseUrl() },
            getAlertStatusText = { alertStatusText() },
            previewMode = previewMode,
            onEnableAlerts = {
                prefs.on = true
                if (!previewMode) startAlerts()
                toast("알림 켬")
                refresh()
            },
            onUpdateSales = { total -> updateSalesPill(total) },
            onOpenSettings = { showSettings(true) },
            onScroll = {}
        )
        wv.addJavascriptInterface(bridge, "StaffBridge")
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                if (isTrustedWebUri(uri)) return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme == "http" || scheme == "https") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (usingFallback && url != LOCAL_FALLBACK_URL) return
                pageReady = true
                lastPushedSig = ""
                bridge.pushNativeState()
                pendingTabOpen?.let { (tabName, forceRefresh) ->
                    pendingTabOpen = null
                    bridge.evalJs("window.__openTab && window.__openTab(${JSONObject.quote(tabName)}, $forceRefresh)")
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true && !usingFallback) {
                    fallbackToLocal(view, loadedBase)
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                val code = errorResponse?.statusCode ?: 0
                if (request?.isForMainFrame == true && code >= 400 && !usingFallback) {
                    fallbackToLocal(view, loadedBase)
                }
            }
        }
        return wv
    }

    private fun fallbackToLocal(view: WebView?, failedBase: String) {
        usingFallback = true
        if (failedBase.isNotEmpty()) {
            remoteFailedBase = failedBase
            remoteFailedAt = System.currentTimeMillis()
        }
        loadedBase = ""
        pageReady = false
        view?.loadUrl(LOCAL_FALLBACK_URL)
    }

    private fun canTryRemote(base: String, force: Boolean): Boolean {
        if (base.isEmpty()) return false
        if (force || remoteFailedBase != base) return true
        return System.currentTimeMillis() - remoteFailedAt >= 60_000L
    }

    private fun loadStaffPage(force: Boolean = false) {
        val base = if (connected()) activeBaseUrl().trimEnd('/') else ""
        if (canTryRemote(base, force)) {
            if (force || usingFallback || loadedBase != base) {
                usingFallback = false
                if (force) {
                    remoteFailedBase = ""
                    remoteFailedAt = 0L
                }
                loadedBase = base
                pageReady = false
                webView.loadUrl("$base/staff?t=${System.currentTimeMillis()}")
            }
        } else if (force || (!usingFallback && loadedBase.isEmpty())) {
            usingFallback = true
            loadedBase = ""
            pageReady = false
            webView.loadUrl(LOCAL_FALLBACK_URL)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == StaffBridge.REQ_RESERVE_PERM && ::webView.isInitialized) {
            webView.evaluateJavascript("window.__onReservePerm && window.__onReservePerm()", null)
        }
        if (requestCode == 202) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                AlertService.instance?.ensureMicFgsIfNeeded()
                AlertService.instance?.syncRoleAndVoice()
                toast("마이크 권한 허용됨 · 이어폰 버튼 1회(클릭/길게 누르기)로 음성 명령 가능")
            } else {
                toast("마이크 권한이 거부되어 음성 주문을 사용할 수 없습니다")
            }
        }
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null || !prefs.ownerMode) return
        val openTab = intent.getIntExtra(EXTRA_OPEN_TAB, -1)
        val refreshBalju = intent.getBooleanExtra(EXTRA_BALJU_REFRESH, false)
        if (openTab == TAB_BALJU || refreshBalju) {
            showSettings(false)
            if (pageReady) {
                bridge.evalJs("window.__openTab && window.__openTab('balju', $refreshBalju)")
            } else {
                pendingTabOpen = "balju" to refreshBalju
            }
        }
    }

    private var autoUpdateChecked = false

    override fun onResume() {
        if (!autoUpdateChecked) { autoUpdateChecked = true; handler.postDelayed({ if (!isFinishing) autoUpdateCheck() }, 4000L) }
        super.onResume()
        AlertService.onVoiceStateListener = { info ->
            runOnUiThread { if (!isFinishing) updateVoiceChrome(info) }
        }
        updateVoiceChrome(AlertService.voiceState)
        handler.post(tick)
        if (pageReady) {
            bridge.pushNativeState()
            bridge.evalJs("window.__onBaljuChanged && window.__onBaljuChanged()")
        }
    }

    override fun onPause() {
        super.onPause()
        AlertService.onVoiceStateListener = null
        handler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        if (::bridge.isInitialized) bridge.destroy()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("StaffBridge")
            webView.destroy()
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BACKUP_EXPORT && resultCode == RESULT_OK) {
            val uri = data?.data
            val payload = pendingBackupExportJson
            pendingBackupExportJson = null
            if (uri != null && !payload.isNullOrEmpty()) {
                thread {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray(Charsets.UTF_8)) } != null
                    }.getOrDefault(false)
                    handler.post { toast(if (ok) "포스기 설정 백업 파일을 저장했어요" else "백업 파일 저장에 실패했어요") }
                }
            }
            return
        }
        if (requestCode == REQ_BACKUP_IMPORT && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                thread {
                    val raw = runCatching {
                        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.readText()
                    }.getOrNull().orEmpty()
                    handler.post {
                        if (raw.isBlank() || runCatching { JSONObject(raw) }.isFailure) {
                            toast("올바른 포스기 백업 파일(.json)이 아닙니다")
                            return@post
                        }
                        confirmRestoreBackup(raw)
                    }
                }
            }
            return
        }
        if (::bridge.isInitialized) bridge.onActivityResult(requestCode, resultCode, data)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingSettings) {
            showSettings(false)
            return
        }
        if (pageReady) {
            webView.evaluateJavascript("window.__handleBack ? window.__handleBack() : false") { res ->
                if (res != "true") {
                    @Suppress("DEPRECATION")
                    super.onBackPressed()
                }
            }
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------- 상단 앱바 (Native 유지) ----------------

    private fun buildMainAppBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_SURFACE)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(18), dp(8), dp(12), dp(8))
        }
        val titleGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleGroup.addView(UiKit.text(this, "초당예반", 20f, UiColors.TEXT_PRIMARY, bold = true))
        salesPill = UiKit.badge(this, "", UiColors.BG_SUBTLE, UiColors.TEXT_SECONDARY).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            }
        }
        titleGroup.addView(salesPill)
        statusPill = UiKit.StatusPill(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6)
            }
        }
        titleGroup.addView(statusPill)
        row.addView(titleGroup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val soundBtn = UiKit.iconButton(
            ctx = this,
            iconRes = R.drawable.ic_volume,
            desc = "소리 확인",
            iconColor = UiColors.TEXT_SECONDARY,
            bgColor = UiColors.BG_SUBTLE
        ) { soundCheck() }
        row.addView(soundBtn)

        bellBtn = UiKit.iconButton(
            ctx = this,
            iconRes = R.drawable.ic_bell,
            desc = "알림 켜기/끄기",
            iconColor = UiColors.PRIMARY,
            bgColor = UiColors.SUCCESS_SOFT_BG
        ) { toggleBell() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.leftMargin = dp(6)
        }
        row.addView(bellBtn)

        val settingsBtn = UiKit.iconButton(
            ctx = this,
            iconRes = R.drawable.ic_settings,
            desc = "설정",
            iconColor = UiColors.TEXT_SECONDARY,
            bgColor = Color.TRANSPARENT
        ) { showSettings(true) }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.leftMargin = dp(4)
        }
        row.addView(settingsBtn)

        wrap.addView(row)
        wrap.addView(View(this).apply {
            setBackgroundColor(UiColors.BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        })
        return wrap
    }

    private fun updateSalesPill(total: Long) {
        if (prefs.role == Prefs.ROLE_OWNER && total > 0L) {
            salesPill.text = "%.1f만".format(Locale.US, total / 10000.0)
            salesPill.visibility = View.VISIBLE
        } else {
            salesPill.visibility = View.GONE
        }
    }

    // ---------------- 화면 전환 & 상태 ----------------

    private fun activeBaseUrl(): String =
        if (previewMode) PreviewPosServer.BASE_URL else AlertService.baseUrl(prefs)

    private fun alertStatusText(): String =
        if (previewMode) (if (prefs.on) "포스 연결 시뮬레이션 받는 중" else "꺼짐") else AlertService.status

    private fun connected() =
        if (previewMode) prefs.on
        else prefs.on && AlertService.status.contains("받는 중") && AlertService.baseUrl(prefs).isNotEmpty()

    private fun syncOwnerFeatures() {
        val owner = prefs.ownerMode
        if (::baljuSettingsDivider.isInitialized) {
            baljuSettingsDivider.visibility = if (owner) View.VISIBLE else View.GONE
            baljuSettingsRow.visibility = if (owner) View.VISIBLE else View.GONE
        }
        BaljuDailyAlarm.schedule(this)
        if (pageReady) {
            lastPushedSig = ""
            bridge.pushNativeState()
        }
    }

    private fun showSettings(on: Boolean) {
        showingSettings = on
        settingsView.visibility = if (on) View.VISIBLE else View.GONE
        mainAppBar.visibility = if (on) View.GONE else View.VISIBLE
        webView.visibility = if (on) View.GONE else View.VISIBLE
        applyModeBarInset()
        updateVoiceChrome(AlertService.voiceState)
        refreshSetupCard()
        if (on && prefs.lteEnabled) {
            phoneListView?.let { loadPhoneList(it) }
        }
        val base = activeBaseUrl()
        if (on && base.isNotEmpty()) {
            thread {
                if (!prefs.hasAnnounceMenuPref) {
                    val cur = runCatching { JSONObject(http("GET", "$base/api/announce/menu")).optBoolean("on") }.getOrNull()
                    if (cur != null) {
                        prefs.announceMenu = cur
                        handler.post { menuSwitch.isChecked = cur }
                    }
                }
                val srvRate = runCatching { JSONObject(http("GET", "$base/api/tts/rate")).optDouble("rate", -1.0).toFloat() }.getOrNull()
                if (srvRate != null && srvRate in 0.5f..2.0f) {
                    handler.post {
                        prefs.rate = srvRate
                        if (::rateBar.isInitialized) {
                            rateBar.progress = kotlin.math.round((srvRate - 0.5f) * 10f).toInt().coerceIn(0, 15)
                        }
                        refresh()
                    }
                }
            }
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun isBatteryUnrestricted(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun needsSetup(): Boolean {
        if (previewMode) return false
        if (!prefs.setupDone) return true
        if (!hasNotificationPermission()) return true
        return !isBatteryUnrestricted()
    }

    // ---------------- Native 설정 화면 ----------------

    private fun buildSettings(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_CANVAS)
        }

        settingsBarWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_SURFACE)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(8), dp(6), dp(12), dp(6))
        }
        bar.addView(UiKit.iconButton(this, R.drawable.ic_back, "돌아가기", UiColors.TEXT_PRIMARY) {
            showSettings(false)
        })
        bar.addView(UiKit.text(this, "설정", 19.5f, UiColors.TEXT_PRIMARY, bold = true).apply {
            setPadding(dp(4), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        (settingsBarWrap as LinearLayout).addView(bar)
        (settingsBarWrap as LinearLayout).addView(View(this).apply {
            setBackgroundColor(UiColors.BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        })
        outer.addView(settingsBarWrap)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(32))
            clipToPadding = false
        }

        // ---- 상단 상태 요약 카드 (본문 하이브리드 UI와 시각적 통일) ----
        val summaryCard = UiKit.card(this, fill = UiColors.BG_SURFACE, stroke = UiColors.BORDER_SUBTLE).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        val sumTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        settingsConnPill = UiKit.StatusPill(this)
        settingsModeBadge = UiKit.badge(this, "", UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY_PRESSED, UiColors.PRIMARY_LIGHT)
        sumTop.addView(UiKit.text(this, "초당예반 연결 상태", 15.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sumTop.addView(settingsConnPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        sumTop.addView(settingsModeBadge)
        summaryCard.addView(sumTop)
        settingsSummarySub = UiKit.text(this, "", 12.5f, UiColors.TEXT_SECONDARY).apply {
            setPadding(0, dp(6), 0, 0)
        }
        summaryCard.addView(settingsSummarySub)
        col.addView(summaryCard)

        // ---- 초기 설정 체크리스트 카드 ----
        setupCard = UiKit.card(this, fill = UiColors.PRIMARY_SOFT_BG, stroke = UiColors.PRIMARY_LIGHT, strokeDp = 1.5f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        setupCard.addView(UiKit.text(this, "처음 한 번만 설정해 주세요", 16.5f, UiColors.PRIMARY_PRESSED, bold = true))
        setupCard.addView(
            UiKit.text(this, "화면이 꺼져 있어도 주문 알림이 끊기지 않도록 아래 항목을 확인해 주세요.", 13f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(4), 0, dp(12))
                setLineSpacing(0f, 1.3f)
            }
        )

        setupNotifBadge = UiKit.badge(this, "필요", UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT, UiColors.WARNING_BORDER)
        setupBatBadge = UiKit.badge(this, "필요", UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT, UiColors.WARNING_BORDER)

        fun setupItemRow(title: String, badge: TextView?, btnLabel: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(0, dp(4), 0, dp(4))
                addView(UiKit.text(this@MainActivity, title, 14.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (badge != null) {
                    addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
                }
                addView(UiKit.button(this@MainActivity, btnLabel, UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13.5f, onClick = onClick))
            }
        }
        setupCard.addView(setupItemRow("1. 알림 권한 허용", setupNotifBadge, "허용") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            else toast("이 기기는 따로 허용할 필요 없습니다")
        })
        setupCard.addView(setupItemRow("2. 배터리 제한 없음", setupBatBadge, "열기") {
            toast("배터리 → '제한 없음'을 골라 주세요")
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        setupCard.addView(setupItemRow("3. 이어폰 소리 확인", null, "시험") { soundCheck() })
        setupCard.addView(
            UiKit.button(this, "설정 완료하고 시작하기", UiKit.ButtonStyle.PRIMARY) {
                prefs.setupDone = true
                showSettings(false)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
        )
        col.addView(setupCard)

        // ---- 연결된 직원 폰 (사장님 모드 전용, 고급 밖 최상단 노출) ----
        val phoneCard = UiKit.card(this, fill = UiColors.BG_SURFACE, stroke = UiColors.PRIMARY_LIGHT, strokeDp = 1.5f).apply {
            visibility = if (prefs.lteEnabled) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        phoneBoxView = phoneCard
        buildPhoneNamesSection(phoneCard)
        col.addView(phoneCard)

        // ---- 앱 사용 모드 (3단: 직원 · 서버 · 사장님) ----
        col.addView(sectionLabel("앱 사용 모드"))
        val roleCard = UiKit.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        fun roleDescription(r: String): String = when (r) {
            Prefs.ROLE_SERVER -> "KDS에서 조리완료를 누르면 이어폰으로 'N번 테이블 음식 나왔습니다' 서빙 알림만 받습니다."
            Prefs.ROLE_OWNER -> "주방 알림 + 사장님 호출·작업 보고 알림과 발주 탭이 활성화됩니다."
            else -> "신규주문·추가주문·밥솥 등 주방 알림을 받습니다. (주방 직원 폰·태블릿용)"
        }
        val roleDesc = UiKit.text(this, roleDescription(prefs.role), 12.5f, UiColors.TEXT_SECONDARY).apply {
            setPadding(0, dp(10), 0, 0)
            setLineSpacing(0f, 1.3f)
        }
        val initRoleIdx = when (prefs.role) {
            Prefs.ROLE_SERVER -> 1
            Prefs.ROLE_OWNER -> 2
            else -> 0
        }
        val voicePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        voicePanel.addView(UiKit.divider(this, marginV = 8))

        val voiceToggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val voiceToggleTxt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        voiceToggleTxt.addView(UiKit.text(this, "이어폰 음성 명령 사용", 14f, UiColors.TEXT_PRIMARY, bold = true))
        voiceToggleTxt.addView(
            UiKit.text(this, "주방에서 이어폰을 낀 폰만 켜세요 (주방 태블릿은 OFF 유지)", 12.5f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(2), dp(8), 0)
            }
        )
        voiceToggleRow.addView(voiceToggleTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val voiceToggleSwitch = UiKit.styledSwitch(this).apply {
            isChecked = prefs.voiceCmdEnabled
        }
        voiceToggleRow.addView(voiceToggleSwitch)
        voicePanel.addView(voiceToggleRow)

        val voiceDetailWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        val voiceTitle = UiKit.text(this, "", 13.5f, UiColors.TEXT_PRIMARY, bold = true)
        val voiceHint = UiKit.text(this, "", 12.5f, UiColors.TEXT_SECONDARY).apply {
            setPadding(0, dp(4), 0, dp(10))
            setLineSpacing(0f, 1.3f)
        }
        val voiceTestBtn = UiKit.button(this, "주문·완료 바로 실행", UiKit.ButtonStyle.TONAL_PRIMARY, minHeightDp = 48, textSizeSp = 13f) {
            runVoiceAction(isWalkie = false)
        }
        val walkieTestBtn = UiKit.button(this, "워키토키 바로 실행", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48, textSizeSp = 13f) {
            runVoiceAction(isWalkie = true)
        }
        val serverVoiceBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        serverVoiceBtnRow.addView(
            voiceTestBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        serverVoiceBtnRow.addView(
            walkieTestBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
        )
        voiceDetailWrap.addView(voiceTitle)
        voiceDetailWrap.addView(voiceHint)
        voiceDetailWrap.addView(serverVoiceBtnRow)

        // ---- 이어폰 버튼 설정 (이 기기에만 저장) ----
        fun bindText(b: String, def: String): String {
            val p = b.split(":")
            if (p.size != 2) return "기본값 ($def)"
            val kind = when (p[0]) { "N" -> "다음 곡 버튼"; "V" -> "이전 곡 버튼"; else -> "재생/일시정지(전원) 버튼" }
            return "$kind ${p[1]}번 누름"
        }
        val btnInfoOrder = UiKit.text(this, "", 12.5f, UiColors.TEXT_SECONDARY)
        val btnInfoWalkie = UiKit.text(this, "", 12.5f, UiColors.TEXT_SECONDARY)
        fun renderBtnInfo() {
            btnInfoOrder.text = "주문·완료: " + bindText(prefs.btnOrder, "재생/일시정지 1번")
            btnInfoWalkie.text = "워키토키: " + bindText(prefs.btnWalkie, "다음/이전 곡")
        }
        fun learnBtn(forWalkie: Boolean) {
            val svc = AlertService.instance
            if (svc == null) { toast("먼저 상단 알림을 켜 주세요"); return }
            val name = if (forWalkie) "워키토키" else "주문·완료"
            val dlg = android.app.AlertDialog.Builder(this)
                .setTitle("$name 버튼 등록")
                .setMessage("지금 이어폰에서 쓰고 싶은 버튼을 누르세요.\n2번 누름으로 쓰려면 빠르게 2번, 3번이면 3번 누르세요.\n(15초 안에 누르지 않으면 취소됩니다)")
                .setNegativeButton("취소") { _, _ -> svc.voiceOrder.stopLearn() }
                .setOnCancelListener { svc.voiceOrder.stopLearn() }
                .create()
            dlg.show()
            svc.voiceOrder.startLearn { res ->
                dlg.dismiss()
                if (res.isEmpty()) { toast("버튼 신호가 오지 않았어요. 이어폰 연결을 확인해 주세요"); return@startLearn }
                val other = if (forWalkie) prefs.btnOrder.ifEmpty { "P:1" } else prefs.btnWalkie
                if (res == other || (other.isEmpty() && !forWalkie && (res == "N:1" || res == "V:1"))) {
                    toast("다른 기능과 같은 버튼이에요. 다른 버튼이나 누르는 횟수로 등록해 주세요"); return@startLearn
                }
                if (forWalkie) prefs.btnWalkie = res else prefs.btnOrder = res
                renderBtnInfo()
                toast("등록했어요: " + bindText(res, ""))
            }
        }
        voiceDetailWrap.addView(UiKit.divider(this, marginV = 8))
        voiceDetailWrap.addView(UiKit.text(this, "이어폰 버튼 설정 (이 폰에만 저장)", 13.5f, UiColors.TEXT_PRIMARY, bold = true))
        voiceDetailWrap.addView(btnInfoOrder)
        voiceDetailWrap.addView(btnInfoWalkie)
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        btnRow.addView(UiKit.button(this, "주문 버튼 등록", UiKit.ButtonStyle.TONAL_PRIMARY, minHeightDp = 48, textSizeSp = 13f) { learnBtn(false) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(UiKit.button(this, "워키토키 버튼 등록", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48, textSizeSp = 13f) { learnBtn(true) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        voiceDetailWrap.addView(btnRow)
        voiceDetailWrap.addView(UiKit.button(this, "버튼을 기본값으로", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13f) {
            prefs.btnOrder = ""; prefs.btnWalkie = ""; renderBtnInfo(); toast("기본 버튼으로 되돌렸어요")
        }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) } })
        renderBtnInfo()
        voicePanel.addView(voiceDetailWrap)

        fun renderVoicePanel() {
            val r = prefs.role
            val isServer = r == Prefs.ROLE_SERVER
            voiceToggleRow.visibility = if (isServer) View.GONE else View.VISIBLE
            voiceDetailWrap.visibility = if (prefs.isVoiceCmdActive) View.VISIBLE else View.GONE
            if (isServer) {
                voiceTitle.text = "이어폰 음성 주문 · 주방 워키토키"
                voiceHint.text = "• 1번 클릭(재생/일시정지): 음성 주문 → 복창 후 5초 자동 발송\n• 길게 누르기(다음 곡): 주방 생음성 워키토키 (말하는 즉시 실시간 온에어 · 최대 15초 · 말 끝나면 자동 종료)\n• 취소: 진행 중 아무 버튼 1회 다시 누르기"
            } else if (r == Prefs.ROLE_OWNER) {
                voiceTitle.text = "이어폰 음성 명령 · 워키토키"
                voiceHint.text = "• 1번 클릭(재생/일시정지): 조리완료·주문 자동 판별 → 복창 후 5초 자동 발송\n• 길게 누르기(다음 곡): 주방 생음성 워키토키 (말하는 즉시 실시간 온에어 · 최대 15초 · 말 끝나면 자동 종료)\n• 취소: 진행 중 아무 버튼 1회 다시 누르기"
            } else {
                voiceTitle.text = "주방 이어폰 조리완료 · 홀 워키토키"
                voiceHint.text = "• 1번 클릭(재생/일시정지): 음성 조리완료 → 복창 후 5초 자동 완료\n• 길게 누르기(다음 곡): 홀 생음성 워키토키 (말하는 즉시 실시간 온에어 · 최대 15초 · 말 끝나면 자동 종료)\n• 취소: 진행 중 아무 버튼 1회 다시 누르기"
            }
        }
        voiceToggleSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.voiceCmdEnabled = checked
            renderVoicePanel()
            AlertService.instance?.syncRoleAndVoice()
            if (checked && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 202)
            }
            toast(if (checked) "이어폰 음성 명령·워키토키 켜짐" else "이어폰 음성 명령 꺼짐")
        }
        renderVoicePanel()

        val segHolder = arrayOfNulls<UiKit.SegmentedControl>(1)
        val kindsPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10), 0, 0) }
        fun renderKindsPanel() {
            kindsPanel.removeAllViews()
            if (prefs.role != Prefs.ROLE_OWNER) { kindsPanel.visibility = View.GONE; return }
            kindsPanel.visibility = View.VISIBLE
            kindsPanel.addView(UiKit.divider(this, marginV = 8))
            kindsPanel.addView(UiKit.text(this, "듣고 싶은 알림 (사장님 모드)", 14f, UiColors.TEXT_PRIMARY, bold = true))
            KIND_ALL.forEach { (key, nameDesc) ->
                val cb = android.widget.CheckBox(this).apply {
                    text = nameDesc.first + "  ·  " + nameDesc.second
                    textSize = 13.5f
                    isChecked = prefs.ownerKinds.contains(key)
                    setPadding(0, dp(6), 0, dp(6))
                }
                cb.setOnClickListener {
                    val want = cb.isChecked
                    cb.isChecked = !want   // PIN 확인 전에는 원래대로 보이게 둠
                    requirePin({
                        cb.isChecked = want
                        prefs.ownerKinds = if (want) prefs.ownerKinds + key else prefs.ownerKinds - key
                    })
                }
                kindsPanel.addView(cb)
            }
            kindsPanel.addView(UiKit.text(this, "사장님 호출은 항상 들립니다. 바꾸려면 PIN이 필요해요.", 12f, UiColors.TEXT_MUTED).apply { setPadding(0, dp(4), 0, 0) })
        }
        fun applyRole(nextRole: String) {
            prefs.role = nextRole
            modeBar?.setSelected(modeIndexOf(nextRole))
            lteBoxView?.visibility = if (prefs.lteEnabled) View.VISIBLE else View.GONE
            phoneBoxView?.visibility = if (prefs.lteEnabled) View.VISIBLE else View.GONE
            if (prefs.lteEnabled) {
                phoneListView?.let { loadPhoneList(it) }
            }
            if (nextRole != Prefs.ROLE_OWNER) {
                salesPill.visibility = View.GONE
            }
            renderKindsPanel()
            roleDesc.text = roleDescription(nextRole)
            renderVoicePanel()
            syncOwnerFeatures()
            AlertService.instance?.syncRoleAndVoice()
            updateVoiceChrome(AlertService.voiceState)
            refresh()
            val label = when (nextRole) {
                Prefs.ROLE_SERVER -> "홀 모드 (조리완료 알림 · 이어폰 음성 주문)"
                Prefs.ROLE_OWNER -> "사장님 모드 (발주 탭 · 사장님 알림 활성화)"
                else -> "주방 모드 (주방 알림 수신)"
            }
            toast(label)
            if (prefs.isVoiceCmdActive && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 202)
            }
        }
        roleApply = { applyRole(it) }
        renderKindsPanel()
        roleCard.addView(UiKit.text(this, "모드는 화면 맨 위 막대에서 바꿉니다.", 12.5f, UiColors.TEXT_MUTED).apply { setPadding(0, 0, 0, dp(6)) })
        roleCard.addView(roleDesc)
        roleCard.addView(voicePanel)
        roleCard.addView(kindsPanel)
        col.addView(roleCard)

        // ---- 방송 옵션 ----
        col.addView(sectionLabel("방송 옵션"))
        val optCard = UiKit.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        val swRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val swTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        swTextCol.addView(UiKit.text(this, "신규주문 메뉴 축약 읽기 (이 기기만)", 15.5f, UiColors.TEXT_PRIMARY, bold = true))
        swTextCol.addView(UiKit.text(this, "이 기기에서만 긴 메뉴명을 짧은 약어로 읽습니다 (예: 초, 초, 한미 · 개인별 설정)", 12.5f, UiColors.TEXT_SECONDARY).apply {
            setPadding(0, dp(2), dp(8), 0)
        })
        swRow.addView(swTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        menuSwitch = UiKit.styledSwitch(this).apply {
            isChecked = prefs.announceMenu
            setOnClickListener {
                val on = isChecked
                prefs.announceMenu = on
                toast(if (on) "이 기기에서 신규주문 메뉴 축약 읽기 켜짐" else "이 기기에서 신규주문 메뉴 축약 읽기 꺼짐")
            }
        }
        swRow.addView(menuSwitch)
        optCard.addView(swRow)

        baljuSettingsDivider = UiKit.divider(this, marginV = 10)
        baljuSettingsRow = UiKit.actionRow(
            this,
            title = "발주에이전트 설정",
            subtitle = "매일 발주 추천 알림 시각 · 구글시트 웹앱 연결"
        ) {
            showSettings(false)
            bridge.evalJs("window.__openBaljuSettings && window.__openBaljuSettings()")
        }
        optCard.addView(baljuSettingsDivider)
        optCard.addView(baljuSettingsRow)
        col.addView(optCard)

        // ---- 목소리 · 알림음 ----
        val voiceAccordion = UiKit.accordionSection(
            ctx = this,
            title = "목소리 · 알림음",
            subtitle = "알림음, 음성 속도",
            iconRes = R.drawable.ic_volume,
            initiallyExpanded = false
        ) { voiceCard ->
            voiceCard.addView(UiKit.text(this, "알림음 스타일", 14.5f, UiColors.TEXT_PRIMARY, bold = true).apply {
                setPadding(0, 0, 0, dp(8))
            })
            val chimeIdx = when (prefs.chimeStyle) {
                "xylophone" -> 1
                "off" -> 2
                else -> 0
            }
            val chimeSeg = UiKit.SegmentedControl(
                ctx = this,
                labels = listOf("고급 벨", "기존 실로폰", "끔"),
                initialIndex = chimeIdx,
                heightDp = 48
            ) { idx ->
                prefs.chimeStyle = when (idx) {
                    1 -> "xylophone"
                    2 -> "off"
                    else -> "luxury"
                }
            }
            voiceCard.addView(chimeSeg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            voiceCard.addView(UiKit.divider(this, marginV = 14))

            val rateHeader = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            rateHeader.addView(UiKit.text(this, "음성 속도 (직원·사장님 폰)", 14.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            rateText = UiKit.badge(this, "", UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY_PRESSED, UiColors.PRIMARY_LIGHT)
            rateHeader.addView(rateText)
            voiceCard.addView(rateHeader)

            voiceCard.addView(
                UiKit.text(this, "변경하면 이 폰(AI·기본 음성)과 다른 직원 폰의 말하기 속도가 맞춰집니다.", 12.5f, UiColors.TEXT_SECONDARY).apply {
                    setPadding(0, dp(3), 0, dp(8))
                    setLineSpacing(0f, 1.25f)
                }
            )

            rateBar = UiKit.styledSeekBar(this, maxVal = 15, initialProgress = kotlin.math.round((prefs.rate - 0.5f) * 10f).toInt().coerceIn(0, 15)).apply {
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                        if (fromUser) {
                            prefs.rate = (0.5f + v / 10f).coerceIn(0.5f, 2.0f)
                            refresh()
                        }
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {
                        val next = prefs.rate
                        val base = activeBaseUrl()
                        if (base.isEmpty()) {
                            toast("이 폰에 %.1f배 적용됨 (포스 연결 시 다른 폰에도 반영)".format(Locale.US, next))
                            return
                        }
                        thread {
                            val ok = runCatching {
                                JSONObject(http("POST", "$base/api/tts/rate?rate=%.2f".format(Locale.US, next))).optBoolean("ok")
                            }.getOrDefault(false)
                            handler.post {
                                if (ok) toast("음성 속도 %.1f배 적용 (직원·사장님 폰)".format(Locale.US, next))
                                else toast("이 폰에만 %.1f배 적용됨 (포스기 업데이트 필요)".format(Locale.US, next))
                            }
                        }
                    }
                })
            }
            voiceCard.addView(rateBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            voiceCard.addView(
                UiKit.button(this, "음성 · 알림음 미리 듣기", UiKit.ButtonStyle.TONAL_PRIMARY, iconRes = R.drawable.ic_volume, minHeightDp = 48, textSizeSp = 14.5f) {
                    val sample = if (prefs.isServerMode) "3번 테이블 음식 나왔습니다." else "신규주문, 제육 2개 추가"
                    AlertService.instance?.speak(sample) ?: toast("먼저 알림을 켜 주세요")
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    }
                }
            )

        }
        voiceAccordion.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        }
        col.addView(voiceAccordion)

        // ---- 고급 · 연결 및 기기 설정 ----
        val advanced = UiKit.accordionSection(
            ctx = this,
            title = "고급 · 연결 및 기기 설정",
            subtitle = "LTE 외부 접속, 권한, 포스기 재검색, 업데이트",
            iconRes = R.drawable.ic_settings,
            initiallyExpanded = false
        ) { body ->

            // LTE·PIN·백업 설정은 사장님 모드에서만 보임 (직원 기기에는 표시하지 않음)
            val lteBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (prefs.lteEnabled) View.VISIBLE else View.GONE
            }
            lteBoxView = lteBox
            body.addView(lteBox)
            run {
                lteBox.addView(UiKit.text(this, "외부(LTE) 접속", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
                lteBox.addView(
                    UiKit.text(this, "매장 Wi-Fi가 잡히지 않을 때 공유기 외부 주소로 자동 전환합니다.", 12.5f, UiColors.TEXT_SECONDARY).apply {
                        setPadding(0, dp(3), 0, dp(10))
                    }
                )
                val extHostEd = UiKit.inputField(this, hintStr = "예: taekchonee.iptime.org", initial = prefs.extHost)
                val extPortEd = UiKit.inputField(
                    this,
                    hintStr = "포트 (예: 8080)",
                    initial = if (prefs.extPort > 0) prefs.extPort.toString() else "",
                    inputTypeFlags = InputType.TYPE_CLASS_NUMBER
                )
                val extRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                extRow.addView(extHostEd, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.1f))
                extRow.addView(extPortEd, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
                lteBox.addView(extRow)
                lteBox.addView(
                    UiKit.button(this, "LTE 접속 주소 · 포트 저장", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48) {
                        requirePin({ saveLte(extHostEd.text.toString(), extPortEd.text.toString()) })
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(10)
                        }
                    }
                )

                lteBox.addView(UiKit.divider(this, marginV = 16))

                lteBox.addView(UiKit.text(this, "사장님 보안 · 포스기 설정 백업", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
                lteBox.addView(
                    UiKit.text(this, "PIN을 바꾸거나, 포스기의 품절·레시피·태블릿·발주 설정을 파일로 저장·복원합니다.", 12.5f, UiColors.TEXT_SECONDARY).apply {
                        setPadding(0, dp(3), 0, dp(10))
                    }
                )
                lteBox.addView(
                    UiKit.button(this, "사장님 PIN 변경", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48) {
                        openChangePinDialog()
                    }
                )
                val backupRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    }
                }
                backupRow.addView(
                    UiKit.button(this, "포스기 백업 저장", UiKit.ButtonStyle.TONAL_PRIMARY, minHeightDp = 48, textSizeSp = 13.5f) {
                        exportPosBackup()
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                backupRow.addView(
                    UiKit.button(this, "포스기 백업 복원", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48, textSizeSp = 13.5f) {
                        importPosBackup()
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
                )
                lteBox.addView(backupRow)

                lteBox.addView(UiKit.divider(this, marginV = 16))
            }

            body.addView(UiKit.text(this, "기기 권한 · 절전 설정", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
            val permRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                }
            }
            permRow.addView(
                UiKit.button(this, "알림 허용", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13.5f) {
                    if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                    else toast("이 폰은 따로 허용할 필요 없습니다")
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            permRow.addView(
                UiKit.button(this, "배터리 '제한 없음'", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13.5f) {
                    toast("배터리 → '제한 없음'을 골라 주세요")
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
            )
            body.addView(permRow)
            body.addView(
                UiKit.text(this, "삼성 폰: 배터리 → '제한 없음'으로 설정해야 화면이 꺼져도 계속 알림을 받습니다.", 12.5f, UiColors.TEXT_MUTED).apply {
                    setPadding(0, dp(6), 0, 0)
                    setLineSpacing(0f, 1.3f)
                }
            )

            body.addView(UiKit.divider(this, marginV = 16))

            body.addView(UiKit.text(this, "연결 및 앱 관리", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
            val appRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                }
            }
            appRow.addView(
                UiKit.button(this, "포스기 다시 찾기", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13.5f) {
                    prefs.host = ""
                    AlertService.instance?.wake()
                    toast("포스기를 다시 찾습니다")
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            appRow.addView(
                UiKit.button(this, "화면 새로고침", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13.5f) {
                    showSettings(false)
                    loadStaffPage(force = true)
                    toast("화면을 최신 버전으로 다시 불러옵니다")
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
            )
            body.addView(appRow)

            body.addView(
                UiKit.button(this, "앱 업데이트 확인", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48, textSizeSp = 13.5f) {
                    runUpdate()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(8)
                    }
                }
            )

            val verName = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")
            body.addView(UiKit.text(this, "앱 버전 v$verName · 하이브리드 UI 자동 갱신 지원", 12.5f, UiColors.TEXT_MUTED).apply {
                setPadding(0, dp(8), 0, 0)
            })

            body.addView(UiKit.divider(this, marginV = 16))

            val infoBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = UiKit.roundedBg(UiColors.BG_INPUT, UiColors.BORDER_SUBTLE, dp(1), dpF(14f))
            }
            infoBox.addView(UiKit.text(this, "개인정보 및 앱 안내", 13.5f, UiColors.TEXT_PRIMARY, bold = true))
            infoBox.addView(
                UiKit.text(
                    this,
                    "• 매장 포스기의 주방 안내와 국·공기밥 남은 양만 받아 음성으로 읽어 줍니다.\n" +
                        "• 안내할 때만 다른 앱 소리를 잠깐 멈추고 끝나면 원래대로 돌아갑니다.\n" +
                        "• 발주 탭에서 문자를 보낼 때만 SMS·전화 권한을 요청하고, 음성 명령·워키토키를 쓸 때만 마이크 권한을 요청하며, 위치·카메라 권한은 요구하지 않습니다.",
                    12.5f,
                    UiColors.TEXT_SECONDARY
                ).apply {
                    setPadding(0, dp(6), 0, 0)
                    setLineSpacing(0f, 1.35f)
                }
            )
            body.addView(infoBox)
        }
        col.addView(advanced)

        settingsScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(col)
        }
        outer.addView(
            settingsScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        return outer
    }

    private fun sectionLabel(str: String) = UiKit.text(this, str, 13f, UiColors.TEXT_SECONDARY, bold = true).apply {
        letterSpacing = 0.03f
        setPadding(dp(4), 0, 0, dp(8))
    }

    private fun refreshSetupCard() {
        val show = needsSetup()
        setupCard.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val nOk = hasNotificationPermission()
        setupNotifBadge.text = if (nOk) "완료" else "필요"
        setupNotifBadge.setTextColor(if (nOk) UiColors.SUCCESS_TEXT else UiColors.WARNING_TEXT)
        setupNotifBadge.background = UiKit.roundedBg(
            if (nOk) UiColors.SUCCESS_SOFT_BG else UiColors.WARNING_SOFT_BG,
            if (nOk) UiColors.PRIMARY_LIGHT else UiColors.WARNING_BORDER,
            dp(1),
            dpF(999f)
        )
        val bOk = isBatteryUnrestricted()
        setupBatBadge.text = if (bOk) "완료" else "필요"
        setupBatBadge.setTextColor(if (bOk) UiColors.SUCCESS_TEXT else UiColors.WARNING_TEXT)
        setupBatBadge.background = UiKit.roundedBg(
            if (bOk) UiColors.SUCCESS_SOFT_BG else UiColors.WARNING_SOFT_BG,
            if (bOk) UiColors.PRIMARY_LIGHT else UiColors.WARNING_BORDER,
            dp(1),
            dpF(999f)
        )
    }

    // ---------------- 알림 토글 · 소리 확인 · 상태 갱신 ----------------

    private fun showIssuesSheet(issues: List<String>) {
        UiKit.showBottomSheet(this, "연결 점검 결과", "아래 항목을 확인해 주세요.") { box, dlg ->
            val listBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = UiKit.roundedBg(UiColors.WARNING_SOFT_BG, UiColors.WARNING_BORDER, dp(1), dpF(14f))
            }
            listBox.addView(UiKit.text(this, issues.joinToString("\n"), 14f, UiColors.TEXT_PRIMARY).apply {
                setLineSpacing(0f, 1.4f)
            })
            box.addView(listBox)
            box.addView(
                UiKit.button(this, "확인", UiKit.ButtonStyle.PRIMARY) { dlg.dismiss() }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(14)
                    }
                }
            )
        }
    }

    private fun toggleBell() {
        if (prefs.on) {
            UiKit.showBottomSheet(
                this,
                "주방 알림 끄기",
                "알림을 끄면 주문 방송과 국/밥 알림도 함께 멈춥니다. 끌까요?"
            ) { box, dlg ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(
                    UiKit.button(this, "유지", UiKit.ButtonStyle.SECONDARY) { dlg.dismiss() },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                row.addView(
                    UiKit.button(this, "끄기", UiKit.ButtonStyle.DANGER) {
                        dlg.dismiss()
                        prefs.on = false
                        AlertService.stop(this)
                        toast("알림 끔 (포스기 연결도 끊음)")
                        refresh()
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) }
                )
                box.addView(row)
            }
        } else {
            prefs.on = true
            if (!previewMode) startAlerts()
            toast("알림 켬")
            refresh()
        }
    }

    private fun soundCheck() {
        val issues = mutableListOf<String>()
        if (!prefs.on) issues += "• 상단 종 버튼(주방 알림)이 꺼져 있습니다"
        if (!hasNotificationPermission()) issues += "• 알림 권한이 허용되지 않았습니다"
        if (!isBatteryUnrestricted()) issues += "• 배터리 사용이 '제한 없음'이 아닙니다"
        val s = AlertService.instance
        if (s == null || !s.isTtsReady()) issues += "• 폰 음성 엔진이 아직 준비되지 않았습니다"
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) {
            issues += "• 포스기와 연결되지 않았습니다"
            showIssuesSheet(issues)
            return
        }
        toast("연결 상태를 확인하는 중...")
        thread {
            val soupOk = runCatching { http("GET", "$base/api/soup").isNotEmpty() }.getOrDefault(false)
            val ttsOk = runCatching {
                val c = (URL("$base/api/tts?text=" + URLEncoder.encode("테스트", "UTF-8") + "&voice=${prefs.ttsVoicePreset}").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 1500; readTimeout = 2500
                }
                try { c.responseCode == 200 } finally { c.disconnect() }
            }.getOrDefault(false)
            if (!soupOk) issues += "• 포스기 응답(/api/soup)이 없습니다"
            if (!ttsOk) issues += "• AI 음성 서버(/api/tts)가 응답하지 않습니다"
            if (issues.isEmpty()) {
                val checkTarget = if (prefs.isServerMode) "server" else "both"
                val checkMsg = if (prefs.isServerMode) "서빙 알림 연결 확인 완료. 3번 테이블 음식 나왔습니다." else "연결 확인 완료. 알림을 받을 준비가 되었습니다."
                val ok = runCatching {
                    http("POST", "$base/api/say?text=" + URLEncoder.encode(checkMsg, "UTF-8") + "&to=$checkTarget")
                    true
                }.getOrDefault(false)
                handler.post {
                    if (ok) toast("연결 확인 완료 · 주방 스피커와 폰에서 소리를 확인하세요")
                    else toast("방송 전송에 실패했습니다")
                }
            } else {
                handler.post { showIssuesSheet(issues) }
            }
        }
    }

    private fun startAlerts() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        AlertService.start(this)
    }

    private fun refresh() {
        val s = alertStatusText()
        val connLabel: String
        val connDot: Int
        val connBg: Int
        val connTxt: Int
        when {
            !prefs.on -> {
                connLabel = "꺼짐"; connDot = UiColors.TEXT_MUTED; connBg = UiColors.BG_SUBTLE; connTxt = UiColors.TEXT_SECONDARY
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell_off, UiColors.TEXT_MUTED, UiColors.BG_SUBTLE, desc = "알림 꺼짐 · 눌러서 켜기")
            }
            previewMode -> {
                connLabel = "Wi-Fi · 가상"; connDot = UiColors.SUCCESS; connBg = UiColors.SUCCESS_SOFT_BG; connTxt = UiColors.SUCCESS_TEXT
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.PRIMARY, UiColors.SUCCESS_SOFT_BG, UiColors.PRIMARY_LIGHT, desc = s)
            }
            s.contains("받는 중") && s.contains("LTE") -> {
                connLabel = "LTE"; connDot = UiColors.LTE_DOT; connBg = UiColors.LTE_SOFT_BG; connTxt = UiColors.LTE_TEXT
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.PRIMARY, UiColors.SUCCESS_SOFT_BG, UiColors.PRIMARY_LIGHT, desc = s)
            }
            s.contains("받는 중") -> {
                connLabel = "Wi-Fi"; connDot = UiColors.SUCCESS; connBg = UiColors.SUCCESS_SOFT_BG; connTxt = UiColors.SUCCESS_TEXT
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.PRIMARY, UiColors.SUCCESS_SOFT_BG, UiColors.PRIMARY_LIGHT, desc = s)
            }
            s.contains("찾는 중") || s.contains("시작") -> {
                connLabel = "검색 중"; connDot = UiColors.WARNING; connBg = UiColors.WARNING_SOFT_BG; connTxt = UiColors.WARNING_TEXT
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.WARNING_TEXT, UiColors.WARNING_SOFT_BG, UiColors.WARNING_BORDER, desc = s)
            }
            else -> {
                connLabel = "대기"; connDot = UiColors.WARNING; connBg = UiColors.WARNING_SOFT_BG; connTxt = UiColors.WARNING_TEXT
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.WARNING_TEXT, UiColors.WARNING_SOFT_BG, UiColors.WARNING_BORDER, desc = s)
            }
        }
        statusPill.setState(connLabel, connDot, connBg, connTxt)
        if (::settingsConnPill.isInitialized) {
            settingsConnPill.setState(connLabel, connDot, connBg, connTxt)
            val badgeLabel: String
            val badgeTextColor: Int
            val badgeBg: Int
            val badgeStroke: Int
            when (prefs.role) {
                Prefs.ROLE_OWNER -> {
                    badgeLabel = "사장님 모드"
                    badgeTextColor = UiColors.PRIMARY_PRESSED
                    badgeBg = UiColors.PRIMARY_SOFT_BG
                    badgeStroke = UiColors.PRIMARY_LIGHT
                }
                Prefs.ROLE_SERVER -> {
                    badgeLabel = "홀 모드"
                    badgeTextColor = UiColors.LTE_TEXT
                    badgeBg = UiColors.LTE_SOFT_BG
                    badgeStroke = UiColors.LTE_DOT
                }
                else -> {
                    badgeLabel = "주방 모드"
                    badgeTextColor = UiColors.TEXT_SECONDARY
                    badgeBg = UiColors.BG_SUBTLE
                    badgeStroke = Color.TRANSPARENT
                }
            }
            settingsModeBadge.text = badgeLabel
            settingsModeBadge.setTextColor(badgeTextColor)
            settingsModeBadge.background = UiKit.roundedBg(
                badgeBg,
                badgeStroke,
                if (badgeStroke != Color.TRANSPARENT) dp(1) else 0,
                dpF(999f)
            )
            settingsSummarySub.text = "$s  ·  음성 %.1f배".format(Locale.US, prefs.rate)
        }
        rateText.text = "%.1f배".format(Locale.US, prefs.rate)
        if (showingSettings) refreshSetupCard()

        // 포스기 연결 확보/주소 변경 시 자동으로 원격 `/staff` 로드(문자 작성 중엔 리로드 보류)
        val activeBase = if (connected()) activeBaseUrl().trimEnd('/') else ""
        if (!bridge.composeActive && canTryRemote(activeBase, force = false) && (usingFallback || loadedBase != activeBase)) {
            loadStaffPage()
        }
        val sig = "${prefs.role}|${prefs.on}|${connected()}|$s|$activeBase"
        if (pageReady && sig != lastPushedSig) {
            lastPushedSig = sig
            bridge.pushNativeState()
        }
        updateVoiceChrome(AlertService.voiceState)
    }

    private fun buildVoiceBanner(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.WARNING_SOFT_BG)
            visibility = View.GONE
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val txtCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        voiceBannerTitle = UiKit.text(this, "", 14f, UiColors.WARNING_TEXT, bold = true).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        voiceBannerSub = UiKit.text(this, "", 12.5f, UiColors.TEXT_SECONDARY).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        txtCol.addView(voiceBannerTitle)
        txtCol.addView(voiceBannerSub)
        row.addView(txtCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10) })
        row.addView(
            UiKit.button(this, "취소", UiKit.ButtonStyle.DANGER, minHeightDp = 48, textSizeSp = 14f) {
                AlertService.instance?.voiceOrder?.cancelCurrent()
            }
        )
        wrap.addView(row)
        wrap.addView(View(this).apply {
            setBackgroundColor(UiColors.WARNING_BORDER)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
        })
        return wrap
    }

    private fun buildVoiceDock(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_SURFACE)
        }
        wrap.addView(View(this).apply {
            setBackgroundColor(UiColors.BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        })
        // 한 줄: [워키토키 누르고 말하기] [주문]
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        dockWalkieBtn = UiKit.button(this, "🎙 전체 워키토키", UiKit.ButtonStyle.PRIMARY, minHeightDp = 52, textSizeSp = 15f) {
            runVoiceAction(isWalkie = true)
        }
        dockWalkieLabel = dockWalkieBtn.getChildAt(dockWalkieBtn.childCount - 1) as TextView
        inner.addView(dockWalkieBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dockOrderBtn = UiKit.button(this, "🎧 조리완료", UiKit.ButtonStyle.TONAL_PRIMARY, minHeightDp = 52, textSizeSp = 14f) {
            runVoiceAction(isWalkie = false)
        }
        dockOrderLabel = dockOrderBtn.getChildAt(dockOrderBtn.childCount - 1) as TextView
        inner.addView(
            dockOrderBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
        )
        wrap.addView(inner)
        return wrap
    }

    private fun runVoiceAction(isWalkie: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 202)
            toast("먼저 마이크 권한을 허용해 주세요")
            return
        }
        val svc = AlertService.instance
        if (svc == null) {
            toast("먼저 상단 알림을 켜 주세요")
            return
        }
        svc.ensureMicFgsIfNeeded()
        svc.syncRoleAndVoice()
        if (isWalkie) svc.voiceOrder.onWalkieAction() else svc.voiceOrder.onOrderAction()
    }

    private fun updateVoiceChrome(info: VoiceOrderController.StateInfo) {
        if (!::voiceBannerView.isInitialized || !::voiceDockView.isInitialized) return
        val active = info.state != VoiceOrderController.State.IDLE
        voiceBannerView.visibility = if (!showingSettings && active) View.VISIBLE else View.GONE
        if (active) {
            voiceBannerTitle.text = info.pendingSummary.ifEmpty { info.statusText }
            voiceBannerSub.text = if (info.pendingSummary.isNotEmpty()) info.statusText else "진행 중 · 오른쪽 취소 버튼을 누르면 즉시 중단됩니다"
        }
        val dockAllowed = dockAllowed()
        if (!dockAllowed) {
            hideVoiceDock(immediate = true)
        } else if (active) {
            // 음성 명령이 진행 중이면 취소를 누를 수 있게 계속 보여 준다
            handler.removeCallbacks(dockHideRunnable)
            showVoiceDock()
        } else if (voiceDockShown) {
            scheduleDockHide()
        }
        dockOrderBtn.visibility = if (prefs.isVoiceCmdActive) View.VISIBLE else View.GONE
        dockOrderLabel.text = when {
            active -> "✕ 취소"
            prefs.isServerMode -> "🎧 계산"
            else -> "🎧 조리완료"
        }
        dockWalkieLabel.text = if (active) {
            "⏹ 중지"
        } else when (prefs.role) {
            Prefs.ROLE_OWNER -> "🎙 전체 워키토키"
            Prefs.ROLE_SERVER -> "🎙 주방 워키토키"
            else -> "🎙 홀 워키토키"
        }
        updateVoiceFab()
        dockWalkieBtn.background = UiKit.rippleBg(
            fill = if (active) UiColors.DANGER else UiColors.PRIMARY,
            radiusPx = dpF(14f),
            rippleColor = UiColors.RIPPLE_DARK
        )
        webView.setPadding(0, 0, 0, navBottomInset)
    }

    // ---- 워키토키 바텀업 바: 숨김 ↔ 스크롤하면 올라옴 ----
    private var voiceDockShown = false
    private val dockHideRunnable = Runnable { hideVoiceDock(immediate = false) }

    private fun dockAllowed(): Boolean =
        !showingSettings && !imeVisible && (prefs.isVoiceCmdActive || prefs.role == Prefs.ROLE_OWNER)

    private fun voiceActiveNow(): Boolean = AlertService.voiceState.state != VoiceOrderController.State.IDLE

    /** 오른쪽 아래 마이크 버튼을 누르면 바를 꺼내고, 잠시 뒤 다시 넣는다 */
    private fun toggleVoiceDock() {
        if (voiceDockShown) hideVoiceDock(immediate = false) else revealVoiceDock()
    }

    /** 평소 보이는 작은 마이크 버튼: 바가 꺼내져 있을 때는 숨긴다 */
    private fun updateVoiceFab() {
        if (!::voiceFab.isInitialized) return
        val show = dockAllowed() && !voiceDockShown
        voiceFab.visibility = if (show) View.VISIBLE else View.GONE
        (voiceFab.layoutParams as? FrameLayout.LayoutParams)?.let {
            val want = navBottomInset + dp(14)
            if (it.bottomMargin != want) { it.bottomMargin = want; voiceFab.layoutParams = it }
        }
    }

    private fun revealVoiceDock() {
        if (!::voiceDockView.isInitialized || !dockAllowed()) return
        showVoiceDock()
        if (voiceActiveNow()) handler.removeCallbacks(dockHideRunnable) else scheduleDockHide()
    }

    private fun scheduleDockHide() {
        handler.removeCallbacks(dockHideRunnable)
        handler.postDelayed(dockHideRunnable, 4000L)
    }

    private fun showVoiceDock() {
        if (voiceDockShown) return
        voiceDockShown = true
        voiceDockView.animate().cancel()
        if (voiceDockView.visibility != View.VISIBLE) {
            voiceDockView.translationY = (voiceDockView.height.takeIf { it > 0 } ?: dp(160)).toFloat()
            voiceDockView.visibility = View.VISIBLE
        }
        voiceDockView.animate().translationY(0f).setDuration(220).start()
        updateVoiceFab()
    }

    private fun hideVoiceDock(immediate: Boolean) {
        if (!::voiceDockView.isInitialized) return
        if (!voiceDockShown && voiceDockView.visibility != View.VISIBLE) return
        voiceDockShown = false
        handler.removeCallbacks(dockHideRunnable)
        voiceDockView.animate().cancel()
        updateVoiceFab()
        if (immediate) {
            voiceDockView.visibility = View.GONE
            voiceDockView.translationY = 0f
            return
        }
        val h = (voiceDockView.height.takeIf { it > 0 } ?: dp(160)).toFloat()
        voiceDockView.animate().translationY(h).setDuration(200).withEndAction {
            if (!voiceDockShown) voiceDockView.visibility = View.GONE
        }.start()
    }

    private fun showPickerSheet(title: String, subtitle: String, items: List<String>, selectedIndex: Int, onPick: (Int) -> Unit) {
        UiKit.showBottomSheet(this, title, subtitle, scrollable = true) { box, dlg ->
            items.forEachIndexed { idx, label ->
                val active = idx == selectedIndex
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(50)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = UiKit.rippleBg(
                        fill = if (active) UiColors.PRIMARY_SOFT_BG else UiColors.BG_INPUT,
                        stroke = if (active) UiColors.PRIMARY else UiColors.BORDER_SUBTLE,
                        strokePx = dp(1),
                        radiusPx = dpF(14f)
                    )
                    isClickable = true
                    isFocusable = true
                    addView(
                        UiKit.text(
                            this@MainActivity,
                            label,
                            14.5f,
                            if (active) UiColors.PRIMARY_PRESSED else UiColors.TEXT_PRIMARY,
                            bold = active
                        ),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    if (active) {
                        addView(UiKit.badge(this@MainActivity, "선택됨", UiColors.PRIMARY_LIGHT, UiColors.PRIMARY_PRESSED))
                    }
                    setOnClickListener {
                        dlg.dismiss()
                        onPick(idx)
                    }
                }
                box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(8)
                })
            }
        }
    }

    private var pinUnlockedUntil = 0L

    private fun saveLte(host: String, port: String) {
        if (!prefs.lteEnabled) { toast("사장님 모드에서만 바꿀 수 있어요"); return }
        val h = host.trim()
        val p = port.trim().toIntOrNull()
        if (h.isNotEmpty() && (p == null || p !in 1..65535)) { toast("포트는 1~65535 사이 숫자로 입력해 주세요"); return }
        prefs.extHost = h
        prefs.extPort = if (h.isEmpty()) 0 else p ?: 0
        prefs.activeBase = ""
        AlertService.instance?.wake()
        toast(if (prefs.extHost.isNotEmpty() && prefs.extPort > 0) "저장됨 (${prefs.extHost}:${prefs.extPort})" else "LTE 접속 사용 안 함")
    }

    /** 사장님 PIN 확인. PIN 은 포스기에 한 개만 저장(없으면 새로 정하기). 한 번 맞히면 5분 동안은 다시 묻지 않음 */
    /** 사장님 폰 전용: 연결된 직원 폰 목록(온라인·이름·찾기)을 설정 최상단 카드로 보여 준다 */
    private fun buildPhoneNamesSection(box: LinearLayout) {
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            UiKit.text(this, "📱 연결된 직원 폰", 16f, UiColors.TEXT_PRIMARY, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val countBadge = UiKit.badge(this, "확인 중", UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY_PRESSED)
        phoneCountBadge = countBadge
        headerRow.addView(countBadge)
        box.addView(headerRow)
        box.addView(
            UiKit.text(this, "이름은 이 사장님 폰에서만 정합니다. 오프라인 폰은 워키토키가 닿지 않아요.", 12.5f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(4), 0, dp(10))
            }
        )
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        phoneListView = list
        box.addView(list)
        box.addView(
            UiKit.button(this, "목록 새로고침", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48) { loadPhoneList(list) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
        )
        if (prefs.lteEnabled) loadPhoneList(list)
    }

    private fun loadPhoneList(list: LinearLayout) {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        list.removeAllViews()
        if (base.isEmpty()) {
            phoneCountBadge?.text = "연결 없음"
            list.addView(UiKit.text(this, "포스기 연결이 없어요", 13f, UiColors.TEXT_SECONDARY))
            return
        }
        thread {
            val arr = runCatching {
                val conn = (URL("$base/api/phones").openConnection() as HttpURLConnection).apply { connectTimeout = 2500; readTimeout = 3500 }
                try { JSONObject(conn.inputStream.bufferedReader().readText()).getJSONArray("phones") } finally { conn.disconnect() }
            }.getOrNull()
            runOnUiThread {
                list.removeAllViews()
                if (arr == null) {
                    phoneCountBadge?.text = "조회 실패"
                    list.addView(UiKit.text(this, "목록을 못 가져왔어요. 포스기 연결을 확인해 주세요.", 13f, UiColors.TEXT_SECONDARY))
                    return@runOnUiThread
                }
                var onlineCount = 0
                for (k in 0 until arr.length()) {
                    if (arr.getJSONObject(k).optBoolean("online")) onlineCount++
                }
                phoneCountBadge?.text = "온라인 ${onlineCount}대 / 총 ${arr.length()}대"
                if (arr.length() == 0) list.addView(UiKit.text(this, "아직 연결된 직원 폰이 없어요", 13f, UiColors.TEXT_SECONDARY))
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val dev = o.optString("dev")
                    val name = o.optString("name")
                    val online = o.optBoolean("online")
                    val secAgo = o.optLong("secAgo")
                    val roleTxt = if (o.optString("mode") == "kds") "KDS 화면" else when (o.optString("role")) { "owner" -> "사장님"; "server" -> "홀"; "staff" -> "주방"; else -> "" }
                    val model = o.optString("model")
                    val state = if (online) "● 온라인" else "○ 오프라인 · ${if (secAgo < 60) "방금" else "${secAgo / 60}분 전"}"
                    val label = if (name.isEmpty()) "이름 없음 (눌러서 정하기)" else name
                    val line1 = "$state · $label"
                    val line2 = listOf(roleTxt, model).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "기기 정보 없음" }
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(48)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        background = UiKit.rippleBg(UiColors.BG_SUBTLE, UiColors.BORDER_SUBTLE, dp(1), dpF(12f), UiColors.RIPPLE_LIGHT)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { requirePin({ askPhoneName(dev, name, online, list) }) }
                        addView(UiKit.text(this@MainActivity, line1, 13.5f, UiColors.TEXT_PRIMARY, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                        addView(UiKit.text(this@MainActivity, line2, 12.5f, UiColors.TEXT_SECONDARY).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setPadding(0, dp(2), 0, 0)
                        })
                    }
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                    row.addView(card, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
                    row.addView(
                        UiKit.button(this, "찾기", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48) {
                            pingPhone(dev)
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) }
                    )
                    row.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
                    list.addView(row)
                }
            }
        }
    }

    private fun pingPhone(dev: String) {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        thread {
            val ok = runCatching {
                val conn = (URL("$base/api/phones/ping?dev=${URLEncoder.encode(dev, "UTF-8")}").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 2500; readTimeout = 3500
                }
                try { conn.responseCode in 200..299 } finally { conn.disconnect() }
            }.getOrDefault(false)
            runOnUiThread { toast(if (ok) "그 폰이 소리를 낼 거예요" else "찾기를 보내지 못했어요") }
        }
    }

    private fun askPhoneName(dev: String, current: String, online: Boolean, list: LinearLayout) {
        val input = android.widget.EditText(this).apply {
            setText(current)
            setSingleLine(true)
            hint = "예: 홀 1번 폰, 주방 민지"
            setSelection(text.length)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("이 폰의 이름")
            .setMessage("비우면 이름이 지워져요.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val name = input.text.toString().trim()
                val base = AlertService.baseUrl(prefs).trimEnd('/')
                thread {
                    val ok = runCatching {
                        val url = "$base/api/phones/name?dev=${URLEncoder.encode(dev, "UTF-8")}&name=${URLEncoder.encode(name, "UTF-8")}"
                        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"; connectTimeout = 2500; readTimeout = 3500
                        }
                        try { conn.responseCode in 200..299 } finally { conn.disconnect() }
                    }.getOrDefault(false)
                    runOnUiThread {
                        toast(if (ok) "이름을 저장했어요" else "저장하지 못했어요. 포스기 연결을 확인해 주세요")
                        if (ok) loadPhoneList(list)
                    }
                }
            }
            .setNegativeButton("취소", null)
            .setNeutralButton("목록에서 삭제") { _, _ ->
                val activeWarn = when {
                    dev == prefs.deviceId -> "현재 사용 중인 이 폰입니다. 삭제해도 이 앱이 켜져 있으면 곧 다시 목록에 나타납니다.\n\n"
                    online -> "지금 매장 포스기에 접속 중인 폰입니다. 삭제해도 그 폰이 켜져 있으면 곧 다시 목록에 나타납니다.\n\n"
                    else -> ""
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle("이 폰을 목록에서 지울까요?")
                    .setMessage("${activeWarn}퇴사했거나 폰을 바꾼 경우에 지워요. 이름도 함께 지워져요.")
                    .setPositiveButton("삭제") { _, _ ->
                        val base = AlertService.baseUrl(prefs).trimEnd('/')
                        thread {
                            val ok = runCatching {
                                val conn = (URL("$base/api/phones/delete?dev=${URLEncoder.encode(dev, "UTF-8")}").openConnection() as HttpURLConnection).apply {
                                    requestMethod = "POST"; connectTimeout = 2500; readTimeout = 3500
                                }
                                try { conn.responseCode in 200..299 } finally { conn.disconnect() }
                            }.getOrDefault(false)
                            runOnUiThread {
                                toast(if (ok) "목록에서 지웠어요" else "지우지 못했어요. 포스기 연결을 확인해 주세요")
                                if (ok) loadPhoneList(list)
                            }
                        }
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
            .show()
    }

    private fun requirePin(onOk: () -> Unit, onCancel: () -> Unit = {}) {
        if (System.currentTimeMillis() < pinUnlockedUntil) { onOk(); return }
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) { toast("포스기에 연결된 뒤에 할 수 있어요"); onCancel(); return }
        Thread {
            val st = runCatching { org.json.JSONObject(http("GET", "$base/api/pin/status")) }.getOrNull()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (st == null) { toast("포스기에 연결할 수 없어요. 잠시 뒤 다시 시도해 주세요"); onCancel(); return@runOnUiThread }
                if (!st.optBoolean("set")) askNewPin(base, onOk, onCancel)
                else if (st.optInt("lock") > 0) { toast("PIN을 여러 번 틀렸어요. ${st.optInt("lock")}초 뒤에 다시 시도해 주세요"); onCancel() }
                else askPin(base, onOk, onCancel)
            }
        }.start()
    }

    private fun pinField(hint: String) = android.widget.EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        this.hint = hint
        filters = arrayOf(android.text.InputFilter.LengthFilter(4))
        gravity = Gravity.CENTER
        textSize = 22f
    }

    private fun askNewPin(base: String, onOk: () -> Unit, onCancel: () -> Unit) {
        val f1 = pinField("새 PIN 4자리"); val f2 = pinField("한 번 더")
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0); addView(f1); addView(f2) }
        android.app.AlertDialog.Builder(this).setTitle("사장님 PIN 정하기")
            .setMessage("아직 PIN이 없어요. 사장님 폰에서 정해 주세요. 모든 직원 폰이 이 PIN 하나를 함께 씁니다.")
            .setView(box)
            .setPositiveButton("정하기") { _, _ ->
                val a = f1.text.toString(); val b = f2.text.toString()
                if (a.length != 4 || a != b) { toast("4자리 숫자가 서로 같아야 해요"); onCancel(); return@setPositiveButton }
                Thread {
                    val r = runCatching { org.json.JSONObject(http("POST", "$base/api/pin/set?pin=$a")) }.getOrNull()
                    runOnUiThread {
                        if (r != null && r.optBoolean("ok")) { pinUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L; toast("PIN을 정했어요"); onOk() }
                        else { toast(r?.optString("error")?.ifEmpty { null } ?: "PIN 저장에 실패했어요"); onCancel() }
                    }
                }.start()
            }
            .setNegativeButton("취소") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    private fun askPin(base: String, onOk: () -> Unit, onCancel: () -> Unit) {
        val f = pinField("PIN 4자리")
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0); addView(f) }
        android.app.AlertDialog.Builder(this).setTitle("사장님 PIN 입력")
            .setView(box)
            .setPositiveButton("확인") { _, _ ->
                val pin = f.text.toString().filter { it.isDigit() }
                Thread {
                    val r = runCatching { org.json.JSONObject(http("POST", "$base/api/pin/verify?pin=$pin")) }.getOrNull()
                    runOnUiThread {
                        if (r == null) { toast("포스기에 연결할 수 없어요"); onCancel() }
                        else if (r.optBoolean("ok")) { pinUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L; onOk() }
                        else { toast(if (r.optInt("lock") > 0) "PIN을 여러 번 틀렸어요. ${r.optInt("lock")}초 뒤에 다시 시도해 주세요" else "PIN이 맞지 않아요"); onCancel() }
                    }
                }.start()
            }
            .setNegativeButton("취소") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()
    }

    private fun modeIndexOf(role: String) = when (role) { Prefs.ROLE_SERVER -> 1; Prefs.ROLE_OWNER -> 4; else -> 0 }

    private fun buildModeBar(): View {
        val bar = UiKit.SegmentedControl(
            ctx = this,
            labels = listOf("주방", "홀", "KDS", "테이블오더", "사장님"),
            initialIndex = modeIndexOf(prefs.role),
            heightDp = 48
        ) { idx ->
            val cur = modeIndexOf(prefs.role)
            if (idx == cur) return@SegmentedControl
            when (idx) {
                0, 1 -> {
                    val targetRole = if (idx == 1) Prefs.ROLE_SERVER else Prefs.ROLE_STAFF
                    val targetName = if (idx == 1) "홀" else "주방"
                    val onLte = AlertService.status.contains("LTE") ||
                        (prefs.lteEnabled && prefs.extHost.isNotBlank() && activeBaseUrl().contains(prefs.extHost.trim()))
                    if (prefs.role == Prefs.ROLE_OWNER && onLte) {
                        modeBar?.setSelected(cur)
                        android.app.AlertDialog.Builder(this)
                            .setTitle("⚠️ 외부(LTE)에서 사장님 모드 끄기")
                            .setMessage("지금 매장 밖(LTE)으로 연결 중입니다.\n여기서 '${targetName}' 모드로 바꾸면 매장에 돌아가실 때까지 사장님 모드로 다시 전환할 수 없습니다.\n그래도 바꿀까요?")
                            .setPositiveButton("바꾸기") { _, _ -> roleApply?.invoke(targetRole) }
                            .setNegativeButton("유지", null)
                            .show()
                    } else {
                        modeBar?.setSelected(cur)
                        android.app.AlertDialog.Builder(this)
                            .setTitle("${targetName} 모드로 바꿀까요?")
                            .setMessage(if (idx == 1) "조리완료 알림과 홀 음성 주문을 받는 모드로 바뀝니다." else "신규·추가 주문과 국/밥 알림을 받는 주방 모드로 바뀝니다.")
                            .setPositiveButton("바꾸기") { _, _ -> roleApply?.invoke(targetRole) }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                }
                2 -> { modeBar?.setSelected(cur); confirmModeSwitch(ModeSwitch.KDS) }
                3 -> { modeBar?.setSelected(cur); confirmModeSwitch(ModeSwitch.MENU) }
                else -> { modeBar?.setSelected(cur); requirePin({ modeBar?.setSelected(4); roleApply?.invoke(Prefs.ROLE_OWNER) }) }
            }
        }
        modeBar = bar
        return FrameLayout(this).apply {
            setBackgroundColor(UiColors.BG_SURFACE)
            setPadding(dp(12), 0, dp(12), dp(8))
            addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }.also { modeWrap = it }
    }

    /** 모드 막대 위 여백: 설정 화면(위 앱바가 숨겨진 때)에는 상태 표시줄(시계·와이파이·배터리) 높이만큼 비움 */
    private fun applyModeBarInset() {
        val w = modeWrap ?: return
        val top = if (showingSettings) statusTopInset else 0
        if (w.paddingTop != top) w.setPadding(w.paddingLeft, top, w.paddingRight, w.paddingBottom)
    }

    /** 앱을 열 때 새 버전이 있으면 한 번 물어봄 (같은 버전은 하루 한 번만) */
    private fun autoUpdateCheck() {
        val u = Updater(this, "staff-alert.apk")
        u.check { latest, cur ->
            if (latest != null && latest > cur) {
                val sp = getSharedPreferences("staff", Context.MODE_PRIVATE)
                val asked = sp.getString("updAsked", "") ?: ""
                val key = "$latest@${System.currentTimeMillis() / 86_400_000L}"
                if (asked != key && !isFinishing) {
                    sp.edit().putString("updAsked", key).apply()
                    android.app.AlertDialog.Builder(this)
                        .setTitle("새 버전이 있어요")
                        .setMessage("지금 업데이트할까요? (설치 창에서 '설치'를 눌러 주세요)")
                        .setPositiveButton("업데이트") { _, _ -> u.install { toast(it) } }
                        .setNegativeButton("나중에", null)
                        .show()
                }
            }
        }
    }

    /** 이 기기를 KDS 또는 메뉴판 전용으로 바꿈 (확인 후) */
    private fun confirmModeSwitch(mode: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle("${ModeSwitch.label(mode)} 모드로 바꿀까요?")
            .setMessage("이 기기는 앞으로 앱을 켜면 ${ModeSwitch.label(mode)} 화면만 나옵니다. ${if (mode == ModeSwitch.MENU) "직원 알림은 이 기기에서 꺼집니다." else "주방 모드와 같은 알림을 계속 받습니다."}\n주방 모드로 돌아오는 방법: ${if (mode == ModeSwitch.KDS) "화면 왼쪽 아래의 '주방 모드로' 버튼" else "메뉴판 화면의 ⚙ 설정 안 '주방 모드로 전환'"}")
            .setPositiveButton("바꾸기") { _, _ -> ModeSwitch.switchTo(this, mode) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun runUpdate() {
        val u = Updater(this, "staff-alert.apk")
        toast("새 버전 확인 중…")
        u.check { latest, cur ->
            if (latest == null) toast("업데이트 확인 실패 (인터넷 연결 확인)")
            else if (latest <= cur) toast("최신 버전입니다 (버전 $cur)")
            else u.install { toast(it) }
        }
    }

    private fun openChangePinDialog() {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) { toast("포스기에 연결된 뒤에 변경할 수 있어요"); return }
        thread {
            val st = runCatching { JSONObject(http("GET", "$base/api/pin/status")) }.getOrNull()
            handler.post {
                if (st == null) { toast("포스기 PIN 상태를 확인하지 못했어요"); return@post }
                val isSet = st.optBoolean("set")
                val lock = st.optInt("lock", 0)
                if (lock > 0) { toast("PIN 입력이 잠겨 있어요. ${lock}초 뒤에 다시 시도해 주세요"); return@post }
                val oldField = pinField("현재 PIN 4자리")
                val new1Field = pinField("새 PIN 4자리")
                val new2Field = pinField("새 PIN 한 번 더")
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(24), dp(8), dp(24), 0)
                    if (isSet) addView(oldField)
                    addView(new1Field)
                    addView(new2Field)
                }
                android.app.AlertDialog.Builder(this)
                    .setTitle(if (isSet) "사장님 PIN 변경" else "사장님 PIN 정하기")
                    .setMessage(if (isSet) "현재 PIN과 새로 쓸 숫자 4자리를 입력하세요." else "사장님 PIN 4자리를 입력하세요.")
                    .setView(box)
                    .setPositiveButton("변경") { _, _ ->
                        val oldPin = oldField.text.toString().filter { it.isDigit() }
                        val n1 = new1Field.text.toString().filter { it.isDigit() }
                        val n2 = new2Field.text.toString().filter { it.isDigit() }
                        if (n1.length != 4 || n1 != n2) { toast("새 PIN은 같은 4자리 숫자여야 해요"); return@setPositiveButton }
                        thread {
                            val url = "$base/api/pin/set?pin=${URLEncoder.encode(n1, "UTF-8")}&old=${URLEncoder.encode(oldPin, "UTF-8")}"
                            val r = runCatching { JSONObject(http("POST", url)) }.getOrNull()
                            handler.post {
                                if (r?.optBoolean("ok") == true) {
                                    pinUnlockedUntil = System.currentTimeMillis() + 5 * 60_000L
                                    toast("사장님 PIN을 변경했어요")
                                } else {
                                    toast(r?.optString("error")?.ifEmpty { null } ?: "PIN 변경에 실패했어요")
                                }
                            }
                        }
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
    }

    private fun exportPosBackup() {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) { toast("포스기에 연결된 뒤에 백업할 수 있어요"); return }
        requirePin({
            toast("포스기 설정을 가져오는 중…")
            thread {
                val json = runCatching { http("GET", "$base/api/backup/export") }.getOrNull()
                handler.post {
                    if (json.isNullOrBlank() || runCatching { JSONObject(json) }.isFailure) {
                        toast("포스기 백업을 가져오지 못했어요 (포스기 업데이트 확인)")
                        return@post
                    }
                    pendingBackupExportJson = json
                    val today = java.text.SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(java.util.Date())
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "chodang-pos-backup-$today.json")
                    }
                    startActivityForResult(intent, REQ_BACKUP_EXPORT)
                }
            }
        })
    }

    private fun importPosBackup() {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) { toast("포스기에 연결된 뒤에 복원할 수 있어요"); return }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_BACKUP_IMPORT)
    }

    private fun confirmRestoreBackup(rawJson: String) {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) { toast("포스기에 연결된 뒤에 복원할 수 있어요"); return }
        android.app.AlertDialog.Builder(this)
            .setTitle("포스기 설정을 복원할까요?")
            .setMessage("선택한 백업 파일로 품절·레시피·태블릿·PIN·발주 등 핵심 설정을 덮어씁니다.")
            .setPositiveButton("복원") { _, _ ->
                requirePin({
                    toast("포스기에 백업을 복원하는 중…")
                    thread {
                        val res = runCatching { JSONObject(httpPostJson("$base/api/backup/import", rawJson)) }.getOrNull()
                        handler.post {
                            if (res?.optBoolean("ok") == true) {
                                toast(res.optString("message").ifEmpty { "포스기 설정 복원 완료" })
                            } else {
                                toast(res?.optString("message")?.ifEmpty { null } ?: "백업 복원에 실패했어요")
                            }
                        }
                    }
                })
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun http(method: String, url: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        requestMethod = method
        connectTimeout = 2000
        readTimeout = 4000
        try {
            if (responseCode != 200) throw IllegalStateException("응답 $responseCode")
            inputStream.bufferedReader().readText()
        } finally {
            disconnect()
        }
    }

    private fun httpPostJson(url: String, body: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json; charset=utf-8")
        connectTimeout = 3000
        readTimeout = 8000
        try {
            outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (responseCode !in 200..299) throw IllegalStateException("응답 $responseCode")
            inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            disconnect()
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()
}

/** 폰을 켜거나 앱이 업데이트되면 다시 시작 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val p = Prefs(c)
        if (p.deviceMode == ModeSwitch.MENU) return   // 손님 메뉴판 기기는 직원용 자동 시작을 하지 않음
        if (p.deviceMode == ModeSwitch.KDS) p.on = true
        if (p.on) runCatching { AlertService.start(c) }
        if (p.deviceMode == ModeSwitch.STAFF) {
            runCatching { BaljuDailyAlarm.schedule(c) }
            runCatching { BaljuScheduledSend.arm(c) }
        }
    }
}

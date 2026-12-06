package com.chodang.unified.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.chodang.unified.client.BluetoothAudioGuard
import com.chodang.unified.client.StaffAlertService
import com.chodang.unified.client.VoiceOrderController
import com.chodang.unified.core.DeviceRole
import com.chodang.unified.core.PosConfigStore
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.net.NsdDiscoverer
import com.chodang.unified.net.PosHubService
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.net.URLEncoder

/**
 * 단일 통합 하이브리드 WebView 액티비티.
 * - 역할별(Setup / POS / KDS / Staff / Tablet) 웹 UI를 3중 안전 경로로 로드합니다.
 * - 태블릿 모드에서는 화면 꺼짐 시 메뉴 초기화(chodangReset)와 LockTask 화면 고정을 지원합니다.
 */
class UnifiedWebActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var prefs: RolePrefs
    private lateinit var nsd: NsdDiscoverer
    private lateinit var btGuard: BluetoothAudioGuard
    private lateinit var voiceCtrl: VoiceOrderController
    private lateinit var bridge: UnifiedBridge

    private var currentAssetName = "setup.html"
    private var lastLoadedUrl = ""
    private var lastAutoActivatedKey = ""
    private var lastCheckedClipText = ""

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (prefs.role == DeviceRole.TABLET && intent?.action == Intent.ACTION_SCREEN_OFF) {
                runOnUiThread {
                    webView.evaluateJavascript("window.chodangReset && window.chodangReset();", null)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = RolePrefs(this)
        nsd = NsdDiscoverer(this).also { d ->
            d.onListChanged = { list ->
                val arr = org.json.JSONArray()
                list.forEach { arr.put(it.toJson()) }
                runOnUiThread {
                    webView.evaluateJavascript("window.__onMdnsUpdate && window.__onMdnsUpdate($arr);", null)
                }
            }
        }
        btGuard = BluetoothAudioGuard(this) { state, name ->
            val st = JSONObject.quote(state)
            val nm = JSONObject.quote(name)
            webView.evaluateJavascript("window.setKdsBtStatus && window.setKdsBtStatus($st, $nm);", null)
        }
        voiceCtrl = VoiceOrderController(this) { stateText ->
            runOnUiThread {
                val q = JSONObject.quote(stateText)
                webView.evaluateJavascript("window.__onVoiceState && window.__onVoiceState($q);", null)
            }
        }
        bridge = UnifiedBridge(this, nsd, btGuard, voiceCtrl)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowUniversalAccessFromFileURLs = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false

            addJavascriptInterface(bridge, "UnifiedBridge")
            addJavascriptInterface(bridge.StaffCompatBridge(), "StaffBridge")
            addJavascriptInterface(bridge.KdsBtCompatBridge(), "KdsBt")
            addJavascriptInterface(bridge.TabletCompatBridge(), "TabletShell")

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread { request.grant(request.resources) }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    syncLicenseFromClipboard(autoTrigger = true)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && !lastLoadedUrl.startsWith("file://")) {
                        loadOfflineFallback(currentAssetName)
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400 && !lastLoadedUrl.startsWith("file://")) {
                        loadOfflineFallback(currentAssetName)
                    }
                }
            }
        }
        setContentView(webView)

        StaffAlertService.onStatusChanged = {
            runOnUiThread {
                webView.evaluateJavascript(
                    "window.__onNativeState && window.__onNativeState(${bridge.getStateJson()});",
                    null
                )
            }
        }

        PosHubService.onPortBound = { boundPort ->
            runOnUiThread {
                if (prefs.role == DeviceRole.POS && boundPort > 0 && currentAssetName == "pos.html") {
                    val expected = "http://127.0.0.1:$boundPort/pos"
                    if (lastLoadedUrl != expected) {
                        lastLoadedUrl = expected
                        webView.loadUrl(expected)
                    }
                }
            }
        }

        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        if (prefs.role == DeviceRole.POS) {
            runCatching { PosHubService.start(this) }
        } else if (prefs.role == DeviceRole.KDS) {
            btGuard.start()
        } else if (prefs.role == DeviceRole.STAFF) {
            voiceCtrl.startMediaSession()
        }
        syncRemoteWebCacheIfConfigured()
        loadCurrentRolePage()
    }

    override fun onResume() {
        super.onResume()
        syncLicenseFromClipboard(autoTrigger = true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            syncLicenseFromClipboard(autoTrigger = true)
        }
    }

    fun syncLicenseFromClipboard(autoTrigger: Boolean = false): Boolean {
        fun readAndSync(): Boolean {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val txt = runCatching {
                cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            }.getOrNull().orEmpty()
            if (autoTrigger && txt == lastCheckedClipText) {
                return false
            }
            lastCheckedClipText = txt
            val parsed = RolePrefs.parseLicenseClipboard(txt) ?: return false
            val (baseUrl, key, code) = parsed
            val keyChanged = key != prefs.licenseKey
            prefs.licenseKey = key
            if (baseUrl.isNotBlank()) prefs.cloudServerUrl = baseUrl
            if (code.isNotBlank()) prefs.sessionCode = code

            val effectiveBase = prefs.suggestedActivationBaseUrl()
            val needActivation = !PosConfigStore.isConfigured(this) || keyChanged
            if (autoTrigger && currentAssetName == "setup.html" && needActivation && effectiveBase.isNotBlank() && lastAutoActivatedKey != key) {
                lastAutoActivatedKey = key
                val safeKey = JSONObject.quote(key)
                webView.evaluateJavascript("window.__onLicenseActivating && window.__onLicenseActivating($safeKey);", null)
                bridge.activateLicense(effectiveBase, key, code)
            }
            return true
        }
        return if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            readAndSync()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            var result = false
            runOnUiThread {
                result = runCatching { readAndSync() }.getOrDefault(false)
                latch.countDown()
            }
            runCatching { latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
            result
        }
    }

    fun notifyLicenseActivation(ok: Boolean, message: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                val safeMsg = JSONObject.quote(message)
                webView.evaluateJavascript("window.__onLicenseActivated && window.__onLicenseActivated($ok, $safeMsg);", null)
            }
        }
    }

    override fun onDestroy() {
        StaffAlertService.onStatusChanged = null
        PosHubService.onPortBound = null
        runCatching { unregisterReceiver(screenOffReceiver) }
        nsd.stop()
        btGuard.stop()
        voiceCtrl.stopMediaSession()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (prefs.role == DeviceRole.TABLET) return
        webView.evaluateJavascript("window.__handleBack ? window.__handleBack() : false;") { result ->
            if (result != "true") {
                if (webView.canGoBack()) webView.goBack()
                else super.onBackPressed()
            }
        }
    }

    fun loadCurrentRolePage() {
        val page = when (prefs.role) {
            DeviceRole.UNSET -> "setup.html"
            DeviceRole.POS -> "pos.html"
            DeviceRole.KDS -> "kds.html"
            DeviceRole.STAFF -> "staff.html"
            DeviceRole.TABLET -> "tablet.html"
        }
        if (prefs.role == DeviceRole.KDS || prefs.role == DeviceRole.TABLET) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        applyUiSystemFlags(prefs.role == DeviceRole.KDS || prefs.role == DeviceRole.TABLET)
        loadWebPage(page)
    }

    fun loadWebPage(assetName: String) {
        currentAssetName = assetName
        if (assetName == "setup.html") {
            nsd.start()
            loadOfflineFallback("setup.html")
            return
        }
        if (assetName == "pos.html" && prefs.role == DeviceRole.POS && PosHubService.activePort <= 0) {
            loadOfflineFallback("pos.html")
            return
        }
        val base = prefs.activeBaseUrl()
        if (base.isNotBlank()) {
            val route = when (assetName) {
                "pos.html" -> "/pos"
                "kds.html" -> "/kds"
                "staff.html" -> "/staff"
                "tablet.html" -> "/tablet"
                else -> "/web/$assetName"
            }
            lastLoadedUrl = "$base$route"
            webView.loadUrl(lastLoadedUrl)
        } else {
            loadOfflineFallback(assetName)
        }
    }

    private fun loadOfflineFallback(assetName: String) {
        val base = prefs.activeBaseUrl()
        val apiParam = if (base.isNotBlank()) "?api=" + URLEncoder.encode(base, "UTF-8") else ""
        val cached = File(filesDir, "web_cache/$assetName")
        val target = if (cached.exists() && cached.isFile) {
            "file://${cached.absolutePath}$apiParam"
        } else {
            "file:///android_asset/web/$assetName$apiParam"
        }
        lastLoadedUrl = target
        webView.loadUrl(target)
    }

    fun reloadCurrentPage() {
        if (lastLoadedUrl.isNotBlank()) webView.loadUrl(lastLoadedUrl)
        else loadCurrentRolePage()
    }

    fun applyTabletScreenMode(screenId: String) {
        requestedOrientation = if (screenId == "s1") {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    fun isTaskLocked(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    fun toggleTaskLock() {
        runCatching {
            if (isTaskLocked()) stopLockTask() else startLockTask()
        }
    }

    fun requestRolePermissions(role: DeviceRole) {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        if ((role == DeviceRole.KDS || role == DeviceRole.STAFF) && Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (role == DeviceRole.STAFF &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            perms += Manifest.permission.RECORD_AUDIO
        }
        if (perms.isNotEmpty()) requestPermissions(perms.toTypedArray(), 101)
    }

    fun requestMicPermissionIfNeeded() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 102)
        }
    }

    private fun applyUiSystemFlags(fullscreen: Boolean) {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (fullscreen) {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun syncRemoteWebCacheIfConfigured() {
        val cdn = prefs.webBundleBaseUrl
        if (cdn.isBlank()) return
        Thread {
            runCatching {
                val pages = listOf("setup.html", "pos.html", "kds.html", "staff.html", "tablet.html")
                val cacheDir = File(filesDir, "web_cache").apply { mkdirs() }
                pages.forEach { p ->
                    val bytes = URL("$cdn/$p").openStream().use { it.readBytes() }
                    if (bytes.size > 100) File(cacheDir, p).writeBytes(bytes)
                }
            }
        }.start()
    }
}

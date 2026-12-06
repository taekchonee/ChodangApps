package com.chodang.unified.ui

import android.content.Intent
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.widget.Toast
import com.chodang.unified.BuildConfig
import com.chodang.unified.client.BluetoothAudioGuard
import com.chodang.unified.client.StaffAlertService
import com.chodang.unified.client.VoiceOrderController
import com.chodang.unified.core.DeviceRole
import com.chodang.unified.core.ExtensionRegistry
import com.chodang.unified.core.MenuCatalogStore
import com.chodang.unified.core.ModuleEntitlement
import com.chodang.unified.core.PosConfigStore
import com.chodang.unified.core.PosLedgerDb
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.core.StaffSubRole
import com.chodang.unified.net.LanFallbackScanner
import com.chodang.unified.net.NsdDiscoverer
import com.chodang.unified.net.PosHubService
import com.chodang.unified.net.TransportSelector
import com.chodang.unified.pos.ServeAccessibilityService
import com.chodang.unified.scout.PosScoutStore
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 네이티브 껍데기(OS 권한·접근성·오디오·mDNS·키오스크) ↔ WebView 화면 연결 다리.
 * 신규 화면은 window.UnifiedBridge 를 쓰고, 기존 화면 호환을 위해 StaffBridge / KdsBt / TabletShell 도 함께 제공합니다.
 */
class UnifiedBridge(
    private val activity: UnifiedWebActivity,
    private val nsd: NsdDiscoverer,
    private val btGuard: BluetoothAudioGuard,
    private val voiceCtrl: VoiceOrderController
) {
    private val prefs = RolePrefs(activity)
    private val db = PosLedgerDb.get(activity)

    @JavascriptInterface
    fun getStateJson(): String {
        val transport = TransportSelector.current(activity)
        val ext = ExtensionRegistry.active
        return JSONObject()
            .put("role", prefs.role.id)
            .put("roleLabel", prefs.role.label)
            .put("subRole", prefs.subRole.id)
            .put("subRoleLabel", prefs.subRole.label)
            .put("deviceId", prefs.deviceId)
            .put("deviceName", prefs.deviceName)
            .put("storeId", prefs.storeId)
            .put("storeName", prefs.storeName)
            .put("posHost", prefs.posHost)
            .put("posPort", prefs.posPort)
            .put("activeBase", transport.resolveBaseUrl(activity))
            .put("transportMode", transport.modeName)
            .put("cloudRelayActive", transport.isCloudRelayActive(activity))
            .put("alertsEnabled", prefs.alertsEnabled)
            .put("alertRunning", StaffAlertService.isRunning)
            .put("alertConnected", StaffAlertService.isConnected)
            .put("alertStatus", StaffAlertService.statusText)
            .put("accessibilityConnected", ServeAccessibilityService.instance != null)
            .put("posConfigured", PosConfigStore.isConfigured(activity))
            .put("licenseKey", prefs.licenseKey)
            .put("cloudServerUrl", prefs.suggestedActivationBaseUrl())
            .put("sessionCode", prefs.sessionCode)
            .put("menuCount", MenuCatalogStore.current(activity).items.size)
            .put("btStatus", btGuard.statusJson())
            .put("modules", db.getEntitlement().toJson())
            .put("extensionSlot", ext.slotName)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("devUpdateUrl", prefs.devUpdateUrl)
            .put("localIps", org.json.JSONArray(LanFallbackScanner.localIpv4Addresses()))
            .toString()
    }

    @JavascriptInterface
    fun selectRole(roleId: String, subRoleId: String) {
        val nextRole = DeviceRole.fromId(roleId)
        val nextSub = StaffSubRole.fromId(subRoleId)
        prefs.role = nextRole
        prefs.subRole = nextSub

        activity.runOnUiThread {
            when (nextRole) {
                DeviceRole.POS -> {
                    runCatching { activity.stopLockTask() }
                    runCatching { StaffAlertService.stop(activity) }
                    runCatching { PosHubService.start(activity) }
                    activity.requestRolePermissions(nextRole)
                }
                DeviceRole.KDS -> {
                    runCatching { activity.stopLockTask() }
                    runCatching { PosHubService.stop(activity) }
                    prefs.alertsEnabled = true
                    runCatching { StaffAlertService.start(activity) }
                    btGuard.start()
                    activity.requestRolePermissions(nextRole)
                }
                DeviceRole.STAFF -> {
                    runCatching { activity.stopLockTask() }
                    runCatching { PosHubService.stop(activity) }
                    if (prefs.alertsEnabled) runCatching { StaffAlertService.start(activity) }
                    voiceCtrl.startMediaSession()
                    activity.requestRolePermissions(nextRole)
                }
                DeviceRole.TABLET -> {
                    runCatching { StaffAlertService.stop(activity) }
                    runCatching { PosHubService.stop(activity) }
                }
                DeviceRole.UNSET -> {}
            }
            activity.loadCurrentRolePage()
        }
    }

    @JavascriptInterface
    fun acceptAndStartScout() {
        prefs.role = DeviceRole.POS
        prefs.subRole = StaffSubRole.OWNER
        activity.runOnUiThread {
            runCatching { activity.stopLockTask() }
            runCatching { StaffAlertService.stop(activity) }
            runCatching { PosHubService.start(activity) }
            activity.requestRolePermissions(DeviceRole.POS)
            activity.loadCurrentRolePage()
            val svc = ServeAccessibilityService.instance
            if (svc == null) {
                prefs.pendingAutoScout = true
                Toast.makeText(activity, "목록에서 '포스 서빙 표시'를 켜 주세요. 켜면 선발대가 바로 뜹니다!", Toast.LENGTH_LONG).show()
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else {
                prefs.pendingAutoScout = false
                svc.startScoutOverlay()
            }
        }
    }

    @JavascriptInterface
    fun syncLicenseFromClipboard(): Boolean = activity.syncLicenseFromClipboard(autoTrigger = true)

    @JavascriptInterface
    fun triggerClipboardActivation() {
        activity.runOnUiThread {
            val found = activity.syncLicenseFromClipboard(autoTrigger = false)
            val key = prefs.licenseKey
            val base = prefs.suggestedActivationBaseUrl()
            when {
                key.isNotBlank() && base.isNotBlank() -> {
                    activateLicense(base, key, prefs.sessionCode)
                }
                key.isNotBlank() && base.isBlank() -> {
                    activity.notifyLicenseActivation(
                        false,
                        "라이선스 키($key)는 확인됐지만 웹사이트 주소가 없습니다. 아래에 주소를 입력해 주세요."
                    )
                }
                !found -> {
                    activity.notifyLicenseActivation(
                        false,
                        "클립보드에 복사된 라이선스가 없습니다. 웹사이트에서 [📋 복사] 버튼을 누른 뒤 다시 눌러 주세요."
                    )
                }
            }
        }
    }

    @JavascriptInterface
    fun activateLicense(rawServerUrl: String, rawLicenseKey: String, rawCode: String) {
        val base = rawServerUrl.trim().trimEnd('/').ifBlank { prefs.suggestedActivationBaseUrl() }
        val normBase = if (base.isNotBlank() && !base.startsWith("http://") && !base.startsWith("https://")) {
            "http://$base"
        } else {
            base
        }
        val key = rawLicenseKey.trim().uppercase().ifBlank { prefs.licenseKey }
        val code = rawCode.trim().uppercase().ifBlank { prefs.sessionCode }
        if (normBase.isBlank() || key.isBlank()) {
            activity.notifyLicenseActivation(false, "라이선스 키 또는 웹사이트 주소를 확인해 주세요.")
            return
        }

        prefs.cloudServerUrl = normBase
        prefs.licenseKey = key
        if (code.isNotBlank()) prefs.sessionCode = code

        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$normBase/api/licenses/activate").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 7000
                    readTimeout = 10000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val reqBody = JSONObject()
                    .put("licenseKey", key)
                    .put("code", code)
                    .toString()
                conn.outputStream.use { it.write(reqBody.toByteArray(Charsets.UTF_8)) }

                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val res = runCatching { JSONObject(body) }.getOrNull()
                if (status in 200..299 && res?.optBoolean("ok", false) == true) {
                    val posCfg = res.optJSONObject("posConfig")?.toString().orEmpty()
                    if (posCfg.isNotBlank()) PosConfigStore.reloadFromJson(activity, posCfg)
                    res.optJSONObject("entitlement")?.let { db.setEntitlement(ModuleEntitlement.fromJson(it)) }
                    res.optJSONObject("menuCatalog")?.let { MenuCatalogStore.update(activity, it.toString()) }
                    val storeName = res.optString("storeName", "").trim()
                    if (storeName.isNotBlank()) prefs.storeName = storeName
                    val resCode = res.optString("code", code).trim().uppercase()
                    if (resCode.isNotBlank()) prefs.sessionCode = resCode

                    val mCnt = MenuCatalogStore.current(activity).items.size
                    activity.notifyLicenseActivation(true, "${prefs.storeName} 전용 설정·메뉴(${mCnt}개) 자동 적용 완료!")
                } else {
                    val err = res?.optString("error", "").orEmpty().ifBlank { "라이선스 인증 실패 (HTTP $status)" }
                    activity.notifyLicenseActivation(false, err)
                }
            } catch (e: Exception) {
                activity.notifyLicenseActivation(false, "서버 연결 실패: ${e.message ?: "네트워크 확인"}")
            } finally {
                conn?.disconnect()
            }
        }.start()
    }

    @JavascriptInterface
    fun startPosMainOneTouch() {
        prefs.role = DeviceRole.POS
        prefs.subRole = StaffSubRole.OWNER
        activity.runOnUiThread {
            runCatching { activity.stopLockTask() }
            runCatching { StaffAlertService.stop(activity) }
            runCatching { PosHubService.start(activity) }
            activity.requestRolePermissions(DeviceRole.POS)
            if (ServeAccessibilityService.instance == null) {
                prefs.pendingAutoScout = false
                Toast.makeText(activity, "목록에서 '포스 서빙 표시'를 켜 주시면 바로 시작됩니다!", Toast.LENGTH_LONG).show()
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            activity.loadCurrentRolePage()
        }
    }

    @JavascriptInterface
    fun openSetup() {
        activity.runOnUiThread {
            runCatching { activity.stopLockTask() }
            activity.loadWebPage("setup.html")
        }
    }

    @JavascriptInterface
    fun setStoreAndDevice(storeName: String, deviceName: String) {
        if (storeName.isNotBlank()) prefs.storeName = storeName
        if (deviceName.isNotBlank()) prefs.deviceName = deviceName
    }

    @JavascriptInterface
    fun startMdnsScan() {
        nsd.start()
    }

    @JavascriptInterface
    fun getMdnsResultsJson(): String = nsd.listJson().toString()

    @JavascriptInterface
    fun scanLanFallback(): String {
        val list = LanFallbackScanner.scanSubnet(prefs.posPort)
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    @JavascriptInterface
    fun connectToPos(host: String, port: Int, token: String, storeName: String) {
        prefs.posHost = host
        prefs.posPort = if (port in 1..65535) port else 8080
        if (token.isNotBlank()) prefs.pairToken = token
        if (storeName.isNotBlank()) prefs.storeName = storeName
        if (prefs.role == DeviceRole.STAFF || prefs.role == DeviceRole.KDS) {
            runCatching {
                StaffAlertService.stop(activity)
                if (prefs.alertsEnabled) StaffAlertService.start(activity)
            }
        }
        activity.runOnUiThread { activity.loadCurrentRolePage() }
    }

    @JavascriptInterface
    fun pairByUri(uriStr: String): String {
        val parsed = LanFallbackScanner.parsePairUri(uriStr)
            ?: return JSONObject().put("ok", false).put("error", "올바른 매장 QR 코드가 아닙니다.").toString()
        connectToPos(parsed.host, parsed.port, parsed.token, parsed.storeName)
        if (parsed.storeId.isNotBlank()) prefs.storeId = parsed.storeId
        return JSONObject()
            .put("ok", true)
            .put("host", parsed.host)
            .put("port", parsed.port)
            .put("storeName", parsed.storeName)
            .toString()
    }

    @JavascriptInterface
    fun openAccessibilitySettings() {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    @JavascriptInterface
    fun openBluetoothSettings() {
        activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    @JavascriptInterface
    fun triggerPosUiScan(): String {
        val svc = ServeAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("reason", "먼저 포스기에서 접근성(포스 서빙 표시)을 켜 주세요.").toString()
        return svc.captureCurrentUiTree().toString(2)
    }

    @JavascriptInterface
    fun getPosConfigJson(): String = PosConfigStore.current(activity).toJson().toString(2)

    @JavascriptInterface
    fun savePosConfigJson(rawJson: String): String {
        val res = PosConfigStore.reloadFromJson(activity, rawJson)
        return JSONObject()
            .put("ok", res.isSuccess)
            .put("error", res.exceptionOrNull()?.message.orEmpty())
            .toString()
    }

    @JavascriptInterface
    fun isPosConfigured(): Boolean = PosConfigStore.isConfigured(activity)

    @JavascriptInterface
    fun clearPosConfig(): String {
        val cfg = PosConfigStore.clearConfig(activity)
        return JSONObject().put("ok", true).put("config", cfg.toJson()).toString()
    }

    @JavascriptInterface
    fun startScoutOverlay(): String {
        val svc = ServeAccessibilityService.instance
            ?: return JSONObject().put("ok", false).put("reason", "먼저 접근성(포스 서빙 표시) 권한을 켜 주세요.").toString()
        svc.startScoutOverlay()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun stopScoutOverlay() {
        ServeAccessibilityService.instance?.stopScoutOverlay()
    }

    @JavascriptInterface
    fun getScoutReportJson(): String = PosScoutStore.getReport(activity).toJson().toString(2)

    @JavascriptInterface
    fun getScoutSessionJson(): String = PosScoutStore.getSessionJson(activity).toString(2)

    @JavascriptInterface
    fun clearScoutSession() {
        PosScoutStore.clear(activity)
    }

    @JavascriptInterface
    fun startVoiceOrder() {
        activity.requestMicPermissionIfNeeded()
        voiceCtrl.startVoiceOrderRecognition()
    }

    @JavascriptInterface
    fun startWalkie(target: String) {
        activity.requestMicPermissionIfNeeded()
        voiceCtrl.startWalkieTalkie(target.ifBlank { "all" })
    }

    @JavascriptInterface
    fun stopWalkie() {
        voiceCtrl.stopWalkieTalkie()
    }

    @JavascriptInterface
    fun setAlertsEnabled(on: Boolean) {
        prefs.alertsEnabled = on
        if (on) runCatching { StaffAlertService.start(activity) }
        else runCatching { StaffAlertService.stop(activity) }
    }

    @JavascriptInterface
    fun getBondedBtDevices(): String = btGuard.bondedDevicesJson().toString()

    @JavascriptInterface
    fun setBtSpeaker(name: String, mac: String) {
        prefs.btSpeakerName = name
        prefs.btSpeakerMac = mac
        btGuard.checkNow()
    }

    @JavascriptInterface
    fun setReceiptSkipSec(sec: Int) {
        prefs.receiptSkipSec = sec
    }

    @JavascriptInterface
    fun setDiagOverlay(on: Boolean) {
        prefs.diagOverlay = on
        ServeAccessibilityService.instance?.refreshOverlays()
    }

    @JavascriptInterface
    fun getWebBundleBaseUrl(): String = prefs.webBundleBaseUrl

    @JavascriptInterface
    fun setWebBundleBaseUrl(url: String) {
        prefs.webBundleBaseUrl = url
    }

    @JavascriptInterface
    fun getDevUpdateUrl(): String = prefs.devUpdateUrl

    @JavascriptInterface
    fun runDevUpdate(rawUrl: String) {
        val target = rawUrl.trim().ifBlank { prefs.devUpdateUrl }
        if (target.isNotBlank()) prefs.devUpdateUrl = target
        activity.runOnUiThread {
            AppUpdater.installFromUrl(activity, target) { msg ->
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    @JavascriptInterface
    fun toast(msg: String) {
        activity.runOnUiThread { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }
    }

    // ---- 기존 HTML 호환 브릿지 (StaffBridge / KdsBt / TabletShell) ----

    inner class StaffCompatBridge {
        @JavascriptInterface fun getRole(): String = prefs.subRole.id
        @JavascriptInterface fun isOwnerMode(): Boolean = prefs.subRole == StaffSubRole.OWNER
        @JavascriptInterface fun isAlertOn(): Boolean = prefs.alertsEnabled
        @JavascriptInterface fun isConnected(): Boolean = StaffAlertService.isConnected
        @JavascriptInterface fun getAlertStatus(): String = StaffAlertService.statusText
        @JavascriptInterface fun getActiveBase(): String = TransportSelector.current(activity).resolveBaseUrl(activity)
        @JavascriptInterface fun getExtBase(): String = ""
        @JavascriptInterface fun getDefaultRecipesJson(): String = MenuCatalogStore.current(activity).rawJson.toString()
        @JavascriptInterface fun enableAlerts() = setAlertsEnabled(true)
        @JavascriptInterface fun wakeService() = setAlertsEnabled(true)
        @JavascriptInterface fun openSettings() = openSetup()
        @JavascriptInterface fun toast(msg: String) = this@UnifiedBridge.toast(msg)
        @JavascriptInterface fun setComposeActive(active: Boolean) {}
    }

    inner class KdsBtCompatBridge {
        @JavascriptInterface fun getStatusJson(): String = btGuard.statusJson().toString()
        @JavascriptInterface fun reconnect(): Boolean = btGuard.reconnectNow()
        @JavascriptInterface fun refresh() = activity.runOnUiThread { activity.reloadCurrentPage() }
        @JavascriptInterface fun exitToStaff() = openSetup()
    }

    inner class TabletCompatBridge {
        @JavascriptInterface fun deviceId(): String = prefs.deviceId
        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun isPinned(): Boolean = activity.isTaskLocked()
        @JavascriptInterface fun togglePin() = activity.runOnUiThread { activity.toggleTaskLock() }
        @JavascriptInterface fun onScreen(id: String) = activity.runOnUiThread { activity.applyTabletScreenMode(id) }
        @JavascriptInterface fun exitMode() = openSetup()
        @JavascriptInterface fun changeHost() = openSetup()
    }

    fun enc(s: String): String = runCatching { URLEncoder.encode(s, "UTF-8") }.getOrDefault(s)
}

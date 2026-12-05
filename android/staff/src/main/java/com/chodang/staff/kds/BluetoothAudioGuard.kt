package com.chodang.staff.kds

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 주방 태블릿(KDS) <-> 매장 홈미니 블루투스(A2DP) 자동 연결 및 영업시간 끊김 감시기.
 * 1. 사용자가 수동으로 홈미니를 끊고 다른 이어폰을 쓰는 것은 방해하지 않음.
 * 2. 매 영업일(화~일, 월요일 휴무 제외) 08:00에 기존 기기 연결 해제 후 매장 홈미니 자동 연결 시도.
 * 3. 08:00 연결 실패 시 KDS 상태창 표시 + to=phones / to=owner TTS 알림.
 * 4. 영업시간(09:00~15:00, 화~일) 중 연결이 끊어져도 상태창 표시 + to=phones / to=owner TTS 알림.
 */
class BluetoothAudioGuard(
    private val ctx: Context,
    private val port: Int = 8080,
    private val hostProvider: () -> String?,
    private val onBanner: (show: Boolean, text: String) -> Unit,
    private val onStatus: (BtStatus) -> Unit = {}
) {
    data class BtStatus(val state: String, val name: String)

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = ctx.getSharedPreferences("kds_bt", Context.MODE_PRIVATE)
    private var a2dp: BluetoothA2dp? = null
    private var registered = false
    private var lastAlertAt = 0L
    @Volatile private var lastStatus = BtStatus("disconnected", "매장주방홈미니")

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = proxy as? BluetoothA2dp
                checkCurrentState(notifyIfDisconnected = false)
            }
        }
        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = null
                emitStatus(BtStatus("disconnected", "매장주방홈미니"))
            }
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
            val dev = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (dev != null && isHomeMini(dev)) {
                val devName = safeDeviceName(dev).ifEmpty { "매장주방홈미니" }
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    handler.post { onBanner(false, "") }
                    emitStatus(BtStatus("mini", devName))
                    return
                } else if (state == BluetoothProfile.STATE_CONNECTING) {
                    emitStatus(BtStatus("connecting", devName))
                    return
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    if (isBusinessDay() && isBusinessHours() && shouldSendMiniAlert()) {
                        handler.post { onBanner(true, "주방 스피커 블루투스 연결 끊김 · 터치해 재연결") }
                        sendDisconnectAlerts("영업 중 주방 태블릿과 주방 스피커 블루투스 연결이 끊어졌습니다. 확인해 주세요.")
                    }
                }
            }
            handler.postDelayed({ refreshStatus() }, 400L)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, 30_000L)
        }
    }

    fun start() {
        if (!hasBtPermission()) {
            emitStatus(BtStatus("no_permission", "권한 필요"))
            return
        }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: run {
            emitStatus(BtStatus("disconnected", "매장주방홈미니"))
            return
        }
        runCatching { adapter.getProfileProxy(ctx, profileListener, BluetoothProfile.A2DP) }
        if (!registered) {
            val f = IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(btReceiver, f, Context.RECEIVER_EXPORTED)
            } else {
                ctx.registerReceiver(btReceiver, f)
            }
            registered = true
        }
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 5_000L)
    }

    fun currentStatus(): BtStatus = lastStatus

    fun refreshStatus() {
        if (!hasBtPermission()) {
            emitStatus(BtStatus("no_permission", "권한 필요"))
            return
        }
        checkCurrentState(notifyIfDisconnected = false)
    }

    private fun emitStatus(status: BtStatus) {
        lastStatus = status
        handler.post { onStatus(status) }
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        if (registered) {
            runCatching { ctx.unregisterReceiver(btReceiver) }
            registered = false
        }
        val proxy = a2dp
        if (proxy != null) {
            runCatching { BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(BluetoothProfile.A2DP, proxy) }
            a2dp = null
        }
    }

    fun hasBtPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun todayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun isBusinessDay(): Boolean {
        val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        return dow != Calendar.MONDAY
    }

    private fun isBusinessHours(): Boolean {
        val cal = Calendar.getInstance()
        val hm = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return hm in (9 * 60)..(15 * 60)
    }

    private fun tick() {
        if (!hasBtPermission()) {
            emitStatus(BtStatus("no_permission", "권한 필요"))
            return
        }
        if (!isBusinessDay()) {
            checkCurrentState(notifyIfDisconnected = false)
            return
        }
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val min = cal.get(Calendar.MINUTE)
        val today = todayKey()

        // 매 영업일(화~일) 아침 08:00~09:00 자동 연결 시도 (a2dp 프록시 준비된 뒤 시도, 실패 시 2분 간격 재시도)
        if (hour == 8 && prefs.getString("last_0800_date", "") != today) {
            if (a2dp != null && shouldSendMiniAlert()) {
                val lastTry = prefs.getLong("last_0800_try_at", 0L)
                if (System.currentTimeMillis() - lastTry >= 120_000L) {
                    prefs.edit().putLong("last_0800_try_at", System.currentTimeMillis()).apply()
                    connectHomeMini(reason = "08:00 자동 연결")
                    return
                }
            }
        }

        // 영업시간(09:00~15:00) 중 끊김 감시 + 그 외 시간도 상단 인디케이터 동기화
        checkCurrentState(notifyIfDisconnected = isBusinessHours())
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(d: BluetoothDevice): String =
        runCatching { d.name }.getOrNull()?.trim().orEmpty()

    @SuppressLint("MissingPermission")
    private fun findHomeMini(): BluetoothDevice? {
        if (!hasBtPermission()) return null
        val bonded = BluetoothAdapter.getDefaultAdapter()?.bondedDevices ?: return null
        return bonded.firstOrNull { isHomeMini(it) }
    }

    @SuppressLint("MissingPermission")
    private fun isHomeMini(d: BluetoothDevice): Boolean {
        val addr = runCatching { d.address }.getOrDefault("")
        if (addr.equals("70:CE:8C:0A:DF:76", ignoreCase = true)) return true
        val name = runCatching { d.name }.getOrNull() ?: return false
        return name.contains("홈미니", ignoreCase = true) ||
            name.contains("Home Mini", ignoreCase = true) ||
            name.contains("Galaxy Home", ignoreCase = true)
    }

    @SuppressLint("MissingPermission")
    private fun checkCurrentState(notifyIfDisconnected: Boolean) {
        val proxy = a2dp ?: return
        val connected = runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
        val mini = connected.firstOrNull { isHomeMini(it) }
        val other = connected.firstOrNull { !isHomeMini(it) }
        val targetName = findHomeMini()?.let { safeDeviceName(it) }.orEmpty().ifEmpty { "매장주방홈미니" }
        when {
            mini != null -> {
                handler.post { onBanner(false, "") }
                emitStatus(BtStatus("mini", safeDeviceName(mini).ifEmpty { "매장주방홈미니" }))
            }
            other != null -> {
                emitStatus(BtStatus("other", safeDeviceName(other).ifEmpty { "다른 블루투스 기기" }))
                if (notifyIfDisconnected && isBusinessDay() && isBusinessHours() && shouldSendMiniAlert()) {
                    handler.post { onBanner(true, "주방 스피커 블루투스 연결 끊김 · 터치해 재연결") }
                    sendDisconnectAlerts("영업 중 주방 태블릿과 주방 스피커 블루투스 연결이 끊어졌습니다. 확인해 주세요.")
                }
            }
            else -> {
                emitStatus(BtStatus("disconnected", targetName))
                if (notifyIfDisconnected && isBusinessDay() && isBusinessHours() && shouldSendMiniAlert()) {
                    handler.post { onBanner(true, "주방 스피커 블루투스 연결 끊김 · 터치해 재연결") }
                    sendDisconnectAlerts("영업 중 주방 태블릿과 주방 스피커 블루투스 연결이 끊어졌습니다. 확인해 주세요.")
                }
            }
        }
    }

    /** 기존 연결된 다른 기기를 끊고 매장 홈미니에 A2DP 연결 시도 */
    @SuppressLint("MissingPermission")
    fun connectHomeMini(reason: String = "수동 재연결") {
        if (!hasBtPermission()) {
            handler.post { onBanner(true, "블루투스 권한 필요 · 설정에서 허용해 주세요") }
            emitStatus(BtStatus("no_permission", "권한 필요"))
            return
        }
        val proxy = a2dp
        val mini = findHomeMini()
        if (proxy == null || mini == null) {
            handler.post { onBanner(true, "주방 스피커 블루투스 연결 실패 (페어링 확인 필요)") }
            emitStatus(BtStatus("disconnected", "매장주방홈미니"))
            sendDisconnectAlerts("주방 스피커 블루투스 연결에 실패했습니다. 태블릿 블루투스 페어링을 확인해 주세요.")
            return
        }
        val miniName = safeDeviceName(mini).ifEmpty { "매장주방홈미니" }
        emitStatus(BtStatus("connecting", miniName))

        thread(isDaemon = true, name = "kds-bt-connect") {
            val connected = runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
            if (connected.any { isHomeMini(it) }) {
                if (reason.startsWith("08:00")) {
                    prefs.edit().putString("last_0800_date", todayKey()).apply()
                }
                handler.post { onBanner(false, "") }
                emitStatus(BtStatus("mini", miniName))
                return@thread
            }

            // 기존 연결된 다른 블루투스 기기 해제
            val disconnectMethod = runCatching {
                BluetoothA2dp::class.java.getMethod("disconnect", BluetoothDevice::class.java)
            }.getOrNull()
            for (other in connected) {
                if (!isHomeMini(other)) {
                    runCatching { disconnectMethod?.invoke(proxy, other) }
                }
            }
            if (connected.isNotEmpty()) Thread.sleep(1500)

            // 매장 홈미니 연결 시도
            val connectMethod = runCatching {
                BluetoothA2dp::class.java.getMethod("connect", BluetoothDevice::class.java)
            }.getOrNull()
            runCatching { connectMethod?.invoke(proxy, mini) }

            // 6초 뒤 연결 성공 여부 확인
            Thread.sleep(6000)
            val after = runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
            val connectedMini = after.firstOrNull { isHomeMini(it) }
            if (connectedMini != null) {
                if (reason.startsWith("08:00")) {
                    prefs.edit().putString("last_0800_date", todayKey()).apply()
                }
                handler.post { onBanner(false, "") }
                emitStatus(BtStatus("mini", safeDeviceName(connectedMini).ifEmpty { miniName }))
                sendLog("블루투스 홈미니 연결 성공 ($reason)")
            } else {
                val other = after.firstOrNull()
                if (other != null) {
                    emitStatus(BtStatus("other", safeDeviceName(other).ifEmpty { "다른 블루투스 기기" }))
                } else {
                    emitStatus(BtStatus("disconnected", miniName))
                }
                handler.post { onBanner(true, "주방 스피커 블루투스 연결 끊김 · 터치해 재연결") }
                sendLog("블루투스 주방 스피커 연결 실패 ($reason)")
                sendDisconnectAlerts("주방 스피커 블루투스 연결에 실패했습니다. 태블릿 연결 상태를 확인해 주세요.")
            }
        }
    }

    private fun shouldSendMiniAlert(): Boolean {
        val role = com.chodang.staff.Prefs(ctx).role
        return role != com.chodang.staff.Prefs.ROLE_OWNER && findHomeMini() != null
    }

    private fun sendDisconnectAlerts(msg: String) {
        if (!shouldSendMiniAlert()) return
        val now = System.currentTimeMillis()
        if (now - lastAlertAt < 15 * 60_000L) return
        lastAlertAt = now
        val h = hostProvider() ?: return
        thread(isDaemon = true, name = "kds-bt-alert") {
            val q = URLEncoder.encode(msg, "UTF-8")
            for (target in listOf("phones", "owner")) {
                runCatching {
                    (URL("http://$h:$port/api/say?text=$q&to=$target").openConnection() as HttpURLConnection).run {
                        requestMethod = "POST"
                        connectTimeout = 3000
                        readTimeout = 3000
                        responseCode
                        disconnect()
                    }
                }
            }
        }
    }

    private fun sendLog(text: String) {
        val h = hostProvider() ?: return
        thread(isDaemon = true) {
            runCatching {
                val q = URLEncoder.encode(text, "UTF-8")
                (URL("http://$h:$port/api/log?app=kds&msg=$q").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"; connectTimeout = 1000; readTimeout = 1500
                    responseCode; disconnect()
                }
            }
        }
    }
}

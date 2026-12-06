package com.chodang.unified.client

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.chodang.unified.core.RolePrefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * 주방 KDS 블루투스 스피커 연결 감시기 (공용).
 * 하드코딩된 MAC 주소 없이, 사용자가 지정한 스피커 이름/MAC 또는 등록된 A2DP 스피커를 감시합니다.
 */
class BluetoothAudioGuard(
    context: Context,
    private val onStatus: (state: String, name: String) -> Unit
) {
    private val app = context.applicationContext
    private val prefs = RolePrefs(app)
    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var a2dp: BluetoothA2dp? = null
    private var started = false

    @Volatile
    var lastState: String = "checking"
        private set

    @Volatile
    var lastName: String = ""
        private set

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.A2DP) {
                a2dp = proxy as BluetoothA2dp
                checkNow()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) a2dp = null
        }
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!started) return
            checkNow()
            main.postDelayed(this, 8_000L)
        }
    }

    fun start() {
        if (started) return
        started = true
        runCatching { adapter?.getProfileProxy(app, profileListener, BluetoothProfile.A2DP) }
        main.postDelayed(loop, 1_500L)
    }

    fun stop() {
        started = false
        main.removeCallbacks(loop)
        a2dp?.let { runCatching { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) } }
        a2dp = null
    }

    fun hasConnectPerm(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun checkNow() {
        if (!hasConnectPerm()) {
            emit("no_perm", "")
            return
        }
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            emit("bt_off", "")
            return
        }
        val proxy = a2dp
        if (proxy == null) {
            emit("checking", prefs.btSpeakerName)
            return
        }
        val connected = runCatching { proxy.connectedDevices }.getOrNull().orEmpty()
        val targetMac = prefs.btSpeakerMac
        val targetName = prefs.btSpeakerName

        val matched = when {
            targetMac.isNotBlank() -> connected.firstOrNull { it.address.equals(targetMac, ignoreCase = true) }
            targetName.isNotBlank() -> connected.firstOrNull { safeName(it).contains(targetName, ignoreCase = true) }
            else -> connected.firstOrNull()
        }
        if (matched != null) {
            emit("connected", safeName(matched))
        } else {
            emit("disconnected", targetName.ifBlank { targetMac })
        }
    }

    fun reconnectNow(): Boolean {
        if (!hasConnectPerm()) return false
        val proxy = a2dp ?: return false
        val bonded = runCatching { adapter?.bondedDevices }.getOrNull().orEmpty()
        val targetMac = prefs.btSpeakerMac
        val targetName = prefs.btSpeakerName
        val dev = when {
            targetMac.isNotBlank() -> bonded.firstOrNull { it.address.equals(targetMac, ignoreCase = true) }
            targetName.isNotBlank() -> bonded.firstOrNull { safeName(it).contains(targetName, ignoreCase = true) }
            else -> bonded.firstOrNull()
        } ?: return false

        return runCatching {
            val m = BluetoothA2dp::class.java.getMethod("connect", BluetoothDevice::class.java)
            m.invoke(proxy, dev) as? Boolean ?: true
        }.getOrDefault(false)
    }

    fun bondedDevicesJson(): JSONArray {
        val arr = JSONArray()
        if (!hasConnectPerm()) return arr
        runCatching {
            adapter?.bondedDevices?.forEach { d ->
                arr.put(
                    JSONObject()
                        .put("name", safeName(d))
                        .put("mac", d.address.orEmpty())
                )
            }
        }
        return arr
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("state", lastState)
        .put("name", lastName)
        .put("configuredName", prefs.btSpeakerName)
        .put("configuredMac", prefs.btSpeakerMac)

    private fun safeName(d: BluetoothDevice): String =
        runCatching { d.name }.getOrNull().orEmpty().ifBlank { d.address.orEmpty() }

    private fun emit(state: String, name: String) {
        lastState = state
        lastName = name
        main.post { onStatus(state, name) }
    }
}

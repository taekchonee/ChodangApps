package com.chodang.unified.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.chodang.unified.core.RolePrefs

/**
 * 포스(메인) 기기가 같은 와이파이의 직원·주방·태블릿 기기에게
 * 자신의 주소와 매장 정보를 mDNS(_storepos._tcp.)로 자동 광고합니다.
 */
class NsdAdvertiser(context: Context) {
    companion object {
        const val SERVICE_TYPE = "_storepos._tcp."
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var listener: NsdManager.RegistrationListener? = null

    fun start(port: Int) {
        stop()
        val mgr = nsd ?: return
        val prefs = RolePrefs(app)
        val info = NsdServiceInfo().apply {
            serviceName = "StorePOS-${prefs.storeId}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("storeId", prefs.storeId)
            setAttribute("storeName", prefs.storeName)
            setAttribute("ver", "2")
        }
        val reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        listener = reg
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg) }
    }

    fun stop() {
        val mgr = nsd ?: return
        val reg = listener ?: return
        listener = null
        runCatching { mgr.unregisterService(reg) }
    }
}

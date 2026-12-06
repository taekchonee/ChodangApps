package com.chodang.unified.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.nio.charset.StandardCharsets

/**
 * 직원·주방·태블릿 기기가 같은 매장 와이파이에서 포스기(_storepos._tcp.)를 1초 내로 자동 탐색합니다.
 */
class NsdDiscoverer(context: Context) {
    data class DiscoveredPos(
        val serviceName: String,
        val host: String,
        val port: Int,
        val storeId: String,
        val storeName: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("serviceName", serviceName)
            .put("host", host)
            .put("port", port)
            .put("storeId", storeId)
            .put("storeName", storeName)
    }

    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val found = LinkedHashMap<String, DiscoveredPos>()
    var onListChanged: ((List<DiscoveredPos>) -> Unit)? = null

    fun start() {
        stop()
        val mgr = nsd ?: return
        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType.contains("storepos")) {
                    resolveServiceCompat(mgr, service)
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {
                synchronized(found) { found.remove(service.serviceName) }
                onListChanged?.invoke(list())
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { mgr.stopServiceDiscovery(this) }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = dl
        runCatching { mgr.discoverServices(NsdAdvertiser.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl) }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceCompat(mgr: NsdManager, service: NsdServiceInfo) {
        mgr.resolveService(service, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceResolved(info: NsdServiceInfo) {
                val hostAddr = if (Build.VERSION.SDK_INT >= 34) {
                    info.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress
                        ?: info.hostAddresses.firstOrNull()?.hostAddress
                } else {
                    info.host?.hostAddress
                }.orEmpty()
                if (hostAddr.isBlank()) return
                val attrs = info.attributes
                val storeId = attrs["storeId"]?.let { String(it, StandardCharsets.UTF_8) }.orEmpty()
                val storeName = attrs["storeName"]?.let { String(it, StandardCharsets.UTF_8) }.orEmpty()
                val item = DiscoveredPos(info.serviceName, hostAddr, info.port, storeId, storeName)
                synchronized(found) { found[info.serviceName] = item }
                onListChanged?.invoke(list())
            }
        })
    }

    fun list(): List<DiscoveredPos> = synchronized(found) { found.values.toList() }

    fun listJson(): JSONArray = JSONArray().apply { list().forEach { put(it.toJson()) } }

    fun stop() {
        val mgr = nsd ?: return
        val dl = discoveryListener ?: return
        discoveryListener = null
        runCatching { mgr.stopServiceDiscovery(dl) }
    }
}

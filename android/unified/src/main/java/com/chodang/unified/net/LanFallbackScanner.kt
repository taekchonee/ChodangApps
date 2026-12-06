package com.chodang.unified.net

import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * QR 페어링 코드 파서 및 mDNS 차단 공유기용 로컬 /24 최후 폴백 스캐너.
 */
object LanFallbackScanner {
    data class PairPayload(
        val host: String,
        val port: Int,
        val token: String,
        val storeId: String,
        val storeName: String
    )

    fun parsePairUri(raw: String): PairPayload? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("storepos://pair")) return null
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return null
        val host = uri.getQueryParameter("host")?.trim().orEmpty()
        if (host.isEmpty()) return null
        val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 8080
        val token = uri.getQueryParameter("token").orEmpty()
        val storeId = uri.getQueryParameter("storeId").orEmpty()
        val storeName = uri.getQueryParameter("storeName").orEmpty()
        return PairPayload(host, port, token, storeId, storeName)
    }

    fun localIpv4Addresses(): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        out += addr.hostAddress.orEmpty()
                    }
                }
            }
        }
        return out.filter { it.isNotBlank() }
    }

    /**
     * mDNS가 막힌 특수 공유기 환경에서만 1~254 대역을 병렬 스캔합니다.
     */
    fun scanSubnet(port: Int = 8080, timeoutMs: Int = 650): List<NsdDiscoverer.DiscoveredPos> {
        val ips = localIpv4Addresses()
        val prefix = ips.firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
            ?.substringBeforeLast('.') ?: return emptyList()
        val pool = Executors.newFixedThreadPool(32)
        val hits = java.util.Collections.synchronizedList(mutableListOf<NsdDiscoverer.DiscoveredPos>())
        for (i in 1..254) {
            val ip = "$prefix.$i"
            pool.execute {
                runCatching {
                    val conn = URL("http://$ip:$port/api/health").openConnection() as HttpURLConnection
                    conn.connectTimeout = timeoutMs
                    conn.readTimeout = timeoutMs
                    if (conn.responseCode == 200) {
                        val txt = conn.inputStream.bufferedReader().use { it.readText() }
                        val obj = JSONObject(txt)
                        if (obj.optBoolean("unified", false)) {
                            hits += NsdDiscoverer.DiscoveredPos(
                                serviceName = "fallback-$ip",
                                host = ip,
                                port = port,
                                storeId = obj.optString("storeId", ""),
                                storeName = obj.optString("storeName", "매장 포스")
                            )
                        }
                    }
                    conn.disconnect()
                }
            }
        }
        pool.shutdown()
        runCatching { pool.awaitTermination(4500, TimeUnit.MILLISECONDS) }
        return hits.toList()
    }
}

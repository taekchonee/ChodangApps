package com.chodang.unified.net

import android.content.Context
import com.chodang.unified.core.ModuleEntitlement
import com.chodang.unified.core.PosLedgerDb
import com.chodang.unified.core.RolePrefs

/**
 * 통신 이중화 추상화 계층.
 * - 기본 모드 (LocalWifiTransport): 매장 내 와이파이 mDNS/QR/로컬 허브 통신만 수행 (서버비 0원)
 * - 유료 옵션 (CloudRelayTransport): addonLte == true 계정에 한해서만 Stage 2 클라우드 중계를 켭니다.
 */
interface SyncTransport {
    val modeName: String
    fun resolveBaseUrl(context: Context): String
    fun isCloudRelayActive(context: Context): Boolean
}

object LocalWifiTransport : SyncTransport {
    override val modeName: String = "local-wifi"

    override fun resolveBaseUrl(context: Context): String = RolePrefs(context).activeBaseUrl()

    override fun isCloudRelayActive(context: Context): Boolean = false
}

object CloudRelayTransport : SyncTransport {
    override val modeName: String = "cloud-lte-relay"

    override fun resolveBaseUrl(context: Context): String {
        val local = RolePrefs(context).activeBaseUrl()
        // 2단계에서 외부 클라우드 중계 URL이 연결될 예정 (현재는 로컬 허브 우선)
        return local
    }

    override fun isCloudRelayActive(context: Context): Boolean {
        val ent: ModuleEntitlement = PosLedgerDb.get(context).getEntitlement()
        return ent.addonLte
    }
}

object TransportSelector {
    fun current(context: Context): SyncTransport {
        val ent = PosLedgerDb.get(context).getEntitlement()
        return if (ent.addonLte) CloudRelayTransport else LocalWifiTransport
    }
}

package com.chodang.unified.core

import android.content.Context
import android.os.Build
import java.util.UUID

enum class DeviceRole(val id: String, val label: String) {
    UNSET("unset", "미설정"),
    POS("pos", "포스 (메인 허브)"),
    KDS("kds", "주방 (KDS 모니터)"),
    STAFF("staff", "홀 / 직원"),
    TABLET("tablet", "테이블 (손님 주문)");

    companion object {
        fun fromId(id: String?): DeviceRole = entries.firstOrNull { it.id == id } ?: UNSET
    }
}

enum class StaffSubRole(val id: String, val label: String) {
    HALL("hall", "홀 서빙"),
    KITCHEN("kitchen", "주방 직원"),
    OWNER("owner", "사장님(관리자)");

    companion object {
        fun fromId(id: String?): StaffSubRole = entries.firstOrNull { it.id == id } ?: HALL
    }
}

/**
 * 기기별 역할·네트워크 연결 정보 로컬 설정 (민감 비밀번호는 저장하지 않음).
 */
class RolePrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("unified_role_prefs", Context.MODE_PRIVATE)

    var role: DeviceRole
        get() = DeviceRole.fromId(prefs.getString("role", null))
        set(v) { prefs.edit().putString("role", v.id).apply() }

    var subRole: StaffSubRole
        get() = StaffSubRole.fromId(prefs.getString("sub_role", null))
        set(v) { prefs.edit().putString("sub_role", v.id).apply() }

    val deviceId: String
        get() {
            val cur = prefs.getString("device_id", null)
            if (!cur.isNullOrBlank()) return cur
            val created = "dev-" + UUID.randomUUID().toString().take(12)
            prefs.edit().putString("device_id", created).apply()
            return created
        }

    var deviceName: String
        get() = prefs.getString("device_name", null)?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "Android")
        set(v) { prefs.edit().putString("device_name", v.trim()).apply() }

    var storeId: String
        get() {
            val cur = prefs.getString("store_id", null)
            if (!cur.isNullOrBlank()) return cur
            val created = "store-" + UUID.randomUUID().toString().take(6)
            prefs.edit().putString("store_id", created).apply()
            return created
        }
        set(v) { prefs.edit().putString("store_id", v.trim()).apply() }

    var storeName: String
        get() = prefs.getString("store_name", null)?.takeIf { it.isNotBlank() } ?: "내 매장"
        set(v) { prefs.edit().putString("store_name", v.trim()).apply() }

    var pairToken: String
        get() {
            val cur = prefs.getString("pair_token", null)
            if (!cur.isNullOrBlank()) return cur
            val created = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
            prefs.edit().putString("pair_token", created).apply()
            return created
        }
        set(v) { prefs.edit().putString("pair_token", v.trim()).apply() }

    var posHost: String
        get() = prefs.getString("pos_host", "").orEmpty()
        set(v) { prefs.edit().putString("pos_host", v.trim()).apply() }

    var posPort: Int
        get() = prefs.getInt("pos_port", 8080)
        set(v) { prefs.edit().putInt("pos_port", v.coerceIn(1, 65535)).apply() }

    var btSpeakerName: String
        get() = prefs.getString("bt_speaker_name", "").orEmpty()
        set(v) { prefs.edit().putString("bt_speaker_name", v.trim()).apply() }

    var btSpeakerMac: String
        get() = prefs.getString("bt_speaker_mac", "").orEmpty()
        set(v) { prefs.edit().putString("bt_speaker_mac", v.trim().uppercase()).apply() }

    var alertsEnabled: Boolean
        get() = prefs.getBoolean("alerts_enabled", true)
        set(v) { prefs.edit().putBoolean("alerts_enabled", v).apply() }

    var ttsRate: Float
        get() = prefs.getFloat("tts_rate", 1.0f)
        set(v) { prefs.edit().putFloat("tts_rate", v.coerceIn(0.6f, 1.8f)).apply() }

    var webBundleBaseUrl: String
        get() = prefs.getString("web_bundle_base", "").orEmpty()
        set(v) { prefs.edit().putString("web_bundle_base", v.trim().trimEnd('/')).apply() }

    var receiptSkipSec: Int
        get() = prefs.getInt("receipt_skip_sec", 5)
        set(v) { prefs.edit().putInt("receipt_skip_sec", v.coerceIn(0, 30)).apply() }

    var announceMenu: Boolean
        get() = prefs.getBoolean("announce_menu", false)
        set(v) { prefs.edit().putBoolean("announce_menu", v).apply() }

    var diagOverlay: Boolean
        get() = prefs.getBoolean("diag_overlay", false)
        set(v) { prefs.edit().putBoolean("diag_overlay", v).apply() }

    var devUpdateUrl: String
        get() = prefs.getString("dev_update_url", "").orEmpty()
        set(v) { prefs.edit().putString("dev_update_url", v.trim()).apply() }

    var pendingAutoScout: Boolean
        get() = prefs.getBoolean("pending_auto_scout", false)
        set(v) { prefs.edit().putBoolean("pending_auto_scout", v).apply() }

    var licenseKey: String
        get() = prefs.getString("license_key", "").orEmpty()
        set(v) { prefs.edit().putString("license_key", v.trim().uppercase()).apply() }

    var cloudServerUrl: String
        get() = prefs.getString("cloud_server_url", "").orEmpty()
        set(v) { prefs.edit().putString("cloud_server_url", v.trim().trimEnd('/')).apply() }

    var sessionCode: String
        get() = prefs.getString("session_code", "").orEmpty()
        set(v) { prefs.edit().putString("session_code", v.trim().uppercase()).apply() }

    fun suggestedActivationBaseUrl(): String {
        if (cloudServerUrl.isNotBlank()) return cloudServerUrl
        val raw = devUpdateUrl.trim()
        if (raw.isBlank()) return ""
        val withScheme = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
        return runCatching {
            val host = java.net.URI(withScheme).host.orEmpty()
            if (host.isNotBlank()) "http://$host:3000" else ""
        }.getOrDefault("")
    }

    fun activeBaseUrl(): String {
        if (role == DeviceRole.POS) return "http://127.0.0.1:$posPort"
        val host = posHost
        return if (host.isNotBlank()) "http://$host:$posPort" else ""
    }

    companion object {
        private val URL_RE = Regex("(https?://[^/\\s]+(?::\\d+)?)(?:/[^\\s]*)?", RegexOption.IGNORE_CASE)
        private val LICENSE_RE = Regex("\\b(LIC-[A-Z0-9-]{4,32})\\b", RegexOption.IGNORE_CASE)
        private val CODE_RE = Regex("\\b(CD-[A-Z0-9]{4,8})\\b", RegexOption.IGNORE_CASE)

        /**
         * 클립보드 문자열에서 (서버BaseURL, 라이선스 키, 세션 코드)를 추출한다.
         */
        fun parseLicenseClipboard(raw: String): Triple<String, String, String>? {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return null
            val lic = LICENSE_RE.find(trimmed)?.groupValues?.getOrNull(1)?.uppercase() ?: return null
            val baseUrl = URL_RE.find(trimmed)?.groupValues?.getOrNull(1)?.trimEnd('/').orEmpty()
            val code = CODE_RE.find(trimmed)?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
            return Triple(baseUrl, lic, code)
        }
    }
}

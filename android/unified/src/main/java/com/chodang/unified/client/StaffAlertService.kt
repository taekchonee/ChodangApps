package com.chodang.unified.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import com.chodang.unified.R
import com.chodang.unified.core.DeviceRole
import com.chodang.unified.core.RolePrefs
import com.chodang.unified.net.LanFallbackScanner
import com.chodang.unified.net.NsdDiscoverer
import com.chodang.unified.net.TransportSelector
import com.chodang.unified.ui.LauncherActivity
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 직원·주방 백그라운드 알림 서비스.
 * - mDNS 자동탐색 → QR 저장 호스트 → /24 폴백 순으로 포스 허브를 찾습니다.
 * - 롱폴링(/api/announce)으로 문구·무전 클립·실시간 무전 스트림을 받아 재생합니다.
 */
class StaffAlertService : Service() {
    companion object {
        private const val CHANNEL_ID = "unified_staff_alert"
        private const val NOTIF_ID = 2002

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var statusText: String = "대기 중"
            private set

        var onStatusChanged: (() -> Unit)? = null

        fun start(context: Context) {
            val i = Intent(context, StaffAlertService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StaffAlertService::class.java))
        }
    }

    private lateinit var prefs: RolePrefs
    private var discoverer: NsdDiscoverer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val audioExec = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = false

    @Volatile
    private var sinceSeq = -1L

    override fun onCreate() {
        super.onCreate()
        prefs = RolePrefs(this)
        ensureChannel()
        val notif = buildNotification("포스 연결 찾는 중...")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }

        isRunning = true
        initTts()
        discoverer = NsdDiscoverer(this).also { d ->
            d.onListChanged = { list ->
                val hit = list.firstOrNull { prefs.storeId.isBlank() || it.storeId == prefs.storeId } ?: list.firstOrNull()
                if (hit != null && prefs.posHost != hit.host) {
                    prefs.posHost = hit.host
                    prefs.posPort = hit.port
                }
            }
            d.start()
        }
        startPollLoop()
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        isConnected = false
        discoverer?.stop()
        runCatching { tts?.shutdown() }
        audioExec.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun initTts() {
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                val rc = tts?.setLanguage(Locale.KOREAN)
                ttsReady = rc != TextToSpeech.LANG_MISSING_DATA && rc != TextToSpeech.LANG_NOT_SUPPORTED
                tts?.setSpeechRate(prefs.ttsRate)
            }
        }
    }

    private fun startPollLoop() {
        running = true
        Thread {
            while (running) {
                val base = resolveHubBase()
                if (base.isBlank()) {
                    updateStatus(false, "와이파이에서 포스기 찾는 중...")
                    Thread.sleep(2500L)
                    continue
                }
                val ok = pollOnce(base)
                if (!ok) {
                    updateStatus(false, "포스 재연결 중...")
                    Thread.sleep(2000L)
                }
            }
        }.start()
    }

    private fun resolveHubBase(): String {
        val cur = TransportSelector.current(this).resolveBaseUrl(this)
        if (cur.isNotBlank()) return cur
        val mDnsHit = discoverer?.list()?.firstOrNull()
        if (mDnsHit != null) {
            prefs.posHost = mDnsHit.host
            prefs.posPort = mDnsHit.port
            return "http://${mDnsHit.host}:${mDnsHit.port}"
        }
        val scanHit = LanFallbackScanner.scanSubnet(prefs.posPort).firstOrNull()
        if (scanHit != null) {
            prefs.posHost = scanHit.host
            prefs.posPort = scanHit.port
            return "http://${scanHit.host}:${scanHit.port}"
        }
        return ""
    }

    private fun pollOnce(base: String): Boolean = runCatching {
        val u = "$base/api/announce?since=$sinceSeq&wait=22000" +
            "&dev=${enc(prefs.deviceId)}&role=${enc(prefs.subRole.id)}&model=${enc(prefs.deviceName)}&mode=${enc(prefs.role.id)}"
        val conn = URL(u).openConnection() as HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 28000
        if (conn.responseCode != 200) {
            conn.disconnect()
            return@runCatching false
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        updateStatus(true, "연결됨 (${prefs.role.label})")

        val root = JSONObject(text)
        sinceSeq = root.optLong("seq", sinceSeq)
        val items = root.optJSONArray("items") ?: return@runCatching true
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            if (!shouldPlayForRole(it.optString("target", "all"))) continue
            val audioId = it.optString("audioId")
            val isLive = it.optBoolean("live", false)
            val msg = it.optString("textWithMenu").ifBlank { it.optString("text") }
            when {
                isLive && audioId.isNotBlank() -> audioExec.execute { playLiveStream(base, audioId) }
                audioId.isNotBlank() -> audioExec.execute { playClip(base, audioId) }
                msg.isNotBlank() -> audioExec.execute { speakText(base, msg) }
            }
        }
        true
    }.getOrDefault(false)

    private fun shouldPlayForRole(target: String): Boolean {
        if (target == "all" || target.isBlank()) return true
        return when (prefs.role) {
            DeviceRole.KDS -> target == "kitchen" || target == "kds"
            DeviceRole.STAFF -> when (prefs.subRole.id) {
                "owner" -> target == "owner" || target == "server" || target == "kitchen"
                "hall" -> target == "server" || target == "hall"
                else -> target == "kitchen"
            }
            else -> false
        }
    }

    private fun speakText(base: String, msg: String) {
        if (!prefs.alertsEnabled) return
        wakeBluetoothIfNeeded()
        if (ttsReady && tts != null) {
            tts?.setSpeechRate(prefs.ttsRate)
            tts?.speak(msg, TextToSpeech.QUEUE_ADD, null, "u-${System.currentTimeMillis()}")
            return
        }
        // 로컬 TTS가 없으면 포스기 WAV 합성 폴백
        runCatching {
            val conn = URL("$base/api/tts?text=${enc(msg)}").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 6000
            if (conn.responseCode == 200) {
                val bytes = conn.inputStream.use { it.readBytes() }
                playWavOrAudioBytes(bytes, "tts.wav")
            }
            conn.disconnect()
        }
    }

    private fun playClip(base: String, id: String) {
        runCatching {
            val conn = URL("$base/api/walkie/clip?id=${enc(id)}").openConnection() as HttpURLConnection
            if (conn.responseCode == 200) {
                val bytes = conn.inputStream.use { it.readBytes() }
                playWavOrAudioBytes(bytes, "walkie.m4a")
            }
            conn.disconnect()
        }
    }

    private fun playLiveStream(base: String, id: String) {
        val sampleRate = 16000
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            maxOf(minBuf, 4096),
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        runCatching {
            track.play()
            var from = 0
            while (running) {
                val conn = URL("$base/api/walkie/live/pull?id=${enc(id)}&from=$from").openConnection() as HttpURLConnection
                conn.readTimeout = 12000
                if (conn.responseCode != 200) {
                    conn.disconnect()
                    break
                }
                val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                conn.disconnect()
                val chunks = o.optJSONArray("chunks")
                if (chunks != null) {
                    for (i in 0 until chunks.length()) {
                        val b64 = chunks.optString(i)
                        val pcm = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        track.write(pcm, 0, pcm.size)
                    }
                }
                from = o.optInt("next", from)
                if (o.optBoolean("ended", false)) break
            }
        }
        runCatching {
            track.stop()
            track.release()
        }
    }

    private fun playWavOrAudioBytes(bytes: ByteArray, fileName: String) {
        if (bytes.isEmpty()) return
        val tmp = File(cacheDir, fileName)
        tmp.writeBytes(bytes)
        val mp = MediaPlayer()
        runCatching {
            mp.setDataSource(tmp.absolutePath)
            mp.prepare()
            mp.start()
            Thread.sleep((mp.duration.coerceIn(300, 15_000)).toLong())
        }
        runCatching { mp.release() }
        tmp.delete()
    }

    private fun wakeBluetoothIfNeeded() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (!am.isBluetoothA2dpOn) return
        val sr = 16000
        val samples = ShortArray(sr / 10) // 100ms 무음 톤으로 이어폰 슬립 해제
        val at = AudioTrack(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build(),
            AudioFormat.Builder().setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            samples.size * 2,
            AudioTrack.MODE_STATIC,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        runCatching {
            at.write(samples, 0, samples.size)
            at.play()
            Thread.sleep(140L)
        }
        runCatching { at.release() }
    }

    private fun updateStatus(connected: Boolean, text: String) {
        isConnected = connected
        statusText = text
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
        onStatusChanged?.invoke()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "주방/홀 음성 알림", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(status: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, LauncherActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return b.setContentTitle("매장 스마트 알림 (${prefs.role.label})")
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun enc(s: String): String = runCatching { URLEncoder.encode(s, "UTF-8") }.getOrDefault(s)
}

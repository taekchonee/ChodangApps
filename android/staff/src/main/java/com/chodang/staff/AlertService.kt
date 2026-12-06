package com.chodang.staff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 초당예반 주방 알림 서비스.
 * - 매장 Wi-Fi 우선 연결 → 외부 LTE(포트포워딩) 자동 폴백
 * - 2-Tier 하이브리드 음성: Tier 1 포스기 `/api/tts` 고급 AI 여성 음성(로컬 캐시 50건) → 실패/404 시 0ms Tier 2 내장 TTS 자동 폴백
 * - 고급 컨시어지 3음 벨 차임 / 기존 실로폰 / 무음 선택 지원
 */
class AlertService : Service() {

    companion object {
        const val PORT = 8080
        private const val CH = "alert"
        private const val MAX_TTS_CACHE_FILES = 50
        @Volatile var status = "꺼짐"; private set
        @Volatile var instance: AlertService? = null; private set
        @Volatile var voiceState: VoiceOrderController.StateInfo = VoiceOrderController.StateInfo(
            VoiceOrderController.State.IDLE,
            "대기 중"
        ); private set
        @Volatile var onVoiceStateListener: ((VoiceOrderController.StateInfo) -> Unit)? = null

        fun start(ctx: Context) {
            if (Prefs(ctx).deviceMode == "menu") return   // 손님 메뉴판 기기에서는 직원용 알림 서비스를 켜지 않음 (KDS·직원 기기는 켬)
            val i = Intent(ctx, AlertService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, AlertService::class.java)) }

        fun baseUrl(prefs: Prefs): String {
            val ab = prefs.activeBase
            // 외부(LTE) 주소는 사장님 모드에서만 사용
            if (ab.isNotEmpty() && (prefs.lteEnabled || prefs.extHost.isBlank() || !ab.contains(prefs.extHost.trim()))) return ab
            return if (prefs.host.isNotEmpty()) "http://${prefs.host}:$PORT"
            else if (prefs.lteEnabled && prefs.extHost.isNotBlank() && prefs.extPort > 0) "http://${prefs.extHost.trim()}:${prefs.extPort}"
            else ""
        }

        /**
         * 기존 앱 알림 벨(고급 3음 벨 / 실로폰) 16-bit 모노 PCM 생성 (송신 시작음·온에어 수신 시작음 공용).
         * - forceSound=true 면 알림음이 "off" 여도 기본 고급 3음 벨을 생성(워키토키 송신자용)
         */
        internal fun buildWalkieBellPcm(
            rate: Int,
            style: String,
            leadSec: Double,
            gapSec: Double,
            forceSound: Boolean = false,
            descending: Boolean = false
        ): ShortArray {
            val eff = if (style == "off" && forceSound) "luxury" else style
            val leadN = (leadSec * rate).toInt().coerceAtLeast(0)
            val gapN = (gapSec * rate).toInt().coerceAtLeast(0)
            val buf: DoubleArray = if (eff == "off") {
                DoubleArray(leadN + gapN) { i ->
                    if (i < leadN) Math.sin(2.0 * Math.PI * 200.0 * i / rate) * 0.002 else 0.0
                }
            } else if (eff == "xylophone") {
                val baseNotes = listOf(523.25, 659.25, 783.99, 1046.50)
                val notes = if (descending) baseNotes.reversed() else baseNotes
                val step = if (descending) 0.08 else 0.14
                val ring = if (descending) 0.25 else 0.45
                val total = leadN + ((step * (notes.size - 1) + ring) * rate).toInt() + gapN
                DoubleArray(total).also { out ->
                    for (i in 0 until leadN) out[i] = Math.sin(2.0 * Math.PI * 200.0 * i / rate) * 0.002
                    notes.forEachIndexed { k, f ->
                        val start = leadN + (step * k * rate).toInt()
                        val n = (ring * rate).toInt()
                        val gain = if (k == notes.size - 1) 0.30 else 0.24
                        for (i in 0 until n) {
                            val t = i.toDouble() / rate
                            val env = minOf(1.0, t / 0.008) * Math.exp(-t * (if (descending) 7.5 else 5.0))
                            val v = Math.sin(2.0 * Math.PI * f * t) +
                                0.25 * Math.sin(4.0 * Math.PI * f * t) +
                                0.08 * Math.sin(6.0 * Math.PI * f * t)
                            if (start + i < total) out[start + i] += v * env * gain
                        }
                    }
                }
            } else {
                val baseNotes = listOf(392.00, 587.33, 880.00) // G4 -> D5 -> A5 (고급 3음 벨, descending 시 A5 -> D5 -> G4)
                val notes = if (descending) baseNotes.reversed() else baseNotes
                val step = if (descending) 0.09 else 0.13
                val ring = if (descending) 0.22 else 0.34
                val total = leadN + ((step * (notes.size - 1) + ring) * rate).toInt() + gapN
                DoubleArray(total).also { out ->
                    for (i in 0 until leadN) out[i] = Math.sin(2.0 * Math.PI * 200.0 * i / rate) * 0.002
                    notes.forEachIndexed { k, f ->
                        val start = leadN + (step * k * rate).toInt()
                        val n = (ring * rate).toInt()
                        val gain = when (k) {
                            0 -> 0.24
                            1 -> 0.27
                            else -> 0.31
                        }
                        for (i in 0 until n) {
                            val t = i.toDouble() / rate
                            val env = minOf(1.0, t / 0.012) * Math.exp(-t * (if (descending) 8.5 else 6.4))
                            val v = Math.sin(2.0 * Math.PI * f * t) +
                                0.16 * Math.sin(4.0 * Math.PI * f * t) +
                                0.05 * Math.sin(6.0 * Math.PI * f * t) +
                                0.06 * Math.sin(2.0 * Math.PI * (f * 1.003) * t)
                            if (start + i < total) out[start + i] += v * env * gain
                        }
                    }
                }
            }
            return ShortArray(buf.size) { (buf[it].coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort() }
        }
    }

    private val lock = Object()
    @Volatile private var running = false
    private lateinit var prefs: Prefs
    private lateinit var cm: ConnectivityManager
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var mediaPlayer: MediaPlayer? = null
    @Volatile private var hasMicFgsType = false
    @Volatile private var voiceCmdBusy = false
    @Volatile private var micFocusHeld = false
    @Volatile private var legacyFocusHeld = false
    @Volatile private var activeChimeTrack: AudioTrack? = null
    lateinit var voiceOrder: VoiceOrderController
        private set

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = wake()
        override fun onLost(network: Network) = wake()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        cm = getSystemService(ConnectivityManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CH, "초당예반 주방 알림", NotificationManager.IMPORTANCE_LOW))
        }
        startForegroundSafe("시작하는 중…")
        cm.registerDefaultNetworkCallback(netCallback)
        initTts()
        voiceOrder = VoiceOrderController(
            ctx = this,
            prefs = prefs,
            speakFn = { msg, onDone -> speak(msg, playChime = false, onDone = onDone, local = true) },
            stopSpeakFn = { stopLocalVoiceOnly() },
            logFn = { msg -> sendLog(msg) },
            onSelfBroadcastSent = { sentText -> markSelfBroadcast(sentText) },
            onSelfAudioIdSent = { clipId -> markSelfAudioId(clipId) },
            onStateChanged = { info ->
                voiceState = info
                onVoiceStateListener?.invoke(info)
            },
            setVoiceBusyFn = { busy -> setVoiceCmdBusy(busy) },
            setMicFocusHeldFn = { held -> setMicFocusHeld(held) },
            ensureMicFgsFn = { ensureMicFgsIfNeeded() }
        )
        voiceOrder.syncActivation()
        running = true
        thread(name = "alert-loop", isDaemon = true) { loop() }
    }

    private fun startForegroundSafe(text: String) {
        val n = notification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            val hasMic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val wantMic = prefs.isVoiceCmdActive && hasMic
            val fgsType = if (wantMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            val micOk = runCatching { startForeground(1, n, fgsType); wantMic }
                .getOrElse {
                    runCatching { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
                    false
                }
            hasMicFgsType = micOk
        } else {
            hasMicFgsType = true
            startForeground(1, n)
        }
    }

    fun ensureMicFgsIfNeeded(): Boolean {
        if (Build.VERSION.SDK_INT >= 34 && !hasMicFgsType) {
            val hasMic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasMic && prefs.isVoiceCmdActive) {
                startForegroundSafe(status.ifEmpty { "알림 받는 중" })
            }
        }
        return hasMicFgsType
    }

    fun syncRoleAndVoice() {
        if (::voiceOrder.isInitialized) voiceOrder.syncActivation()
        startForegroundSafe(status.ifEmpty { "알림 받는 중" })
        wake()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        syncRoleAndVoice()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        wake()
        if (::voiceOrder.isInitialized) voiceOrder.destroy()
        runCatching { cm.unregisterNetworkCallback(netCallback) }
        main.removeCallbacks(speakWatchdog)
        releasePlayer()
        releaseFocus()
        tts?.shutdown()
        instance = null
        status = "꺼짐"
        super.onDestroy()
    }

    fun wake() = synchronized(lock) { lock.notifyAll() }
    private fun sleep(ms: Long) = synchronized(lock) { if (running) lock.wait(ms) }

    // ---------------- 2-Tier 하이브리드 음성 (AI 여성 보이스 + 내장 TTS 즉시 폴백) ----------------

    fun initTts() {
        ttsReady = false
        tts?.shutdown()
        val engine = prefs.engine.ifEmpty { null }
        tts = TextToSpeech(this, { ok ->
            if (ok == TextToSpeech.SUCCESS) {
                val t = tts ?: return@TextToSpeech
                t.language = Locale.KOREAN
                t.setPitch(0.98f)
                t.voices?.firstOrNull { it.name == prefs.voice }?.let { t.voice = it }
                t.setAudioAttributes(navAttrs)
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (id == null || id == currentUtteranceId) afterSpeak() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { if (id == null || id == currentUtteranceId) afterSpeak() }
                })
                ttsReady = true
                sendLog("TTS 준비 완료")
            } else {
                sendLog("TTS 초기화 실패 ($ok)")
            }
        }, engine)
    }

    private var focus: AudioFocusRequest? = null
    private val navAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private data class SpeakItem(
        val text: String,
        val chime: Boolean = true,
        val onDone: (() -> Unit)? = null,
        val audioClipId: String? = null,
        val local: Boolean = false,  // true 면 PC 음성 대신 폰 내장 음성으로 즉시 읽음 (음성명령 복창용)
        val liveId: String? = null,  // 워키토키 실시간(온에어) 방송 번호
        val urgent: Boolean = false  // 사장님 호출·태블릿 오류 등 긴급 방송 우선 삽입
    ) {
        val isWalkie: Boolean get() = audioClipId != null || liveId != null
    }
    private class LiveSession(val uid: String) {
        @Volatile var cancelled = false
        @Volatile var released = false
        @Volatile var track: AudioTrack? = null
        val lock = Object()
    }
    @Volatile private var liveSession: LiveSession? = null
    private val main = Handler(Looper.getMainLooper())
    private val speakQueue = ArrayDeque<SpeakItem>()
    private var speaking = false
    private var currentItem: SpeakItem? = null
    private var currentOnDone: (() -> Unit)? = null
    @Volatile private var currentUtteranceId: String? = null
    @Volatile private var lastSelfBroadcastText: String = ""
    @Volatile private var lastSelfBroadcastAt: Long = 0L
    private val lastSelfAudioIds = LinkedHashMap<String, Long>(16, 0.75f, false)
    private var ttsErrors = 0

    private fun markSelfBroadcast(text: String) {
        lastSelfBroadcastText = text.trim()
        lastSelfBroadcastAt = System.currentTimeMillis()
    }

    @Synchronized
    private fun markSelfAudioId(id: String) {
        val k = id.trim()
        if (k.isEmpty()) return
        val now = System.currentTimeMillis()
        val it = lastSelfAudioIds.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value >= 30_000L) it.remove()
        }
        lastSelfAudioIds[k] = now
        while (lastSelfAudioIds.size > 10) {
            val firstKey = lastSelfAudioIds.keys.firstOrNull() ?: break
            lastSelfAudioIds.remove(firstKey)
        }
    }

    @Synchronized
    private fun isSelfAudioId(id: String): Boolean {
        val k = id.trim()
        if (k.isEmpty()) return false
        val now = System.currentTimeMillis()
        val it = lastSelfAudioIds.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value >= 30_000L) it.remove()
        }
        return lastSelfAudioIds.containsKey(k)
    }
    private val speakWatchdog = Runnable {
        if (speaking) {
            releasePlayer()
            currentUtteranceId = null
            val cb = currentOnDone
            currentOnDone = null
            cb?.invoke()
            drainSpeak()
        }
    }

    fun isTtsReady(): Boolean = (tts != null && ttsReady) || (prefs.ttsMode == "auto" && baseUrl(prefs).isNotEmpty())

    /**
     * 다른 소리(유튜브 등)를 잠깐 멈추고 → 고급 차임(블루투스 이어폰 깨우기 포함)
     * → Tier 1 고급 AI 여성 음성(캐시/포스기 `/api/tts`) 또는 0ms Tier 2 내장 TTS 읽기
     * → 끝나면 다른 소리 원래대로 복귀. 여러 문장이 와도 하나씩 순서대로 재생.
     */
    fun speak(text: String, playChime: Boolean = true, onDone: (() -> Unit)? = null, local: Boolean = false, urgent: Boolean = false) {
        main.post {
            if (!isTtsReady()) {
                onDone?.invoke()
                return@post
            }
            val item = SpeakItem(text, playChime, onDone, local = local, urgent = urgent)
            if (local) {
                val cur = currentItem
                if (speaking && cur != null && !cur.local) {
                    main.removeCallbacks(speakWatchdog)
                    currentUtteranceId = null
                    currentOnDone = null
                    releasePlayer()
                    runCatching { tts?.stop() }
                    speakQueue.addFirst(cur)
                    speaking = false
                    currentItem = null
                }
                val idx = speakQueue.indexOfFirst { !it.local }.let { if (it < 0) speakQueue.size else it }
                speakQueue.add(idx, item)
            } else if (urgent) {
                val idx = speakQueue.indexOfFirst { !it.isWalkie && !it.urgent && !it.local }.let { if (it < 0) speakQueue.size else it }
                speakQueue.add(idx, item)
            } else {
                speakQueue.addLast(item)
            }
            if (!speaking) drainSpeak()
        }
    }

    fun setVoiceCmdBusy(busy: Boolean) {
        main.post {
            voiceCmdBusy = busy
            if (busy) {
                val cur = currentItem
                if (speaking && cur != null && !cur.local) {
                    main.removeCallbacks(speakWatchdog)
                    currentUtteranceId = null
                    currentOnDone = null
                    releasePlayer()
                    runCatching { tts?.stop() }
                    speakQueue.addFirst(cur)
                    speaking = false
                    currentItem = null
                }
            } else {
                if (!speaking && speakQueue.isNotEmpty()) drainSpeak()
            }
        }
    }

    fun setMicFocusHeld(held: Boolean) {
        main.post {
            micFocusHeld = held
            if (held) requestSpeechFocus()
            else if (!speaking) releaseFocus()
        }
    }

    fun stopLocalVoiceOnly() {
        main.post {
            speakQueue.removeAll { it.local }
            val cur = currentItem
            if (speaking && cur != null && cur.local) {
                main.removeCallbacks(speakWatchdog)
                currentUtteranceId = null
                currentOnDone = null
                releasePlayer()
                runCatching { tts?.stop() }
                speaking = false
                currentItem = null
                if (!micFocusHeld) releaseFocus()
                if (!voiceCmdBusy && speakQueue.isNotEmpty()) drainSpeak()
            }
        }
    }

    /**
     * 워키토키 생음성 WAV 클립 재생 (TTS 거치지 않음, 원음 1.0배속). 워키토키는 TTS 보다 우선:
     * - 대기열에서는 TTS 앞(다른 워키토키 뒤)에 들어간다.
     * - TTS 를 읽는 도중이면 그 TTS 를 멈추고 대기열 맨 앞에 되돌려 놓아, 워키토키가 끝난 뒤 처음부터 다시 방송한다.
     */
    fun playWalkieAudio(audioId: String, label: String) =
        enqueueWalkie(SpeakItem(label, chime = true, onDone = null, audioClipId = audioId))

    /** 워키토키 실시간(온에어) 방송 재생: 말하는 소리 조각을 포스기에서 계속 받아 바로 재생 */
    fun playWalkieLive(liveId: String, label: String) =
        enqueueWalkie(SpeakItem(label, chime = false, onDone = null, liveId = liveId))

    private fun enqueueWalkie(walkie: SpeakItem) {
        main.post {
            val lead = speakQueue.indexOfFirst { !it.local && !it.isWalkie }.let { if (it < 0) speakQueue.size else it }
            val cur = currentItem
            if (!voiceCmdBusy && speaking && cur != null && !cur.isWalkie && !cur.local) {
                main.removeCallbacks(speakWatchdog)
                currentUtteranceId = null
                currentOnDone = null
                releasePlayer()
                runCatching { tts?.stop() }
                speakQueue.add(lead, cur)          // 끊긴 TTS: 워키토키 뒤에서 다시 방송
                speakQueue.add(lead, walkie)       // 워키토키: 그 앞
                sendLog("워키토키가 방송을 끊음 → 끝난 뒤 다시 방송: ${cur.text.take(24)}")
                drainSpeak()
            } else {
                speakQueue.add(lead, walkie)
                if (!speaking && !voiceCmdBusy) drainSpeak()
            }
        }
    }

    fun stopSpeaking() {
        main.post {
            main.removeCallbacks(speakWatchdog)
            speakQueue.clear()
            currentOnDone = null
            currentUtteranceId = null
            speaking = false
            releasePlayer()
            runCatching { tts?.stop() }
            releaseFocus()
        }
    }

    private fun drainSpeak() {
        main.removeCallbacks(speakWatchdog)
        releasePlayer()
        val nextIdx = if (voiceCmdBusy) speakQueue.indexOfFirst { it.local } else 0
        if (!running || nextIdx < 0 || nextIdx >= speakQueue.size) {
            speaking = false
            currentItem = null
            currentOnDone = null
            currentUtteranceId = null
            if (!micFocusHeld) releaseFocus()
            return
        }
        speaking = true
        val item = speakQueue.removeAt(nextIdx)
        currentItem = item
        val next = item.text
        currentOnDone = item.onDone
        val uid = "a" + System.nanoTime()
        currentUtteranceId = uid
        main.postDelayed(speakWatchdog, 25_000L)

        val base = baseUrl(prefs)
        val liveId = item.liveId
        if (!liveId.isNullOrEmpty()) {
            if (base.isEmpty()) { afterSpeak(); return }
            main.removeCallbacks(speakWatchdog)
            main.postDelayed(speakWatchdog, 40_000L)
            startLivePlayback(base, liveId, uid)
            return
        }
        val clipId = item.audioClipId
        if (!clipId.isNullOrEmpty() && base.isNotEmpty()) {
            thread(name = "walkie-fetch", isDaemon = true) {
                val wavFile = fetchWalkieClip(base, clipId)
                main.post {
                    if (!running || currentUtteranceId != uid) return@post
                    if (wavFile == null) {
                        sendLog("워키토키 음성 다운로드 실패($clipId)")
                        afterSpeak()
                        return@post
                    }
                    requestSpeechFocus()
                    val chimeMs = if (item.chime) playChime() else 0L
                    val gapMs = if (chimeMs > 0L) chimeMs + 100L else 0L
                    main.postDelayed({
                        if (!running || currentUtteranceId != uid) return@postDelayed
                        if (!playAudioFile(wavFile, uid, fallbackText = "", applySpeed = false)) {
                            sendLog("워키토키 음성 재생 실패($clipId)")
                            afterSpeak()
                        }
                    }, gapMs)
                }
            }
            return
        }

        // 음성명령 복창은 PC 음성 합성을 기다리지 않고 폰 내장 음성으로 바로 읽는다 (내장 음성이 준비된 경우만)
        val useLocal = item.local && tts != null && ttsReady
        val useAi = !useLocal && prefs.ttsMode == "auto" && base.isNotEmpty()
        if (useAi) {
            val preset = prefs.ttsVoicePreset
            val cached = findCachedTts(preset, next)
            if (cached != null) {
                // 이미 로컬 캐시에 있으면 즉시 차임 + AI 음성 재생 (대기 0ms)
                requestSpeechFocus()
                val chimeMs = if (item.chime) playChime() else 0L
                val gapMs = if (chimeMs > 0L) chimeMs + 100L else 0L
                main.postDelayed({
                    if (!running || currentUtteranceId != uid) return@postDelayed
                    if (playAudioFile(cached, uid, next)) return@postDelayed
                    speakWithDeviceTts(next, uid)
                }, gapMs)
            } else {
                // 새 문장(워키토키 등)은 AI 음성을 먼저 받아온 뒤 차임 + 음성 재생 (띠링 후 묵음/타임아웃 방지)
                thread(name = "tts-fetch", isDaemon = true) {
                    val audioFile = fetchOrCacheTts(base, preset, next)
                    main.post {
                        if (!running || currentUtteranceId != uid) return@post
                        requestSpeechFocus()
                        val chimeMs = if (item.chime) playChime() else 0L
                        val gapMs = if (chimeMs > 0L) chimeMs + 100L else 0L
                        main.postDelayed({
                            if (!running || currentUtteranceId != uid) return@postDelayed
                            if (audioFile != null && playAudioFile(audioFile, uid, next)) {
                                return@postDelayed
                            }
                            sendLog("TTS 내장 폴백(${if (audioFile == null) "다운로드실패" else "재생실패"}): ${next.take(24)}")
                            speakWithDeviceTts(next, uid)
                        }, gapMs)
                    }
                }
            }
        } else {
            requestSpeechFocus()
            val chimeMs = if (item.chime) playChime() else 0L
            val gapMs = if (chimeMs > 0L) chimeMs + 100L else 0L
            main.postDelayed({
                if (!running || currentUtteranceId != uid) return@postDelayed
                speakWithDeviceTts(next, uid)
            }, gapMs)
        }
    }

    private fun requestSpeechFocus() {
        val am = getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            if (focus == null) {
                focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(navAttrs)
                    .build()
                am.requestAudioFocus(focus!!)
            }
        } else if (!legacyFocusHeld) {
            @Suppress("DEPRECATION")
            val rc = am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            if (rc == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) legacyFocusHeld = true
        }
    }

    private fun playAudioFile(file: File, uid: String, fallbackText: String, applySpeed: Boolean = true): Boolean {
        return runCatching {
            releasePlayer()
            var started = false
            val mp = MediaPlayer().apply {
                setAudioAttributes(navAttrs)
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    if (currentUtteranceId == uid) afterSpeak()
                }
                setOnErrorListener { _, what, extra ->
                    releasePlayer()
                    if (currentUtteranceId == uid) {
                        if (!started && fallbackText.isNotEmpty()) {
                            sendLog("AI 음성 오류($what/$extra) → 내장 폴백")
                            speakWithDeviceTts(fallbackText, uid)
                        } else {
                            afterSpeak()
                        }
                    }
                    true
                }
                prepare()
                if (applySpeed) {
                    val speed = prefs.rate.coerceIn(0.5f, 2.0f)
                    if (kotlin.math.abs(speed - 1.0f) >= 0.05f) {
                        runCatching { playbackParams = playbackParams.setSpeed(speed) }
                    }
                }
                start()
                started = true
            }
            mediaPlayer = mp
            true
        }.getOrElse {
            releasePlayer()
            false
        }
    }

    private fun speakWithDeviceTts(text: String, uid: String) {
        if (!running || currentUtteranceId != uid) return
        val t = tts
        if (t == null || !ttsReady) {
            sendLog("내장 TTS 미준비로 건너뜀: ${text.take(24)}")
            afterSpeak()
            return
        }
        t.setSpeechRate(prefs.rate)
        val rc = t.speak(text, TextToSpeech.QUEUE_FLUSH, null, uid)
        if (rc != TextToSpeech.SUCCESS) {
            ttsErrors++
            if (ttsErrors >= 2) {
                ttsErrors = 0
                initTts()
            }
            afterSpeak()
        } else {
            ttsErrors = 0
        }
    }

    private fun findCachedTts(preset: String, text: String): File? {
        val dir = File(cacheDir, "tts_cache")
        if (!dir.exists()) return null
        val key = md5("$preset|$text")
        for (ext in listOf("mp3", "wav")) {
            val f = File(dir, "$key.$ext")
            if (f.exists() && f.length() > 256L) {
                runCatching { f.setLastModified(System.currentTimeMillis()) }
                return f
            }
        }
        return null
    }

    private fun fetchOrCacheTts(base: String, preset: String, text: String): File? {
        findCachedTts(preset, text)?.let { return it }
        val dir = File(cacheDir, "tts_cache").apply { if (!exists()) mkdirs() }
        val key = md5("$preset|$text")
        return runCatching {
            val qText = URLEncoder.encode(text, "UTF-8")
            val qVoice = URLEncoder.encode(preset, "UTF-8")
            val conn = (URL("$base/api/tts?text=$qText&voice=$qVoice").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 8500
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                val ct = conn.contentType?.lowercase(Locale.US).orEmpty()
                val ext = if (ct.contains("mpeg") || ct.contains("mp3")) "mp3" else "wav"
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.size <= 256) return@runCatching null
                val target = File(dir, "$key.$ext")
                val tmp = File(dir, "$key.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    target.writeBytes(bytes)
                    tmp.delete()
                }
                pruneTtsCache(dir)
                target
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun pruneTtsCache(dir: File) {
        val files = dir.listFiles { f -> f.isFile && (f.name.endsWith(".mp3") || f.name.endsWith(".wav")) } ?: return
        if (files.size <= MAX_TTS_CACHE_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_TTS_CACHE_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private fun fetchWalkieClip(base: String, clipId: String): File? {
        val dir = File(cacheDir, "walkie_cache").apply { if (!exists()) mkdirs() }
        val safeId = clipId.replace(Regex("[^a-zA-Z0-9_-]"), "").ifEmpty { "clip" }.take(32)
        val target = File(dir, "walkie_$safeId.wav")
        if (target.exists() && target.length() > 64L) return target
        return runCatching {
            val qId = URLEncoder.encode(clipId, "UTF-8")
            val conn = (URL("$base/api/walkie/clip?id=$qId").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 4000
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                val bytes = conn.inputStream.use { it.readBytes() }
                if (bytes.size <= 64) return@runCatching null
                val tmp = File(dir, "walkie_$safeId.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    target.writeBytes(bytes)
                    tmp.delete()
                }
                val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }
                if (files != null && files.size > 10) {
                    files.sortedBy { it.lastModified() }
                        .take(files.size - 10)
                        .forEach { runCatching { it.delete() } }
                }
                target
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** 온에어 방송 재생: 조각을 계속 받아(long-poll) AudioTrack 스트림으로 바로 재생. 끝 표시가 오고 다 재생되면 다음 방송으로 */
    private fun startLivePlayback(base: String, liveId: String, uid: String) {
        requestSpeechFocus()
        val ses = LiveSession(uid)
        liveSession = ses
        thread(name = "walkie-live-play", isDaemon = true) {
            var track: AudioTrack? = null
            try {
                val rate = 16_000
                val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(navAttrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minBuf, 16_000))
                    .build()
                ses.track = track
                var from = 0
                var started = false
                var written = 0L
                val pre = java.io.ByteArrayOutputStream()
                var lastDataAt = System.currentTimeMillis()
                var ended = false
                var cancelledStop = false
                while (!ses.cancelled && !ended) {
                    val r = pullLive(base, liveId, from)
                    val now = System.currentTimeMillis()
                    if (r == null) {
                        if (now - lastDataAt > 4_000L) break
                        Thread.sleep(150)
                        continue
                    }
                    if (r.cancelled) {
                        cancelledStop = true
                        ses.cancelled = true
                        break
                    }
                    from = r.next
                    if (r.data.isNotEmpty()) {
                        lastDataAt = now
                        if (!started) {
                            pre.write(r.data)
                            if (pre.size() >= 6_400 || r.ended) {
                                track.play(); started = true
                                val intro = buildLivePreamblePcm(rate)
                                track.write(intro, 0, intro.size); written += intro.size
                                val b = pre.toByteArray()
                                track.write(b, 0, b.size); written += b.size
                            }
                        } else {
                            track.write(r.data, 0, r.data.size); written += r.data.size
                        }
                    } else if (now - lastDataAt > 6_000L) {
                        break   // 말하던 쪽 연결이 끊김
                    }
                    if (r.ended) ended = true
                }
                if (!cancelledStop && !ses.cancelled && !started && pre.size() > 0) {
                    track.play(); started = true
                    val intro = buildLivePreamblePcm(rate)
                    track.write(intro, 0, intro.size); written += intro.size
                    val b = pre.toByteArray()
                    track.write(b, 0, b.size); written += b.size
                }
                if (!cancelledStop && !ses.cancelled && started) {
                    val frames = written / 2
                    val limit = System.currentTimeMillis() + 4_000L
                    while (!ses.cancelled && track.playbackHeadPosition < frames && System.currentTimeMillis() < limit) Thread.sleep(40)
                }
            } catch (e: Exception) {
                if (!ses.cancelled) sendLog("워키토키 온에어 재생 오류: ${e.message}")
            } finally {
                synchronized(ses.lock) {
                    ses.released = true
                    runCatching { track?.stop() }
                    runCatching { track?.release() }
                    ses.track = null
                }
            }
            main.post {
                if (running && currentUtteranceId == uid) afterSpeak()
            }
        }
    }

    /** 온에어 시작 전 기존 앱 벨 멜로디 + 짧은 무음(16kHz PCM 16bit 모노) 생성 (블루투스 이어폰 깨우기 포함) */
    private fun buildLivePreamblePcm(rate: Int): ByteArray {
        val pcm = buildWalkieBellPcm(rate, prefs.chimeStyle, leadSec = 0.14, gapSec = 0.08, forceSound = false)
        val out = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val s = pcm[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private class LivePull(val next: Int, val ended: Boolean, val data: ByteArray, val cancelled: Boolean = false)

    private fun pullLive(base: String, liveId: String, from: Int): LivePull? = runCatching {
        val conn = (URL("$base/api/walkie/live/pull?id=${URLEncoder.encode(liveId, "UTF-8")}&from=$from").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 1500
            readTimeout = 3500
        }
        try {
            val code = conn.responseCode
            if (code == 404) return@runCatching LivePull(from, true, ByteArray(0))   // 이미 사라진 방송 → 끝난 것으로
            if (code != 200) return@runCatching null
            val b = conn.inputStream.use { it.readBytes() }
            if (b.size < 5) return@runCatching null
            val next = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
                ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
            val flag = b[4].toInt() and 0xFF
            LivePull(next, flag >= 1, b.copyOfRange(5, b.size), cancelled = (flag == 2))
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun releaseChimeTrack() {
        val ct = activeChimeTrack ?: return
        activeChimeTrack = null
        runCatching { ct.stop() }
        runCatching { ct.release() }
    }

    private fun releasePlayer() {
        releaseChimeTrack()
        liveSession?.let { s ->
            s.cancelled = true
            synchronized(s.lock) {
                if (!s.released) runCatching { s.track?.pause(); s.track?.flush() }
            }
        }
        liveSession = null
        mediaPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
    }

    private fun releaseFocus() {
        if (micFocusHeld) return
        val am = getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            focus?.let { runCatching { am.abandonAudioFocusRequest(it) } }
            focus = null
        } else if (legacyFocusHeld) {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(null) }
            legacyFocusHeld = false
        }
    }

    /**
     * 알림음 스타일별 멜로디 생성 및 재생 (ms 길이 반환).
     * - "luxury" (기본): 0.95초 호텔·라운지 스타일 따뜻한 3음 벨 화음 (G4-D5-A5 + BT 깨우기 0.35초)
     * - "xylophone": 기존 4음 실로폰 (C5-E5-G5-C6 + BT 깨우기 0.40초)
     * - "off": 무음 (0ms)
     */
    /** 워키토키 시작음: 앱 알림 벨과 같은 소리 (앞부분의 이어폰 깨우기 톤 포함). 재생 길이(ms) 반환 */
    fun playWalkieChime(): Long = runCatching { playChime() }.getOrDefault(0L)

    private fun playChime(): Long {
        val style = prefs.chimeStyle
        val rate = 44100
        val buf: DoubleArray
        if (style == "off") {
            // 알림음 '끔'이라도 블루투스 이어폰 슬립을 깨우는 0.35초 극미세 톤을 먼저 흘려 TTS 첫 글자 잘림 방지
            val total = (0.35 * rate).toInt()
            buf = DoubleArray(total) { i -> Math.sin(2 * Math.PI * 200 * i / rate) * 0.002 }
        } else if (style == "xylophone") {
            val lead = 0.40
            val notes = listOf(523.25, 659.25, 783.99, 1046.50) // C5 E5 G5 C6
            val step = 0.16
            val ring = 0.75
            val total = ((lead + step * (notes.size - 1) + ring) * rate).toInt()
            buf = DoubleArray(total)
            for (i in 0 until (lead * rate).toInt()) buf[i] = Math.sin(2 * Math.PI * 200 * i / rate) * 0.002
            notes.forEachIndexed { k, f ->
                val start = ((lead + step * k) * rate).toInt()
                val n = (ring * rate).toInt()
                for (i in 0 until n) {
                    val t = i.toDouble() / rate
                    val env = minOf(1.0, t / 0.008) * Math.exp(-t * 5.0)
                    val v = Math.sin(2 * Math.PI * f * t) + 0.25 * Math.sin(4 * Math.PI * f * t) + 0.08 * Math.sin(6 * Math.PI * f * t)
                    if (start + i < total) buf[start + i] += v * env * (if (k == notes.size - 1) 0.30 else 0.24)
                }
            }
        } else {
            // luxury: 0.95초 호텔·라운지 3음 마림바/벨 화음 (G4 392Hz → D5 587.33Hz → A5 880Hz)
            val lead = 0.35
            val notes = listOf(392.00, 587.33, 880.00)
            val step = 0.13
            val ring = 0.34
            val total = ((lead + step * (notes.size - 1) + ring) * rate).toInt()
            buf = DoubleArray(total)
            // 블루투스 이어폰 깨우기용 극미세 저음 0.35초
            for (i in 0 until (lead * rate).toInt()) buf[i] = Math.sin(2 * Math.PI * 200 * i / rate) * 0.002
            notes.forEachIndexed { k, f ->
                val start = ((lead + step * k) * rate).toInt()
                val n = (ring * rate).toInt()
                val gain = when (k) {
                    0 -> 0.24
                    1 -> 0.27
                    else -> 0.31
                }
                for (i in 0 until n) {
                    val t = i.toDouble() / rate
                    val env = minOf(1.0, t / 0.012) * Math.exp(-t * 6.4)
                    val v = Math.sin(2 * Math.PI * f * t) +
                        0.16 * Math.sin(4 * Math.PI * f * t) +
                        0.05 * Math.sin(6 * Math.PI * f * t) +
                        0.06 * Math.sin(2 * Math.PI * (f * 1.003) * t)
                    if (start + i < total) buf[start + i] += v * env * gain
                }
            }
        }

        val pcm = ShortArray(buf.size) { (buf[it].coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort() }
        return runCatching {
            releaseChimeTrack()
            val track = AudioTrack.Builder()
                .setAudioAttributes(navAttrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            activeChimeTrack = track
            track.play()
            val ms = buf.size * 1000L / rate
            main.postDelayed({
                if (activeChimeTrack === track) {
                    activeChimeTrack = null
                    runCatching { track.release() }
                }
            }, ms + 500)
            ms
        }.getOrDefault(0L)
    }

    private fun afterSpeak() {
        main.post {
            main.removeCallbacks(speakWatchdog)
            releasePlayer()
            currentUtteranceId = null
            val cb = currentOnDone
            currentOnDone = null
            cb?.invoke()
            drainSpeak()
        }
    }

    // ---------------- 포스기 기다리기 (와이파이 우선 → LTE 자동 전환) ----------------

    private fun loop() {
        var since = -1L
        var fails = 0
        var backoffMs = 15_000L
        var lastOkAt = 0L
        while (running) {
            val prefix = wifiPrefix()
            var base: String? = null
            var viaLte = false
            if (prefix != null) {
                val host = prefs.host.takeIf { it.isNotEmpty() && it.startsWith("$prefix.") && aliveBase("http://$it:$PORT") } ?: find(prefix)
                if (host != null) {
                    prefs.host = host
                    base = "http://$host:$PORT"
                }
            }
            if (base == null && hasNetwork() && prefs.lteEnabled && prefs.extHost.isNotBlank() && prefs.extPort > 0) {
                val ext = "http://${prefs.extHost.trim()}:${prefs.extPort}"
                if (aliveBase(ext)) { base = ext; viaLte = true }
            }
            if (base == null) {
                prefs.activeBase = ""
                since = -1L
                set("포스기 대기 중 (와이파이·LTE)")
                sleep(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(120_000L)
                continue
            }
            if (lastOkAt > 0L && System.currentTimeMillis() - lastOkAt > 90_000L) since = -1L
            prefs.activeBase = base
            backoffMs = 15_000L
            val roleLabel = when {
                prefs.deviceMode == ModeSwitch.KDS -> "주방 화면 알림"
                prefs.isServerMode -> "서빙 알림"
                else -> "주방 알림"
            }
            set(if (viaLte) "$roleLabel 받는 중 (LTE)" else "$roleLabel 받는 중")
            try {
                val j = get("$base/api/announce?since=$since&dev=${URLEncoder.encode(prefs.deviceId, "UTF-8")}&role=${URLEncoder.encode(prefs.role, "UTF-8")}&model=${URLEncoder.encode(Build.MODEL, "UTF-8")}&mode=${URLEncoder.encode(prefs.deviceMode, "UTF-8")}", 35_000)
                if (j.has("rate")) {
                    val srvRate = j.optDouble("rate", -1.0).toFloat()
                    if (srvRate in 0.5f..2.0f && kotlin.math.abs(srvRate - prefs.rate) >= 0.05f) {
                        prefs.rate = srvRate
                    }
                }
                val seq = j.optLong("seq", since)
                val items = j.optJSONArray("items")
                if (since >= 0 && items != null) {
                    var hasRiceEvent = false
                    val matched = ArrayList<JSONObject>()
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        val kind = item.optString("kind", "")
                        if (kind == "rice") hasRiceEvent = true
                        if (shouldPlayItem(item)) matched.add(item)
                    }
                    if (hasRiceEvent) {
                        runCatching { RiceWidgetProvider.refreshAll(this) }
                    }
                    val playList = if (matched.size > 8) {
                        val isImp: (JSONObject) -> Boolean = { it ->
                            val t = it.optString("target", "all")
                            val k = it.optString("kind", "")
                            t.startsWith("dev:") || it.optBoolean("live", false) || t == "owner" || k == "tabletfail" || k == "ping"
                        }
                        val keepGeneral = matched.indices.filter { !isImp(matched[it]) }.takeLast(3).toSet()
                        val filtered = matched.indices.filter { isImp(matched[it]) || it in keepGeneral }.map { matched[it] }
                        sendLog("밀린 방송 ${matched.size}건 중 중요+${keepGeneral.size}건만 재생")
                        filtered
                    } else matched
                    for (item in playList) {
                        val target = item.optString("target", "all")
                        val kind = item.optString("kind", "")
                        // "찾기" 방송: 번호가 맞는 폰 하나만 소리 낸다
                        if (target.startsWith("dev:")) {
                            if (target == "dev:" + prefs.deviceId) speak("이 폰입니다", urgent = true)
                            continue
                        }
                        val baseTxt = item.optString("text", "")
                        val audioId = item.optString("audioId", "").trim()
                        // KDS 모드 기기(주방 화면)에서는 워키토키 생음성은 재생하지 않음 (그 밖의 방송은 직원과 똑같이 받음)
                        if (audioId.isNotEmpty() && prefs.deviceMode == ModeSwitch.KDS) continue
                        if (audioId.isNotEmpty()) {
                            if (isSelfAudioId(audioId)) {
                                continue
                            }
                            if (item.optBoolean("live", false)) {
                                playWalkieLive(audioId, baseTxt)
                                sendLog("워키토키 온에어 수신: $baseTxt ($audioId)")
                            } else {
                                playWalkieAudio(audioId, baseTxt)
                                sendLog("워키토키 재생: $baseTxt ($audioId)")
                            }
                            continue
                        }
                        if (baseTxt.trim() == lastSelfBroadcastText &&
                            System.currentTimeMillis() - lastSelfBroadcastAt < 12_000L
                        ) {
                            continue
                        }
                        val fullTxt = item.optString("textWithMenu", "").trim()
                        val txt = if (prefs.announceMenu && fullTxt.isNotEmpty()) fullTxt else baseTxt
                        val isUrgent = target == "owner" || kind == "tabletfail" || kind == "ping"
                        speak(txt, urgent = isUrgent)
                        sendLog("방송 읽음: $txt")
                    }
                }
                since = seq
                fails = 0
                lastOkAt = System.currentTimeMillis()
            } catch (e: Exception) {
                fails++
                if (fails == 3) sendLog("연결 끊김 (${e.message ?: "오류"})")
                if (fails >= 3) {
                    if (!viaLte) prefs.host = ""
                    prefs.activeBase = ""
                    since = -1L
                    fails = 0
                }
                sleep(5_000)
            }
        }
    }

    private fun hasNetwork(): Boolean {
        val n = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(n) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 지금 와이파이에 붙어 있으면 그 주소 앞 3자리 (예: 192.168.0) */
    private fun wifiPrefix(): String? {
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        return cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress?.substringBeforeLast('.')
    }

    private fun find(prefix: String): String? {
        set("포스기 찾는 중…")
        val found = AtomicReference<String?>(null)
        val pool = Executors.newFixedThreadPool(32)
        (1..254).forEach { i -> pool.execute { if (found.get() == null && aliveBase("http://$prefix.$i:$PORT")) found.compareAndSet(null, "$prefix.$i") } }
        pool.shutdown()
        pool.awaitTermination(15, TimeUnit.SECONDS)
        pool.shutdownNow()
        return found.get()
    }

    private fun shouldPlayItem(item: JSONObject): Boolean {
        val target = item.optString("target", "all")
        val kind = item.optString("kind", "")
        if (target.startsWith("dev:")) return target == "dev:" + prefs.deviceId
        if (prefs.deviceMode == ModeSwitch.KDS) {
            return target == "all" || target == "phones" ||
                (prefs.role == Prefs.ROLE_OWNER && target == "owner")
        }
        return when (prefs.role) {
            Prefs.ROLE_SERVER -> target == "server" || kind == "tabletfail" ||
                (target == "all" && (kind == "cast" || item.optString("audioId", "").isNotEmpty()))
            // 사장님 모드: 주방·직원 방송 + 서버(홀) 방송("n번 테이블 음식 나왔습니다" 등)도 함께 들음
            Prefs.ROLE_OWNER -> target == "owner" ||
                ((target == "all" || target == "phones" || target == "server") && prefs.ownerHears(kind))
            else -> target == "all" || target == "phones"
        }
    }

    private fun aliveBase(base: String) = runCatching {
        val j = get("$base/api/announce?since=-1&probe=1", 1500)
        j.has("seq") && j.has("items")
    }.getOrDefault(false)

    private fun get(url: String, readMs: Int): JSONObject = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 800; readTimeout = readMs
        try { JSONObject(inputStream.bufferedReader().readText()) } finally { disconnect() }
    }

    // ---------------- 알림창 ----------------

    private fun set(s: String) {
        if (s == status) return
        status = s
        sendLog("상태: $s")
        getSystemService(NotificationManager::class.java).notify(1, notification(s))
    }

    private fun sendLog(text: String) {
        val b = baseUrl(prefs).ifEmpty { return }
        thread(isDaemon = true) {
            runCatching {
                val q = URLEncoder.encode(text, "UTF-8")
                (URL("$b/api/log?app=staff&msg=$q").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"; connectTimeout = 1000; readTimeout = 1500
                    responseCode; disconnect()
                }
            }
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, LauncherActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("초당예반")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }
}

/** 설정 (이 폰 안에만 저장) */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("staff", Context.MODE_PRIVATE)
    companion object {
        const val ROLE_STAFF = "staff"
        const val ROLE_SERVER = "server"
        const val ROLE_OWNER = "owner"
    }
    var on: Boolean get() = p.getBoolean("on", true); set(v) = p.edit().putBoolean("on", v).apply()
    var host: String get() = p.getString("host", "") ?: ""; set(v) = p.edit().putString("host", v).apply()
    var extHost: String get() = p.getString("extHost", "taekchonee.iptime.org") ?: "taekchonee.iptime.org"; set(v) = p.edit().putString("extHost", v.trim()).apply()
    var extPort: Int get() = p.getInt("extPort", 0); set(v) = p.edit().putInt("extPort", v).apply()
    /** 3단 사용 모드: staff(직원/주방) · server(서버/홀) · owner(사장님) */
    var role: String
        get() {
            val saved = p.getString("role", null)
            return when (saved) {
                ROLE_STAFF, ROLE_SERVER, ROLE_OWNER -> saved
                else -> if (p.getBoolean("ownerMode", false)) ROLE_OWNER else ROLE_STAFF
            }
        }
        set(v) {
            val normalized = when (v) {
                ROLE_SERVER, ROLE_OWNER -> v
                else -> ROLE_STAFF
            }
            p.edit()
                .putString("role", normalized)
                .putBoolean("ownerMode", normalized == ROLE_OWNER)
                .apply()
        }
    var ownerMode: Boolean
        get() = role == ROLE_OWNER
        set(v) {
            role = if (v) ROLE_OWNER else if (role == ROLE_SERVER) ROLE_SERVER else ROLE_STAFF
        }
    val isServerMode: Boolean get() = role == ROLE_SERVER

    /** 이 폰의 고유 번호 (처음 한 번 만들어 저장). 포스기가 이름을 이 번호로 기억한다 */
    val deviceId: String get() {
        var v = p.getString("deviceId", "") ?: ""
        if (v.isEmpty()) { v = java.util.UUID.randomUUID().toString().replace("-", "").take(16); p.edit().putString("deviceId", v).apply() }
        return v
    }
    /** 기기별 개인 설정: 신규주문 메뉴 축약 읽기 (다른 기기에 영향 없음) */
    val hasAnnounceMenuPref: Boolean get() = p.contains("announceMenu")
    var announceMenu: Boolean get() = p.getBoolean("announceMenu", false); set(v) = p.edit().putBoolean("announceMenu", v).apply()
    /** 직원/사장 모드에서 TWS 이어폰 음성 명령(조리완료 등) 사용 여부 (태블릿은 기본 OFF) */
    var voiceCmdEnabled: Boolean get() = p.getBoolean("voiceCmdEnabled", false); set(v) = p.edit().putBoolean("voiceCmdEnabled", v).apply()
    /** 현재 기기에서 TWS 이어폰 음성 명령(MediaSession)을 켜야 하는지 (직원·서빙·사장님 전용 앱 모드에서만 활성) */
    val isVoiceCmdActive: Boolean get() = deviceMode == ModeSwitch.STAFF && (isServerMode || voiceCmdEnabled)
    /** 이어폰 버튼 설정 (이 기기에만 저장). "" = 기본값, 아니면 "P:2" 처럼 버튼종류:누른 횟수 (P=재생/정지, N=다음곡, V=이전곡) */
    var btnOrder: String get() = p.getString("btnOrder", "") ?: ""; set(v) = p.edit().putString("btnOrder", v).apply()
    var btnWalkie: String get() = p.getString("btnWalkie", "") ?: ""; set(v) = p.edit().putString("btnWalkie", v).apply()
    var activeBase: String get() = p.getString("activeBase", "") ?: ""; set(v) = p.edit().putString("activeBase", v).apply()
    var engine: String get() = p.getString("engine", "") ?: ""; set(v) = p.edit().putString("engine", v).apply()
    var voice: String get() = p.getString("voice", "") ?: ""; set(v) = p.edit().putString("voice", v).apply()
    var rate: Float get() = p.getFloat("rate", 1.2f).coerceIn(0.5f, 2.0f); set(v) = p.edit().putFloat("rate", v.coerceIn(0.5f, 2.0f)).apply()
    /** 설정 화면에서 '확인 완료'를 한 번 눌렀는지 */
    var setupDone: Boolean get() = p.getBoolean("setupDone", false); set(v) = p.edit().putBoolean("setupDone", v).apply()
    /** 음성 모드: "auto" (고급 AI 여성 음성 자동 + 폴백) / "device" (폰 기본 음성만) */
    /** 목소리는 F4 하나로 고정(선택 기능 없음). AI 음성이 안 되면 포스기 구글 음성 → 폰 기본 음성 순으로 자동 대체 */
    val ttsMode: String get() = "auto"
    /** 고급 AI 보이스 프리셋: "F3" / "F1" / "F4" / "F5" */
    val ttsVoicePreset: String get() = "F4"
    /** 사장님 모드에서 듣고 싶은 방송 종류 (기본 전부). 키: order·rice·ready·auto·tabletfail·cast */
    var ownerKinds: Set<String>
        get() = p.getStringSet("ownerKinds", null)?.toSet() ?: KIND_ALL.keys
        set(v) = p.edit().putStringSet("ownerKinds", v).apply()
    /** 사장님 모드에서 이 종류의 방송을 들을지 (종류 표시가 없는 방송은 항상 들음) */
    fun ownerHears(kind: String): Boolean = kind.isEmpty() || kind !in KIND_ALL || kind in ownerKinds
    /** LTE(외부 주소) 접속은 사장님 모드에서만 */
    val lteEnabled: Boolean get() = role == ROLE_OWNER
    /** 이 기기의 용도: "staff"(직원 앱) / "kds"(주방 화면) / "menu"(손님 메뉴판) */
    var deviceMode: String get() = p.getString("deviceMode", "staff") ?: "staff"; set(v) = p.edit().putString("deviceMode", v).apply()
    /** 알림음 스타일: "luxury" (고급 벨) / "xylophone" (기존 실로폰) / "off" (끔) */
    var chimeStyle: String get() = p.getString("chimeStyle", "luxury") ?: "luxury"; set(v) = p.edit().putString("chimeStyle", v).apply()
}

/** 사장님 모드에서 고를 수 있는 방송 종류 (키 → 화면 이름·설명) */
val KIND_ALL: LinkedHashMap<String, Pair<String, String>> = linkedMapOf(
    "order" to ("주문 알림" to "신규·추가·취소·이동·메뉴 변경, 제육 총 n개"),
    "rice" to ("밥·국 알림" to "밥 지으세요 등"),
    "ready" to ("음식 나왔습니다" to "조리완료 후 홀 호출"),
    "auto" to ("포스 자동입력 결과" to "\"3번 주문 완료\", \"자동 주문 실패\""),
    "tabletfail" to ("태블릿주문확인오류" to "태블릿메뉴판 주문 동기화 실패"),
    "cast" to ("직원 방송·워키토키" to "직접 방송, 음성 메모"),
)

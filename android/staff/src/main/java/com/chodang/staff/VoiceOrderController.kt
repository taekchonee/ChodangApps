package com.chodang.staff

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * TWS 이어폰 음성 컨트롤러 (1번 클릭 = 주문/조리완료 · 길게 누르기 = 주방↔홀 워키토키).
 *
 * Baseus 제스처 권장 설정:
 * - 클릭(1번 클릭) → 재생/일시정지 : 음성 주문(서버) / 음성 조리완료(주방) → 복창 후 5초 뒤 자동 발송
 * - 탭하고 길게 누르기 → 다음 곡(또는 이전 곡) : 워키토키 ("주방에 전할 말을 말씀하세요" / "홀에 전할 말을 말씀하세요") → 즉시 전달
 * - 진행 중(안내·듣는 중·복창·5초 대기) 어떤 버튼이든 1회 다시 누르면 즉시 취소
 */
class VoiceOrderController(
    private val ctx: Context,
    private val prefs: Prefs,
    private val speakFn: (String, (() -> Unit)?) -> Unit,
    private val stopSpeakFn: () -> Unit,
    private val logFn: (String) -> Unit,
    private val onSelfBroadcastSent: (String) -> Unit = {},
    private val onSelfAudioIdSent: (String) -> Unit = {},
    private val onStateChanged: (StateInfo) -> Unit = {},
    private val setVoiceBusyFn: (Boolean) -> Unit = {},
    private val setMicFocusHeldFn: (Boolean) -> Unit = {},
    private val ensureMicFgsFn: () -> Boolean = { true }
) {
    companion object {
        private const val AUTO_SEND_DELAY_MS = 1_500L
        private const val CHECKOUT_AUTO_SEND_DELAY_MS = 800L
        private const val WALKIE_SAMPLE_RATE = 16_000
        private const val WALKIE_CHUNK_SAMPLES = 640 // 40ms @ 16kHz
        private const val WALKIE_NO_SPEECH_TIMEOUT_MS = 7_000L
        private const val WALKIE_END_SILENCE_MS = 2_200L
        private const val WALKIE_MIN_SPEECH_BEFORE_END_MS = 700L
        private const val WALKIE_INIT_DROP_CHUNKS = 3 // 시작 직후 120ms(SCO 팝/알림음 잔향) 폐기
        private const val WALKIE_STOP_DEBOUNCE_MS = 700L // 녹음 시작 직후 버튼 바운스 오종료 방지
        private const val WALKIE_LIVE_CHUNK_SAMPLES = 2_560 // 온에어 조각 = 0.16초 @16kHz
        private const val BT_SCO_WAIT_TIMEOUT_MS = 2_000L
        private const val BT_SCO_SETTLE_MS = 200L
        private const val ORDER_SILENCE_COMMIT_MS = 5_000L      // 무음 확정 대기(5초)
        private const val ORDER_INITIAL_WAIT_MS = 5_000L        // 첫 발화 시작 전 최소 대기(5초)
        private const val ORDER_CONTINUE_MIN_WAIT_MS = 2_000L   // 엔진 조기 종료 시 최소 이어듣기 여유(2초)
        private const val ORDER_LISTEN_MAX_MS = 45_000L         // 다중 메뉴 낭독 전체 상한(45초)
        private const val ORDER_MAX_SEGMENTS = 10               // 이어듣기 최대 구간 수
    }

    enum class State { IDLE, PROMPTING, LISTENING, CONFIRMING, SENDING }
    private enum class ListenMode { ORDER_OR_COOK, WALKIE }

    data class StateInfo(
        val state: State,
        val statusText: String,
        val pendingSummary: String = ""
    )

    private sealed class PendingAction {
        data class Order(val order: VoiceOrderParser.ParsedOrder) : PendingAction()
        data class Cook(val cook: VoiceOrderParser.ParsedCook) : PendingAction()
        data class Checkout(val checkout: VoiceOrderParser.ParsedCheckout) : PendingAction()
    }

    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var mediaSession: MediaSession? = null
    private var recognizer: SpeechRecognizer? = null

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var lastInfo: StateInfo = StateInfo(State.IDLE, "대기 중 · 1번 클릭: 주문/완료 · 길게 누르기: 워키토키")
        private set

    private var listenMode: ListenMode = ListenMode.ORDER_OR_COOK
    private var pendingAction: PendingAction? = null
    private var sessionToken = 0
    private var scoActive = false
    private var audioModeChanged = false
    private var btDeviceLabel = ""
    private var commFocusRequest: AudioFocusRequest? = null
    private var legacyCommFocusHeld = false
    private var scoReceiver: BroadcastReceiver? = null
    private var lastScoStoppedAt = 0L
    private var lastSilentPulseAt = 0L
    private var lastKeyDownAt = 0L
    private var lastKeyGroup = ""
    @Volatile private var walkieRecording = false
    @Volatile private var walkieRecordingStartedAt = 0L
    @Volatile private var orderListening = false
    @Volatile private var orderListenStartedAt = 0L
    @Volatile private var orderFinalizing = false
    private val orderSegments = mutableListOf<List<String>>()
    private var orderActivePartial = ""
    private var orderActiveToken = 0
    private var orderActiveBtUsed = false
    private var orderSilenceCommitRunnable: Runnable? = null
    private var orderRestartRunnable: Runnable? = null
    @Volatile private var activeAudioRecord: AudioRecord? = null
    @Volatile private var activeLiveSender: LiveSender? = null

    private val walkieWatchdog = Runnable {
        if (walkieRecording) {
            logFn("워키토키 녹음 안전 타임아웃(2분 넘김) → 녹음 종료")
            walkieRecording = false
            activeAudioRecord?.let { runCatching { it.stop() } }
            stopBluetoothMic()
        }
    }

    private val autoConfirmRunnable = Runnable {
        if (state == State.CONFIRMING && pendingAction != null) {
            confirmPending()
        }
    }

    private val listenTimeout = Runnable {
        if (state == State.LISTENING) {
            if (listenMode == ListenMode.ORDER_OR_COOK &&
                !orderFinalizing &&
                sessionToken == orderActiveToken &&
                (orderSegments.isNotEmpty() || orderActivePartial.isNotBlank())
            ) {
                val merged = collectCurrentOrderCandidates()
                finalizeOrderSession(orderActiveToken, orderActiveBtUsed, merged)
            } else {
                cleanupRecognition()
                setState(State.IDLE, "음성 입력 시간이 초과되었습니다")
                sayAfterBtRelease("음성이 들리지 않아 취소했습니다.")
            }
        }
    }

    private fun say(text: String, onDone: (() -> Unit)? = null) = speakFn(text, onDone)

    fun hasMicPermission(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 서버 모드이거나, 주방/사장 모드에서 '이어폰 음성 명령'을 켠 경우에만 MediaSession 활성화 */
    fun syncActivation() {
        main.post {
            if (prefs.on && prefs.isVoiceCmdActive) {
                if (mediaSession == null) activateMediaSession()
                else if (state == State.IDLE) reclaimMediaSession()
            } else {
                deactivateMediaSession()
            }
        }
    }

    private fun reclaimMediaSession() {
        val s = mediaSession ?: return
        val now = System.currentTimeMillis()
        if (now - lastSilentPulseAt < 10_000L) return
        lastSilentPulseAt = now
        runCatching {
            val pb = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                .build()
            s.setPlaybackState(pb)
            s.isActive = true
        }
        playSilentPulse()
    }

    fun destroy() {
        main.post {
            cancelInternal(silent = true)
            deactivateMediaSession()
        }
    }

    /** 1번 클릭(재생/일시정지): 대기→음성 주문/완료 시작 / 진행 중→즉시 취소 */
    fun onOrderAction() {
        main.post {
            if (state == State.LISTENING && listenMode == ListenMode.ORDER_OR_COOK) {
                if (!orderListening) return@post
                if (System.currentTimeMillis() - orderListenStartedAt < WALKIE_STOP_DEBOUNCE_MS) return@post
            }
            when (state) {
                State.IDLE -> startListening(ListenMode.ORDER_OR_COOK)
                State.PROMPTING, State.LISTENING, State.CONFIRMING, State.SENDING -> cancelInternal(silent = false)
            }
        }
    }

    /** 길게 누르기(다음 곡/이전 곡): 대기→워키토키 안내 후 음성 수신 / 진행 중→즉시 취소 */
    fun onWalkieAction() {
        main.post {
            // 말하는 중에 한 번 더 누르면 발화 종료 (BT 연결 중이나 시작 0.7초 이내 바운스는 무시)
            if (state == State.LISTENING && listenMode == ListenMode.WALKIE) {
                if (!walkieRecording) return@post
                if (System.currentTimeMillis() - walkieRecordingStartedAt < WALKIE_STOP_DEBOUNCE_MS) return@post
                walkieRecording = false
                return@post
            }
            when (state) {
                State.IDLE -> startWalkie()
                State.PROMPTING, State.LISTENING, State.CONFIRMING, State.SENDING -> cancelInternal(silent = false)
            }
        }
    }

    /** UI 상단 배너 '취소' 버튼에서 현재 진행 중인 음성 명령/워키토키를 즉시 취소 */
    fun cancelCurrent() {
        main.post {
            if (state != State.IDLE) cancelInternal(silent = false)
        }
    }

    /** 기존 호출부 호환 별칭 */
    fun onSingleAction() = onOrderAction()
    fun onNextAction() = onOrderAction()
    fun onPrevAction() = onWalkieAction()

    private fun setState(next: State, text: String, summary: String = "") {
        val prev = state
        state = next
        val info = StateInfo(next, text, summary)
        lastInfo = info
        onStateChanged(info)
        if (next == State.IDLE) {
            setMicFocusHeldFn(false)
            val elapsed = System.currentTimeMillis() - lastScoStoppedAt
            val busyReleaseDelay = if (lastScoStoppedAt > 0L && elapsed < 600L) (600L - elapsed) + 120L else 0L
            if (busyReleaseDelay > 0L) {
                main.postDelayed({ if (state == State.IDLE) setVoiceBusyFn(false) }, busyReleaseDelay)
            } else {
                setVoiceBusyFn(false)
            }
            if (prev != State.IDLE && prefs.on && prefs.isVoiceCmdActive) reclaimMediaSession()
        } else {
            setVoiceBusyFn(true)
        }
    }

    private fun activateMediaSession() {
        if (mediaSession != null) return
        val session = MediaSession(ctx, "ChodangServerVoice").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ke = if (Build.VERSION.SDK_INT >= 33) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    } ?: return super.onMediaButtonEvent(mediaButtonIntent)
                    if (ke.action != KeyEvent.ACTION_DOWN || ke.repeatCount > 0) return true
                    return handleMediaKey(ke.keyCode)
                }

                override fun onPlay() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                }

                override fun onPause() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                }

                override fun onStop() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
                }

                override fun onSkipToNext() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                }

                override fun onSkipToPrevious() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                }
            }, main)

            val pb = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                .build()
            setPlaybackState(pb)
            isActive = true
        }
        mediaSession = session
        playSilentPulse()
        logFn("음성명령 MediaSession 활성화 (${prefs.role} · 1클릭=주문 · 길게=워키토키)")
        setState(State.IDLE, "대기 중 · 1번 클릭: 주문/완료 · 길게 누르기: 워키토키")
    }

    private fun deactivateMediaSession() {
        val s = mediaSession ?: return
        runCatching {
            s.isActive = false
            s.release()
        }
        mediaSession = null
        cancelInternal(silent = true)
    }

    // ---- 이어폰 버튼: 종류(P/N/V) + 누른 횟수로 구분. 기능별 버튼은 기기마다 prefs 에 저장(btnOrder/btnWalkie) ----
    private fun keyGroup(keyCode: Int): String? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_HEADSETHOOK -> "P"
        KeyEvent.KEYCODE_MEDIA_NEXT -> "N"
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "V"
        else -> null
    }

    private fun parseBind(b: String): Pair<String, Int>? {
        val p = b.split(":")
        if (p.size != 2 || p[0] !in listOf("P", "N", "V")) return null
        return p[0] to (p[1].toIntOrNull() ?: return null).coerceIn(1, 3)
    }

    private fun orderBinds(): List<Pair<String, Int>> = listOfNotNull(parseBind(prefs.btnOrder)).ifEmpty { listOf("P" to 1) }
    private fun walkieBinds(): List<Pair<String, Int>> = listOfNotNull(parseBind(prefs.btnWalkie)).ifEmpty { listOf("N" to 1, "V" to 1) }

    private var pendKey = ""
    private var pendCount = 0
    private val flushKey = Runnable { flushPending() }

    private fun flushPending() {
        val g = pendKey; val c = pendCount
        pendKey = ""; pendCount = 0
        if (g.isEmpty()) return
        if ((g to c) in orderBinds()) onOrderAction()
        else if ((g to c) in walkieBinds()) onWalkieAction()
        else if (c > 1) {
            if ((g to 1) in orderBinds()) onOrderAction()
            else if ((g to 1) in walkieBinds()) onWalkieAction()
        }
    }

    // ---- 버튼 학습: 사용자가 이어폰 버튼을 누르면 종류와 누른 횟수를 알려 줌 ----
    private var learnCb: ((String) -> Unit)? = null
    private var learnGroup = ""
    private var learnCount = 0
    private var learnStartedSession = false
    private val learnFinish = Runnable {
        val cb = learnCb ?: return@Runnable
        val res = if (learnGroup.isEmpty()) "" else "$learnGroup:${learnCount.coerceAtMost(3)}"
        stopLearn()
        cb(res)
    }

    /** 학습 시작. 결과는 main 스레드에서 "P:2" 형태(또는 아무 버튼도 안 눌리면 ""). 15초 안에 안 누르면 "" */
    fun startLearn(cb: (String) -> Unit) {
        main.post {
            stopLearn()
            if (mediaSession == null) { activateMediaSession(); learnStartedSession = true }
            learnCb = cb
            learnGroup = ""; learnCount = 0
            main.postDelayed(learnFinish, 15_000L)
        }
    }

    fun stopLearn() {
        main.removeCallbacks(learnFinish)
        learnCb = null
        learnGroup = ""; learnCount = 0
        if (learnStartedSession) {
            learnStartedSession = false
            if (!(prefs.on && prefs.isVoiceCmdActive)) deactivateMediaSession()
        }
    }

    private fun handleMediaKey(keyCode: Int): Boolean {
        val g = keyGroup(keyCode) ?: return false
        if (learnCb != null) {
            if (learnGroup.isEmpty() || learnGroup == g) {
                learnGroup = g; learnCount++
                main.removeCallbacks(learnFinish)
                main.postDelayed(learnFinish, 1_200L)   // 마지막 누름 뒤 1.2초 조용하면 끝
            }
            return true
        }
        if (!prefs.isVoiceCmdActive) return false
        val nowMs = System.currentTimeMillis()
        if (g == lastKeyGroup && nowMs - lastKeyDownAt < 90L) return true
        lastKeyGroup = g
        lastKeyDownAt = nowMs
        val maxCount = (orderBinds() + walkieBinds()).filter { it.first == g }.maxOfOrNull { it.second } ?: return false
        if (pendKey.isNotEmpty() && pendKey != g) { main.removeCallbacks(flushKey); flushPending() }
        pendKey = g; pendCount++
        main.removeCallbacks(flushKey)
        if (pendCount >= maxCount) flushPending() else main.postDelayed(flushKey, 450L)
        return true
    }

    private fun checkPrerequisites(requireSpeechRecognizer: Boolean = true): Boolean {
        if (!hasMicPermission()) {
            setState(State.IDLE, "마이크 권한이 필요합니다 (설정에서 허용)")
            say("마이크 권한이 필요합니다. 앱 설정에서 허용해 주세요.")
            return false
        }
        if (requireSpeechRecognizer && !SpeechRecognizer.isRecognitionAvailable(ctx)) {
            setState(State.IDLE, "이 기기에서 음성 인식을 사용할 수 없습니다")
            say("이 기기에서 음성 인식을 사용할 수 없습니다.")
            return false
        }
        if (AlertService.baseUrl(prefs).isEmpty()) {
            setState(State.IDLE, "포스기 연결이 끊겨 있습니다")
            say("포스기 연결을 먼저 확인해 주세요.")
            return false
        }
        return true
    }

    /** 워키토키: 안내 멘트 재생 → 끝나면 TTS/STT 없이 생음성 WAV 녹음 후 상대방에게 즉시 전달 */
    private fun startWalkie() {
        if (!checkPrerequisites(requireSpeechRecognizer = false)) return
        stopSpeakFn()
        main.removeCallbacks(autoConfirmRunnable)
        main.removeCallbacks(listenTimeout)
        pendingAction = null
        listenMode = ListenMode.WALKIE
        val token = ++sessionToken

        // 안내 멘트("…에 전할 말을 말씀하세요") 없이 바로 녹음 시작 (사장님 요청). 시작음은 녹음 단계에서 나온다
        startWalkieRecording(token)
    }

    private fun startWalkieRecording(token: Int) {
        if (!checkPrerequisites(requireSpeechRecognizer = false)) return
        stopSpeakFn()
        main.removeCallbacks(autoConfirmRunnable)
        main.removeCallbacks(listenTimeout)
        pendingAction = null
        listenMode = ListenMode.WALKIE

        ensureMicFgsFn()
        setMicFocusHeldFn(true)
        setState(State.LISTENING, "워키토키 마이크 연결 중…")
        val btUsed = startBluetoothMic()
        val t0 = System.currentTimeMillis()
        val startChimeAndRecord = {
            if (state == State.LISTENING && sessionToken == token) {
                // AlertService.setMicFocusHeld(true)의 main.post 이후 통신 포커스를 확보해 SCO 채널로 띠링 보장
                if (btUsed) requestCommAudioFocus()
                playWalkieTone(start = true, useCommStream = btUsed) {
                    main.postDelayed({
                        if (state != State.LISTENING || sessionToken != token) return@postDelayed
                        val dest = when (prefs.role) {
                            Prefs.ROLE_STAFF -> "홀"
                            Prefs.ROLE_OWNER -> "전체"
                            else -> "주방"
                        }
                        setState(State.LISTENING, "워키토키 녹음 중… ($dest 생음성 전달 · 말 끝나면 자동 전송)")
                        walkieRecording = true
                        walkieRecordingStartedAt = System.currentTimeMillis()
                        main.removeCallbacks(walkieWatchdog)
                        thread(name = "walkie-rec", isDaemon = true) {
                            recordWalkieAudio(token, btUsed)
                        }
                    }, 180L)
                }
            }
        }
        if (btUsed) {
            waitBtReadyThen(token, t0, startChimeAndRecord)
        } else {
            main.postDelayed({
                if (state == State.LISTENING && sessionToken == token) startChimeAndRecord()
            }, 120L)
        }
    }

    /** 블루투스 마이크(SCO)가 실제로 연결될 때까지 기다린 뒤 안정화 버퍼(200ms)를 두고 action 실행 */
    private fun waitBtReadyThen(token: Int, startAt: Long, action: () -> Unit, tag: String = "워키토키") {
        if (Build.VERSION.SDK_INT >= 31) {
            val dev = am.communicationDevice
            val ready = dev != null &&
                (dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            val elapsed = System.currentTimeMillis() - startAt
            if (ready || elapsed >= BT_SCO_WAIT_TIMEOUT_MS) {
                if (!ready) logFn("$tag BT 연결 대기 초과(${elapsed}ms, $btDeviceLabel) → 진행")
                else logFn("$tag BT 연결됨(${elapsed}ms, $btDeviceLabel)")
                main.postDelayed({
                    if (state == State.LISTENING && sessionToken == token) action()
                }, if (ready) BT_SCO_SETTLE_MS else 0L)
                return
            }
            main.postDelayed({
                if (state == State.LISTENING && sessionToken == token) waitBtReadyThen(token, startAt, action, tag)
            }, 50L)
            return
        }

        // API < 31: 브로드캐스트 이벤트로 SCO_AUDIO_STATE_CONNECTED 즉시 감지 (+ 2초 안전 타임아웃)
        var fired = false
        lateinit var timeoutTask: Runnable
        val complete = { connected: Boolean ->
            if (!fired) {
                fired = true
                main.removeCallbacks(timeoutTask)
                unregisterScoReceiver()
                val elapsed = System.currentTimeMillis() - startAt
                logFn(
                    if (connected) "$tag BT SCO 연결됨(${elapsed}ms)"
                    else "$tag BT SCO 대기 초과(${elapsed}ms) → 진행"
                )
                main.postDelayed({
                    if (state == State.LISTENING && sessionToken == token) action()
                }, if (connected) BT_SCO_SETTLE_MS else 0L)
            }
        }
        timeoutTask = Runnable { complete(false) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
                val st = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
                if (st == AudioManager.SCO_AUDIO_STATE_CONNECTED) complete(true)
            }
        }
        unregisterScoReceiver()
        scoReceiver = receiver
        runCatching { ctx.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)) }
        @Suppress("DEPRECATION")
        val alreadyOn = am.isBluetoothScoOn
        if (alreadyOn) {
            main.postDelayed({ complete(true) }, 150L)
        } else {
            main.postDelayed(timeoutTask, BT_SCO_WAIT_TIMEOUT_MS)
        }
    }

    private fun unregisterScoReceiver() {
        val r = scoReceiver ?: return
        scoReceiver = null
        runCatching { ctx.unregisterReceiver(r) }
    }

    private fun startListening(mode: ListenMode, preserveToken: Int? = null) {
        if (!checkPrerequisites(requireSpeechRecognizer = true)) return
        stopSpeakFn()
        main.removeCallbacks(autoConfirmRunnable)
        main.removeCallbacks(listenTimeout)
        pendingAction = null
        listenMode = mode
        orderListening = false
        orderFinalizing = false
        orderSegments.clear()
        orderActivePartial = ""
        val token = preserveToken ?: ++sessionToken

        ensureMicFgsFn()
        setMicFocusHeldFn(true)
        setState(State.LISTENING, "음성명령 마이크 연결 중…")

        val btUsed = startBluetoothMic()
        val t0 = System.currentTimeMillis()
        main.postDelayed(listenTimeout, 48_000L)

        val startChimeAndRecognize = {
            if (state == State.LISTENING && sessionToken == token) {
                // AlertService.setMicFocusHeld(true)의 main.post 이후 통신 포커스를 재확보해 SCO 채널로 3단 벨 보장
                if (btUsed) requestCommAudioFocus()
                playWalkieTone(start = true, useCommStream = btUsed) {
                    main.postDelayed({
                        if (state != State.LISTENING || sessionToken != token) return@postDelayed
                        orderListening = true
                        orderListenStartedAt = System.currentTimeMillis()
                        main.removeCallbacks(listenTimeout)
                        main.postDelayed(listenTimeout, ORDER_LISTEN_MAX_MS)
                        beginSpeechRecognizer(mode, token, btUsed)
                    }, 180L)
                }
            }
        }
        if (btUsed) {
            waitBtReadyThen(token, t0, startChimeAndRecognize, tag = "음성명령")
        } else {
            main.postDelayed({
                if (state == State.LISTENING && sessionToken == token) startChimeAndRecognize()
            }, 120L)
        }
    }

    private fun beginSpeechRecognizer(mode: ListenMode, token: Int, btUsed: Boolean) {
        runCatching { recognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = sr
        orderActiveToken = token
        orderActiveBtUsed = btUsed
        orderFinalizing = false
        orderSegments.clear()
        orderActivePartial = ""

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // 안드로이드 13 이상: 우리 가게 메뉴 이름·테이블 번호를 미리 알려 줘서 "초당"이 "초등"으로 들리는 일을 줄임
            if (Build.VERSION.SDK_INT >= 33) {
                putStringArrayListExtra("android.speech.extra.BIASING_STRINGS", ArrayList(VoiceOrderParser.biasPhrases()))
            }
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4_500L)
        }

        val initialListenStartedAt = System.currentTimeMillis()
        var segmentCount = 0
        var sawPartialInSegment = false
        var lastPartialChangeAt = 0L
        var silenceCommitDeadlineAt = 0L
        var errorRestartCount = 0
        var finalized = false

        fun cancelOrderTimers() {
            orderSilenceCommitRunnable?.let { main.removeCallbacks(it) }
            orderSilenceCommitRunnable = null
            orderRestartRunnable?.let { main.removeCallbacks(it) }
            orderRestartRunnable = null
        }

        fun commitNow() {
            if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
            finalized = true
            cancelOrderTimers()
            val merged = collectCurrentOrderCandidates()
            finalizeOrderSession(token, btUsed, merged)
        }

        fun restartListeningOnly(delayMs: Long) {
            orderRestartRunnable?.let { main.removeCallbacks(it) }
            val restartTask = Runnable {
                orderRestartRunnable = null
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return@Runnable
                sawPartialInSegment = false
                orderActivePartial = ""
                runCatching { sr.startListening(intent) }.onFailure {
                    if (orderSegments.isNotEmpty() || orderActivePartial.isNotBlank()) {
                        commitNow()
                    } else {
                        finalized = true
                        cancelOrderTimers()
                        cleanupRecognition()
                        setState(State.IDLE, "음성 인식을 시작하지 못했습니다")
                        sayAfterBtRelease("음성 인식을 시작하지 못했습니다.")
                    }
                }
            }
            orderRestartRunnable = restartTask
            main.postDelayed(restartTask, delayMs)
        }

        fun scheduleContinue(waitMs: Long, restartDelayMs: Long = 80L) {
            cancelOrderTimers()
            silenceCommitDeadlineAt = System.currentTimeMillis() + waitMs
            val commitTask = Runnable { commitNow() }
            orderSilenceCommitRunnable = commitTask
            main.postDelayed(commitTask, waitMs)
            restartListeningOnly(restartDelayMs)
        }

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
                val hint = when {
                    orderSegments.isNotEmpty() ->
                        "듣는 중… 「${orderSegments.joinToString(" ") { it.first() }}」 (이어서 말씀 · 5초 무음 시 확정)"
                    mode == ListenMode.WALKIE && prefs.role == Prefs.ROLE_STAFF ->
                        "워키토키 듣는 중… (홀 서버에게 전달)"
                    mode == ListenMode.WALKIE ->
                        "워키토키 듣는 중… (주방에 전달)"
                    prefs.isServerMode ->
                        "듣는 중… (예: 3번 초 셋 / 5번 1번세트 하나)"
                    else ->
                        "듣는 중… (예: 3번 다 나갔어 / 3번 손두부김치만 빼고 다 나갔어)"
                }
                setState(State.LISTENING, hint)
            }
            override fun onBeginningOfSpeech() {
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
                orderSilenceCommitRunnable?.let { main.removeCallbacks(it) }
                orderSilenceCommitRunnable = null
                silenceCommitDeadlineAt = 0L
                errorRestartCount = 0
                lastPartialChangeAt = System.currentTimeMillis()
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
                val cur = (orderSegments.map { it.first() } + listOfNotNull(orderActivePartial.takeIf { it.isNotEmpty() }))
                    .joinToString(" ")
                if (cur.isNotEmpty()) {
                    setState(State.LISTENING, "듣는 중… 「$cur」")
                }
            }
            override fun onError(error: Int) {
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
                val hasSpeech = orderSegments.isNotEmpty() || orderActivePartial.isNotBlank()
                val recoverable = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                if (hasSpeech) {
                    if (recoverable && errorRestartCount < 8) {
                        val remaining = silenceCommitDeadlineAt - System.currentTimeMillis()
                        if (silenceCommitDeadlineAt == 0L) {
                            errorRestartCount++
                            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) runCatching { sr.cancel() }
                            scheduleContinue(ORDER_SILENCE_COMMIT_MS, restartDelayMs = 150L)
                            return
                        }
                        if (remaining > 400L) {
                            errorRestartCount++
                            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                                runCatching { sr.cancel() }
                                restartListeningOnly(200L)
                            } else {
                                restartListeningOnly(120L)
                            }
                            return
                        }
                    }
                    commitNow()
                    return
                }
                if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                    System.currentTimeMillis() - initialListenStartedAt < ORDER_INITIAL_WAIT_MS &&
                    errorRestartCount < 4
                ) {
                    errorRestartCount++
                    restartListeningOnly(120L)
                    return
                }
                finalized = true
                cancelOrderTimers()
                cleanupRecognition()
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "음성을 못 들었습니다. 다시 눌러 말씀해 주세요."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 필요합니다."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "음성 인식 네트워크 오류입니다. 다시 시도해 주세요."
                    else -> "음성 인식에 실패했습니다. 다시 시도해 주세요."
                }
                logFn("음성인식 오류($error)")
                setState(State.IDLE, msg)
                sayAfterBtRelease(msg)
            }
            override fun onResults(results: Bundle?) {
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
                cancelOrderTimers()
                silenceCommitDeadlineAt = 0L
                errorRestartCount = 0
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
                orderActivePartial = ""
                if (list.isEmpty()) {
                    if (orderSegments.isNotEmpty()) {
                        commitNow()
                    } else {
                        finalized = true
                        cleanupRecognition()
                        setState(State.IDLE, "인식된 문장이 없습니다")
                        sayAfterBtRelease("음성을 못 들었습니다. 다시 시도해 주세요.")
                    }
                    return
                }
                orderSegments.add(list)
                segmentCount++
                val silenceElapsed = if (sawPartialInSegment && lastPartialChangeAt > 0L) {
                    System.currentTimeMillis() - lastPartialChangeAt
                } else 0L
                if (segmentCount >= ORDER_MAX_SEGMENTS ||
                    (sawPartialInSegment && silenceElapsed >= ORDER_SILENCE_COMMIT_MS)
                ) {
                    commitNow()
                } else {
                    val remainMs = (ORDER_SILENCE_COMMIT_MS - silenceElapsed)
                        .coerceIn(ORDER_CONTINUE_MIN_WAIT_MS, ORDER_SILENCE_COMMIT_MS)
                    val preview = orderSegments.joinToString(" ") { it.first() }
                    setState(State.LISTENING, "듣는 중… 「$preview」 (이어서 말씀 · 5초 무음 시 확정)")
                    scheduleContinue(remainMs)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (finalized || orderFinalizing || state != State.LISTENING || sessionToken != token) return
                val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (p.isNotEmpty() && p != orderActivePartial) {
                    orderActivePartial = p
                    sawPartialInSegment = true
                    lastPartialChangeAt = System.currentTimeMillis()
                    orderSilenceCommitRunnable?.let { main.removeCallbacks(it) }
                    orderSilenceCommitRunnable = null
                    silenceCommitDeadlineAt = 0L
                    errorRestartCount = 0
                    val preview = (orderSegments.map { it.first() } + p).joinToString(" ")
                    setState(State.LISTENING, "듣는 중… 「$preview」")
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        runCatching { sr.startListening(intent) }.onFailure { e ->
            finalized = true
            cancelOrderTimers()
            cleanupRecognition()
            logFn("음성인식 시작 실패: ${e.message}")
            setState(State.IDLE, "음성 인식을 시작하지 못했습니다")
            sayAfterBtRelease("음성 인식을 시작하지 못했습니다.")
        }
    }

    private fun finalizeOrderSession(token: Int, btUsed: Boolean, merged: List<String>) {
        if (orderFinalizing || state != State.LISTENING || sessionToken != token) return
        stopRecognizerOnly()
        setState(State.LISTENING, "음성 해석 중…")
        if (merged.isEmpty()) {
            stopBluetoothMic()
            processRecognitionResults(emptyList())
            return
        }
        playWalkieTone(start = false, useCommStream = btUsed) {
            if (state == State.LISTENING && sessionToken == token) {
                stopBluetoothMic()
                processRecognitionResults(merged)
            }
        }
    }

    private fun collectCurrentOrderCandidates(): List<String> {
        val segs = orderSegments.toMutableList()
        val p = orderActivePartial.trim()
        if (p.isNotEmpty() && segs.lastOrNull()?.firstOrNull() != p) {
            segs.add(listOf(p))
        }
        return mergeSegmentCandidates(segs)
    }

    private fun mergeSegmentCandidates(segments: List<List<String>>): List<String> {
        if (segments.isEmpty()) return emptyList()
        if (segments.size == 1) return segments[0].take(4)
        val out = LinkedHashSet<String>()
        val base = segments.map { it.first() }
        out.add(base.joinToString(" "))
        for (i in segments.indices) {
            val alts = segments[i]
            for (j in 1 until minOf(alts.size, 4)) {
                val copy = base.toMutableList()
                copy[i] = alts[j]
                out.add(copy.joinToString(" "))
                if (out.size >= 4) return out.toList()
            }
        }
        return out.toList()
    }

    private fun processRecognitionResults(list: List<String>) {
        if (list.isEmpty()) {
            setState(State.IDLE, "인식된 문장이 없습니다")
            sayAfterBtRelease("음성을 못 들었습니다. 다시 시도해 주세요.")
            return
        }

        logFn("음성인식 후보(${prefs.role}): ${list.take(3).joinToString(" / ")}")
        var firstErr = "명령을 이해하지 못했습니다."
        var firstFatalErr: String? = null
        var fatalErr: String? = null
        // 후보 4개를 모두 해석해서, 같은 결과가 여러 후보에서 나오면 그쪽을 고른다 (1순위 후보에 가장 큰 점수)
        val scored = LinkedHashMap<String, Pair<PendingAction, Int>>()
        list.take(4).forEachIndexed { idx, cand ->
            val action: PendingAction? = when (val cmd = VoiceOrderParser.parseForRole(prefs.role, cand)) {
                is VoiceOrderParser.VoiceCommand.Order -> PendingAction.Order(cmd.order)
                is VoiceOrderParser.VoiceCommand.Cook -> PendingAction.Cook(cmd.cook)
                is VoiceOrderParser.VoiceCommand.Checkout -> PendingAction.Checkout(cmd.checkout)
                is VoiceOrderParser.VoiceCommand.Error -> {
                    if (idx == 0) {
                        firstErr = cmd.message
                        if (cmd.fatal) firstFatalErr = cmd.message
                    }
                    if (cmd.fatal && fatalErr == null) fatalErr = cmd.message
                    null
                }
            }
            if (action != null) {
                val key = actionKey(action)
                val prev = scored[key]
                scored[key] = (prev?.first ?: action) to ((prev?.second ?: 0) + (4 - idx))
            }
        }
        val ranked: List<PendingAction> = scored.values.sortedByDescending { it.second }.map { it.first }
        val parsedAction: PendingAction? = ranked.firstOrNull()
        if (firstFatalErr != null || (fatalErr != null && parsedAction == null)) {
            val msg = firstFatalErr ?: fatalErr!!
            logFn("음성명령 차단: $msg")
            setState(State.IDLE, msg)
            sayAfterBtRelease(msg)
            return
        }
        if (scored.size > 1) logFn("음성 해석 후보 ${scored.size}종 → 다수결: " + scored.keys.joinToString(" / "))
        if (parsedAction == null) {
            // 규칙 파서가 못 읽었으면 PC 의 AI 해석(백업)에 한 번 물어본다. 결과는 반드시 복창·대기 확인을 거친다.
            askAiBackup(list, firstErr)
            return
        }
        // 계산 명령(단독 포함)이나 복수 후보(주문 제외)는 포스기 현재 테이블 상태를 먼저 확인한다
        if ((ranked.size > 1 && ranked.any { it !is PendingAction.Order }) || parsedAction is PendingAction.Checkout) {
            refineByFloor(ranked)
        } else {
            startConfirm(parsedAction)
        }
    }

    /** 생음성 WAV 녹음 (16kHz 16-bit 모노 PCM + 히스테리시스 VAD + 무음 트림·정규화) */
    private fun recordWalkieAudio(token: Int, btUsed: Boolean) {
        val minBuf = AudioRecord.getMinBufferSize(
            WALKIE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            main.post {
                stopBluetoothMic()
                if (state == State.LISTENING && sessionToken == token) {
                    setState(State.IDLE, "마이크를 열지 못했습니다")
                    say("마이크를 열지 못했습니다.")
                }
            }
            return
        }

        val bufBytes = maxOf(minBuf * 2, WALKIE_CHUNK_SAMPLES * 4)
        var rec: AudioRecord? = null
        for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            val candidate = runCatching {
                @Suppress("MissingPermission")
                AudioRecord(
                    src,
                    WALKIE_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                rec = candidate
                break
            } else {
                runCatching { candidate?.release() }
            }
        }
        if (rec == null) {
            main.post {
                stopBluetoothMic()
                if (state == State.LISTENING && sessionToken == token) {
                    setState(State.IDLE, "마이크 초기화에 실패했습니다")
                    say("마이크를 시작하지 못했습니다.")
                }
            }
            return
        }

        activeAudioRecord = rec
        val rawSamples = ArrayList<Short>(WALKIE_SAMPLE_RATE * 6)
        val chunk = ShortArray(WALKIE_CHUNK_SAMPLES)
        var speechDetected = false
        var speechChunks = 0
        var firstSpeechIdx = 0
        var lastSpeechIdx = 0
        var droppedInitChunks = 0
        val initNoiseRms = ArrayList<Double>(6)
        var noiseFloor = 240.0
        var silenceMs = 0L
        var speechStartedAt = 0L
        val startMs = System.currentTimeMillis()
        var endReason = "취소"
        val hitMaxTime = false

        // 실시간(온에어) 전송: 말이 시작되면 바로 방송을 열고, 말하는 동안 0.16초 조각씩 계속 보낸다
        val liveBase = AlertService.baseUrl(prefs).trimEnd('/')
        val liveTarget = when (prefs.role) {
            Prefs.ROLE_STAFF -> "server"
            Prefs.ROLE_OWNER -> "all"
            else -> "phones"
        }
        val devSuffix = prefs.deviceId.takeLast(4).ifEmpty { "0000" }
        val liveId = "w${System.currentTimeMillis()}_$devSuffix"
        var live: LiveSender? = null
        val livePend = ShortArray(WALKIE_LIVE_CHUNK_SAMPLES)
        var livePendN = 0

        try {
            rec.startRecording()
            while (walkieRecording && sessionToken == token) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n <= 0) break

                // SCO 마이크 오픈 직후 팝 노이즈/시작음 잔향 프레임(120ms)은 측정·녹음에서 제외
                if (droppedInitChunks < WALKIE_INIT_DROP_CHUNKS) {
                    droppedInitChunks++
                    continue
                }

                val baseIdx = rawSamples.size
                var sumSq = 0.0
                for (i in 0 until n) {
                    val s = chunk[i]
                    rawSamples.add(s)
                    val d = s.toDouble()
                    sumSq += d * d
                }
                val rms = sqrt(sumSq / n)
                val chunkMs = (n * 1000L) / WALKIE_SAMPLE_RATE
                val elapsed = System.currentTimeMillis() - startMs

                // 초기 6청크(240ms)는 정렬 후 하위 33% 값을 채택해 초반 발화/잡음으로 인한 threshold 폭등 방지
                if (initNoiseRms.size < 6) {
                    initNoiseRms += rms
                    noiseFloor = (initNoiseRms.minOrNull() ?: 240.0).coerceIn(120.0, 550.0)
                    if (initNoiseRms.size == 6) {
                        val sorted = initNoiseRms.sorted()
                        noiseFloor = sorted[1].coerceIn(120.0, 550.0)
                    }
                } else if (!speechDetected && rms < noiseFloor * 1.4) {
                    noiseFloor = (noiseFloor * 0.9 + rms * 0.1).coerceIn(120.0, 550.0)
                }

                val startThreshold = maxOf(noiseFloor * 2.3, 360.0)
                val holdThreshold = maxOf(noiseFloor * 1.45, 200.0)
                val isVoice = if (speechDetected) rms >= holdThreshold else rms >= startThreshold

                if (isVoice) {
                    speechChunks++
                    if (!speechDetected && speechChunks >= 2) {
                        speechDetected = true
                        speechStartedAt = System.currentTimeMillis()
                        firstSpeechIdx = (baseIdx - WALKIE_CHUNK_SAMPLES * 2).coerceAtLeast(0)
                    }
                    lastSpeechIdx = baseIdx + n
                    silenceMs = 0L
                } else if (speechDetected) {
                    silenceMs += chunkMs
                    val spokeMs = System.currentTimeMillis() - speechStartedAt
                    if (spokeMs >= WALKIE_MIN_SPEECH_BEFORE_END_MS && silenceMs >= WALKIE_END_SILENCE_MS) {
                        endReason = "침묵 2.2초"
                        break
                    }
                } else {
                    if (elapsed >= WALKIE_NO_SPEECH_TIMEOUT_MS) {
                        endReason = "무음 타임아웃"
                        break
                    }
                }

                if (speechDetected && liveBase.isNotEmpty()) {
                    if (live == null) {
                        val ls = LiveSender(liveBase, liveId, liveTarget, prefs.role)
                        live = ls
                        activeLiveSender = ls
                        onSelfAudioIdSent(liveId)
                        ls.begin()
                        // 말 시작 직전 소리부터(약 0.3초 앞) 한 번에 보내고, 이후 조각 단위로 이어서 보낸다
                        val from = (rawSamples.size - WALKIE_CHUNK_SAMPLES * 8).coerceAtLeast(0)
                        val first = ShortArray(rawSamples.size - from) { rawSamples[from + it] }
                        ls.push(liveBytes(first, first.size))
                    } else {
                        for (i in 0 until n) livePend[livePendN++] = chunk[i]
                        if (livePendN >= WALKIE_LIVE_CHUNK_SAMPLES - WALKIE_CHUNK_SAMPLES) {
                            live.push(liveBytes(livePend, livePendN))
                            livePendN = 0
                        }
                    }
                }
            }
            if (!walkieRecording && endReason == "취소" && sessionToken == token) {
                endReason = "버튼 종료"
            }
        } catch (e: Exception) {
            logFn("워키토키 녹음 오류: ${e.message}")
        } finally {
            walkieRecording = false
            activeAudioRecord = null
            runCatching { rec.stop() }
            runCatching { rec.release() }
            val canPlayRoger = sessionToken == token && live?.cancelled != true && speechDetected && endReason != "취소"
            if (canPlayRoger) {
                playWalkieToneSync(start = false, useCommStream = btUsed)
            }
            main.post {
                main.removeCallbacks(walkieWatchdog)
                stopBluetoothMic()
                val recSec = "%.1f".format(java.util.Locale.US, (System.currentTimeMillis() - startMs) / 1000.0)
                logFn("워키토키 수음 종료($endReason, ${recSec}초, 바닥=${noiseFloor.toInt()})")
            }
        }

        val wasCancelled = sessionToken != token || live?.cancelled == true
        // 온에어로 보내던 중이었으면 남은 조각을 마저 보내고 방송을 닫는다 (취소 시에는 잔여 조각 생략)
        val lv = live
        activeLiveSender = null
        if (lv != null) {
            if (wasCancelled) {
                if (!lv.cancelled) lv.cancel()
                return
            }
            if (livePendN > 0) lv.push(liveBytes(livePend, livePendN))
            lv.finish()
            lv.await(6_000L)
            if (lv.startOk && !lv.failed && lv.endOk && !lv.cancelled) {
                val destLabel = when (prefs.role) {
                    Prefs.ROLE_STAFF -> "홀"
                    Prefs.ROLE_OWNER -> "전체"
                    else -> "주방"
                }
                val ackMsg = if (hitMaxTime) "2분이 지나 녹음을 마치고 ${destLabel}에 전달했습니다." else "${destLabel}에 전달했습니다."
                val uiMsg = if (hitMaxTime) "${destLabel} 온에어 전달 완료 (2분 자동 종료)" else "${destLabel} 온에어 전달 완료"
                main.post {
                    logFn("워키토키 온에어(${prefs.role}→$liveTarget, 조각 ${lv.sentChunks}개${if (hitMaxTime) ", 2분 제한" else ""})")
                    if (sessionToken == token && state == State.LISTENING) {
                        setState(State.IDLE, uiMsg)
                        sayAfterBtRelease(ackMsg)
                    }
                }
                return
            }
            logFn("워키토키 온에어 연결 실패/중단 → 녹음 파일 전송으로 전환")
        }

        if (wasCancelled || sessionToken != token) return

        if (!speechDetected || speechChunks < 4 || rawSamples.isEmpty()) {
            main.post {
                if (state == State.LISTENING && sessionToken == token) {
                    setState(State.IDLE, "전달할 음성이 들리지 않았습니다")
                    sayAfterBtRelease("전달할 말을 못 들었습니다.")
                }
            }
            return
        }

        val trimStart = (firstSpeechIdx - WALKIE_SAMPLE_RATE / 6).coerceAtLeast(0) // 160ms pre-roll
        val trimEnd = (lastSpeechIdx + WALKIE_SAMPLE_RATE / 4).coerceAtMost(rawSamples.size) // 250ms post-roll
        if (trimEnd - trimStart < WALKIE_SAMPLE_RATE / 4) {
            main.post {
                if (state == State.LISTENING && sessionToken == token) {
                    setState(State.IDLE, "녹음이 너무 짧습니다")
                    sayAfterBtRelease("전달할 말을 못 들었습니다.")
                }
            }
            return
        }

        val trimmed = ShortArray(trimEnd - trimStart) { rawSamples[trimStart + it] }
        var peak = 0
        for (s in trimmed) {
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        if (peak >= 260) {
            val gain = (24000.0 / peak).coerceIn(1.0, 5.0)
            if (gain > 1.15) {
                for (i in trimmed.indices) {
                    val v = (trimmed[i] * gain).toInt().coerceIn(-32767, 32767)
                    trimmed[i] = v.toShort()
                }
            }
        }

        val wavBytes = encodeWavPcm16(trimmed, WALKIE_SAMPLE_RATE)
        val durationSec = trimmed.size.toFloat() / WALKIE_SAMPLE_RATE
        main.post {
            if (state == State.LISTENING && sessionToken == token) {
                uploadWalkieWav(wavBytes, durationSec, hitMaxTime)
            }
        }
    }

    /** 온에어 조각용: 16비트 PCM(리틀엔디언) 바이트로, 작은 목소리를 위해 2배 키움(넘치면 잘라냄) */
    private fun liveBytes(src: ShortArray, len: Int): ByteArray {
        val out = ByteArray(len * 2)
        for (i in 0 until len) {
            val v = (src[i] * 2).coerceIn(-32767, 32767)
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 온에어 송신기: 포스기에 방송을 열고(start) 조각을 순서대로 올리고(chunk) 닫는다(end). 별도 스레드에서 차례로 보냄 */
    private inner class LiveSender(val base: String, val id: String, val to: String, val from: String) {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        private val poison = ByteArray(0)
        private val done = java.util.concurrent.CountDownLatch(1)
        @Volatile var startOk = false
        @Volatile var failed = false
        @Volatile var endOk = false
        @Volatile var cancelled = false
        @Volatile var sentChunks = 0

        fun begin() { thread(name = "walkie-live-send", isDaemon = true) { run() } }
        fun push(b: ByteArray) { if (!cancelled && !failed) queue.offer(b) }
        fun finish() { queue.offer(poison) }
        fun cancel() { cancelled = true; queue.clear(); queue.offer(poison) }
        fun abort() { failed = true; queue.clear(); queue.offer(poison) }
        fun await(ms: Long) { runCatching { done.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS) } }

        private fun post(url: String, body: ByteArray?): Boolean = runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(body?.size ?: 0)
                connectTimeout = 2500
                readTimeout = 3000
            }
            try {
                conn.outputStream.use { if (body != null) it.write(body); it.flush() }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)

        private fun run() {
            try {
                val qi = URLEncoder.encode(id, "UTF-8")
                val ok0 = post("$base/api/walkie/live/start?id=$qi&to=${URLEncoder.encode(to, "UTF-8")}&from=${URLEncoder.encode(from, "UTF-8")}", null)
                if (!ok0) { failed = true; return }
                startOk = true
                var seq = 0
                while (!cancelled && !failed) {
                    val b = queue.take()
                    if (b === poison || cancelled || failed) break
                    val url = "$base/api/walkie/live/chunk?id=$qi&seq=$seq"
                    if (post(url, b) || post(url, b)) {
                        seq++; sentChunks = seq
                    } else {
                        failed = true
                        break
                    }
                }
                if (cancelled || failed) {
                    post("$base/api/walkie/live/end?id=$qi&cancelled=1", null)
                } else {
                    endOk = post("$base/api/walkie/live/end?id=$qi", null) || post("$base/api/walkie/live/end?id=$qi", null)
                }
            } finally {
                done.countDown()
            }
        }
    }

    private fun encodeWavPcm16(samples: ShortArray, sampleRate: Int): ByteArray {
        val dataBytes = samples.size * 2
        val totalSize = 44 + dataBytes
        val out = ByteArrayOutputStream(totalSize)
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        writeAscii("RIFF")
        writeIntLE(36 + dataBytes)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLE(16) // PCM chunk size
        writeShortLE(1) // PCM format
        writeShortLE(1) // mono
        writeIntLE(sampleRate)
        writeIntLE(sampleRate * 2) // byteRate
        writeShortLE(2) // blockAlign
        writeShortLE(16) // bitsPerSample
        writeAscii("data")
        writeIntLE(dataBytes)
        for (s in samples) {
            val v = s.toInt()
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        return out.toByteArray()
    }

    private fun uploadWalkieWav(wavBytes: ByteArray, durationSec: Float, hitMaxTime: Boolean = false) {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) {
            setState(State.IDLE, "포스기 연결 없음")
            say("포스기 연결이 끊겨 전달하지 못했습니다.")
            return
        }
        val (target, baseAckMsg, destLabel) = when (prefs.role) {
            Prefs.ROLE_STAFF -> Triple("server", "홀에 전달했습니다.", "홀")
            Prefs.ROLE_OWNER -> Triple("all", "전체에 전달했습니다.", "전체")
            else -> Triple("phones", "주방에 전달했습니다.", "주방")
        }
        val ackMsg = if (hitMaxTime) "2분이 지나 녹음을 마치고 ${destLabel}에 전달했습니다." else baseAckMsg
        val devSuffix = prefs.deviceId.takeLast(4).ifEmpty { "0000" }
        val clipId = "w${System.currentTimeMillis()}_$devSuffix"
        onSelfAudioIdSent(clipId)
        val durLabel = "%.1f초".format(java.util.Locale.US, durationSec)
        setState(State.SENDING, "${destLabel}에 생음성 전달 중… ($durLabel)")
        thread(name = "walkie-upload", isDaemon = true) {
            val ok = postWalkieWav(base, clipId, target, prefs.role, wavBytes)
            main.post {
                if (ok) {
                    val doneTxt = if (hitMaxTime) "${destLabel} 생음성 전달 완료 (2분 자동 종료, $durLabel)" else "${destLabel} 생음성 전달 완료 ($durLabel)"
                    logFn("워키토키 생음성(${prefs.role}→$target, $durLabel, ${wavBytes.size / 1024}KB${if (hitMaxTime) ", 2분 제한" else ""})")
                    setState(State.IDLE, doneTxt)
                    sayAfterBtRelease(ackMsg)
                } else {
                    logFn("워키토키 생음성 전송 실패(${prefs.role}→$target)")
                    setState(State.IDLE, "워키토키 전송 실패")
                    sayAfterBtRelease("전달에 실패했습니다. 포스기 연결을 확인해 주세요.")
                }
            }
        }
    }

    private fun postWalkieWav(base: String, clipId: String, to: String, from: String, wavBytes: ByteArray): Boolean = runCatching {
        val qId = URLEncoder.encode(clipId, "UTF-8")
        val qTo = URLEncoder.encode(to, "UTF-8")
        val qFrom = URLEncoder.encode(from, "UTF-8")
        val conn = (URL("$base/api/walkie/upload?id=$qId&to=$qTo&from=$qFrom").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(wavBytes.size)
            setRequestProperty("Content-Type", "audio/wav")
            connectTimeout = 4000
            readTimeout = 6000
        }
        try {
            conn.outputStream.use { it.write(wavBytes); it.flush() }
            conn.responseCode in 200..299
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun confirmPending() {
        val action = pendingAction ?: return
        pendingAction = null
        sessionToken++
        main.removeCallbacks(autoConfirmRunnable)
        stopSpeakFn()

        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) {
            setState(State.IDLE, "포스기 연결 없음")
            say("포스기 연결이 끊겨 전송하지 못했습니다.")
            return
        }

        when (action) {
            is PendingAction.Order -> sendOrderToPos(base, action.order)
            is PendingAction.Cook -> sendCookToPos(base, action.cook)
            is PendingAction.Checkout -> sendCheckoutToPos(base, action.checkout)
        }
    }

    private fun sendCheckoutToPos(base: String, co: VoiceOrderParser.ParsedCheckout) {
        val reqTok = sessionToken
        setState(State.SENDING, "포스기로 계산 명령 전송 중…", co.shortSummary())
        thread(name = "voice-checkout-send", isDaemon = true) {
            val res = postJsonData("$base/api/voice_checkout", co.toJson().toString())
            main.post {
                if (sessionToken != reqTok || state != State.SENDING) return@post
                val j = if (res != null && res.first in 200..299) runCatching { JSONObject(res.second) }.getOrNull() else null
                if (j?.optBoolean("ok", false) == true) {
                    logFn("음성 계산 전송 성공: ${co.shortSummary()}")
                    setState(State.IDLE, "전송 완료: ${co.shortSummary()}")
                    say("${co.shortSummary()} 진행합니다.")
                } else {
                    val reason = j?.optString("error", "접수 거부").orEmpty().ifEmpty { "연결 오류" }
                    logFn("음성 계산 실패: $reason")
                    setState(State.IDLE, "계산 전송 실패: $reason")
                    say("계산 명령을 보내지 못했습니다. $reason")
                }
            }
        }
    }

    /** 복창 → onDone 이후 자동 발송 대기 (주문·조리완료 3.0초, 계산 3.5초) */
    private fun startConfirm(parsedAction: PendingAction, checkoutAmount: Long = 0L) {
        pendingAction = parsedAction
        val confirmTok = ++sessionToken
        val (spoken, short) = when (parsedAction) {
            is PendingAction.Order -> parsedAction.order.spokenSummary() to parsedAction.order.shortSummary()
            is PendingAction.Cook -> parsedAction.cook.spokenSummary() to parsedAction.cook.shortSummary()
            is PendingAction.Checkout -> {
                // 소리로는 예전처럼 짧게(테이블만) 복창하고, 금액은 화면에만 보여 준다
                val tbl = parsedAction.checkout.shortTable()
                val screenText = if (checkoutAmount > 0L) {
                    val won = java.text.NumberFormat.getNumberInstance(java.util.Locale.US).format(checkoutAmount)
                    "$tbl ${won}원 계산"
                } else parsedAction.checkout.shortSummary()
                parsedAction.checkout.spokenSummary() to screenText
            }
        }
        main.removeCallbacks(autoConfirmRunnable)
        val isCheckout = parsedAction is PendingAction.Checkout
        // onDone 이 늦거나 누락되어도 복창 도중 조기 발송되지 않도록 충분한 안전 상한만 둔다
        main.postDelayed(autoConfirmRunnable, if (isCheckout) 12_000L else 10_000L)
        setState(State.CONFIRMING, "복창 중 · 곧 자동 발송 (취소는 다시 누르기)", short)
        sayAfterBtRelease(spoken) {
            main.post {
                if (state == State.CONFIRMING && sessionToken == confirmTok && pendingAction != null) {
                    val wait = if (isCheckout) CHECKOUT_AUTO_SEND_DELAY_MS else AUTO_SEND_DELAY_MS
                    setState(State.CONFIRMING, "곧 자동 발송 · 취소하려면 버튼 다시 누르기", short)
                    main.removeCallbacks(autoConfirmRunnable)
                    main.postDelayed(autoConfirmRunnable, wait)
                }
            }
        }
    }

    private data class FloorT(val occupied: Boolean, val amount: Long, val prepaid: Boolean)

    /** 포스기의 현재 테이블 상태 (실패하면 null → 기존 다수결 그대로) */
    private fun fetchFloorTables(): Map<String, FloorT>? = runCatching {
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) return@runCatching null
        val conn = (URL("$base/api/floor/state").openConnection() as HttpURLConnection).apply {
            connectTimeout = 800
            readTimeout = 800
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val j = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).readText())
            if (!j.optBoolean("live", false)) return@runCatching null
            val arr = j.optJSONArray("tables") ?: return@runCatching null
            val m = HashMap<String, FloorT>()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                m[t.optString("label")] = FloorT(t.optBoolean("occupied"), t.optLong("amount"), t.optBoolean("prepaid"))
            }
            m
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** 계산 = 손님이 있고 금액이 있으며 선결제가 아닌 테이블 / 조리완료 = 주문이 있는 테이블 */
    private fun plausible(a: PendingAction, floor: Map<String, FloorT>): Boolean {
        fun ok(table: String, need: (FloorT) -> Boolean): Boolean {
            val info = floor[table]
            if (info != null) return need(info)
            return table.startsWith("포장")
        }
        return when (a) {
            is PendingAction.Order -> true
            is PendingAction.Cook -> ok(a.cook.table) { it.occupied }
            is PendingAction.Checkout -> ok(a.checkout.table) { it.occupied && it.amount > 0 && !it.prepaid }
        }
    }

    /** 계산·복수 후보 시 포스기 현재 테이블 상태를 먼저 확인한 뒤 복창으로 넘어간다 */
    private fun refineByFloor(ranked: List<PendingAction>) {
        val token = ++sessionToken
        setState(State.SENDING, "테이블 상태 확인 중…", "")
        thread(name = "voice-floor", isDaemon = true) {
            val floor = fetchFloorTables()
            main.post {
                if (sessionToken != token || state != State.SENDING) return@post
                val first = ranked.first()
                if (floor == null) {
                    startConfirm(first)
                    return@post
                }
                val checkouts = ranked.filterIsInstance<PendingAction.Checkout>()
                if (checkouts.isNotEmpty() && ranked.all { it is PendingAction.Checkout }) {
                    val valid = checkouts.filter { plausible(it, floor) }
                    when {
                        valid.isEmpty() -> {
                            val tbl = checkouts.first().checkout.shortTable()
                            val info = floor[checkouts.first().checkout.table]
                            val reason = when {
                                info == null || !info.occupied -> "${tbl}에 손님이 없습니다."
                                info.prepaid -> "${tbl}은 이미 선결제된 테이블입니다."
                                info.amount <= 0L -> "${tbl}에 계산할 금액이 없습니다."
                                else -> "${tbl}은 계산할 수 없습니다."
                            }
                            logFn("음성 계산 차단: $reason")
                            setState(State.IDLE, reason)
                            sayAfterBtRelease(reason)
                            return@post
                        }
                        valid.size >= 2 -> {
                            val names = valid.take(3).joinToString(", ") { it.checkout.shortTable() }
                            logFn("음성 계산 모호(착석 후보 복수): $names")
                            setState(State.IDLE, "테이블 번호가 여러 개로 들렸습니다 · 다시 말씀해 주세요")
                            sayAfterBtRelease("테이블 번호가 여러 개로 들렸습니다. 계산할 테이블을 다시 말씀해 주세요.")
                            return@post
                        }
                        else -> {
                            val pick = valid.single()
                            val amt = floor[pick.checkout.table]?.amount ?: 0L
                            if (pick !== first) logFn("후보 보정: ${actionKey(first)} → ${actionKey(pick)} (지금 포스기 상태 기준)")
                            startConfirm(pick, checkoutAmount = amt)
                            return@post
                        }
                    }
                }
                val pick = ranked.firstOrNull { plausible(it, floor) } ?: first
                if (pick !== first) logFn("후보 보정: ${actionKey(first)} → ${actionKey(pick)} (지금 포스기 상태 기준)")
                val amt = if (pick is PendingAction.Checkout) (floor[pick.checkout.table]?.amount ?: 0L) else 0L
                startConfirm(pick, checkoutAmount = amt)
            }
        }
    }

    /** 규칙 파서 실패 시: 포스 → PC 음성 서버 → Gemini 에게 해석을 부탁 (실패하면 원래 오류 안내) */
    private fun askAiBackup(candidates: List<String>, firstErr: String) {
        val failMsg = { setState(State.IDLE, "인식 실패: ${candidates.first()}"); sayAfterBtRelease(firstErr) }
        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) { failMsg(); return }
        val token = ++sessionToken
        setState(State.SENDING, "AI 로 해석 중…", candidates.first())
        thread(name = "voice-ai-parse", isDaemon = true) {
            val req = JSONObject().put("role", prefs.role)
                .put("candidates", JSONArray().apply { candidates.take(4).forEach { put(it) } })
                .put("menus", JSONArray().apply { VoiceOrderParser.menuNames().forEach { put(it) } })
            val res = postJsonData("$base/api/voice_ai", req.toString())
            val cmd = if (res != null && res.first in 200..299)
                runCatching { VoiceOrderParser.fromAi(prefs.role, JSONObject(res.second), candidates.first()) }.getOrNull() else null
            main.post {
                if (sessionToken != token || state != State.SENDING) return@post
                val action: PendingAction? = when (cmd) {
                    is VoiceOrderParser.VoiceCommand.Order -> PendingAction.Order(cmd.order)
                    is VoiceOrderParser.VoiceCommand.Cook -> PendingAction.Cook(cmd.cook)
                    is VoiceOrderParser.VoiceCommand.Checkout -> PendingAction.Checkout(cmd.checkout)
                    else -> null
                }
                if (action == null) {
                    logFn("AI 해석 실패/불확실: " + candidates.take(2).joinToString(" / "))
                    failMsg()
                } else {
                    logFn("AI 해석 사용: ${candidates.first()} → ${actionKey(action)}")
                    if (action is PendingAction.Checkout) refineByFloor(listOf(action))
                    else startConfirm(action)
                }
            }
        }
    }

    private fun actionKey(a: PendingAction): String = when (a) {
        is PendingAction.Order -> "주문 ${a.order.table}: " + a.order.items.joinToString(",") { "${it.name}${it.qty}" }
        is PendingAction.Cook -> "조리 ${a.cook.table}: ${a.cook.mode} " + a.cook.menus.joinToString(",")
        is PendingAction.Checkout -> "계산 ${a.checkout.table}"
    }

    private fun sendOrderToPos(base: String, order: VoiceOrderParser.ParsedOrder) {
        val reqTok = sessionToken
        setState(State.SENDING, "포스기로 주문 전송 중…", order.shortSummary())
        thread(name = "voice-order-send", isDaemon = true) {
            val res = postJsonData("$base/api/voice_order", order.toJson().toString())
            main.post {
                if (sessionToken != reqTok || state != State.SENDING) return@post
                if (res != null && res.first in 200..299) {
                    val j = runCatching { JSONObject(res.second) }.getOrNull()
                    val ok = j?.optBoolean("ok", false) == true
                    val idle = j?.optBoolean("idle", true) == true
                    if (ok) {
                        logFn("음성주문 전송 성공: ${order.shortSummary()} (idle=$idle)")
                        setState(State.IDLE, "전송 완료: ${order.shortSummary()}")
                        // 포스 즉시 실행이면 중간 멘트 생략 (포스 입력 완료 시 "N번 주문 완료" 1회만 안내)
                        if (!idle) {
                            say("포스 대기 중.")
                        }
                    } else {
                        val reason = j?.optString("error", "접수 거부").orEmpty()
                        logFn("음성주문 거부: $reason")
                        setState(State.IDLE, "전송 실패: $reason")
                        say("주문을 접수하지 못했습니다. $reason")
                    }
                } else {
                    logFn("음성주문 전송 실패: ${res?.first ?: "연결오류"}")
                    setState(State.IDLE, "포스기 전송 실패")
                    say("포스기 전송에 실패했습니다. 연결을 확인해 주세요.")
                }
            }
        }
    }

    private fun sendCookToPos(base: String, cook: VoiceOrderParser.ParsedCook) {
        val reqTok = sessionToken
        setState(State.SENDING, "조리완료 처리 중…", cook.shortSummary())
        thread(name = "voice-cook-send", isDaemon = true) {
            val res = postJsonData("$base/api/cook_voice", cook.toJson().toString())
            main.post {
                if (sessionToken != reqTok || state != State.SENDING) return@post
                if (res != null && res.first in 200..299) {
                    val j = runCatching { JSONObject(res.second) }.getOrNull()
                    val ok = j?.optBoolean("ok", false) == true
                    if (ok) {
                        val partial = j?.optBoolean("partial", false) == true
                        val rem = j?.optString("remaining", "").orEmpty()
                        logFn("음성 조리완료 성공: ${cook.shortSummary()} (남음=$rem)")
                        setState(State.IDLE, "완료 처리됨: ${cook.shortSummary()}")
                        val msg = if (partial && rem.isNotEmpty()) {
                            "$rem 남음."
                        } else {
                            "완료."
                        }
                        say(msg)
                    } else {
                        val reason = j?.optString("error", "처리 실패").orEmpty()
                        logFn("음성 조리완료 실패: $reason")
                        setState(State.IDLE, "완료 실패: $reason")
                        say("${cook.shortTable()} 처리 실패. $reason")
                    }
                } else {
                    logFn("음성 조리완료 전송 실패: ${res?.first ?: "연결오류"}")
                    setState(State.IDLE, "포스기 전송 실패")
                    say("포스기 전송에 실패했습니다. 연결을 확인해 주세요.")
                }
            }
        }
    }

    private fun postJsonData(endpoint: String, json: String): Pair<Int, String>? = runCatching {
        val enc = URLEncoder.encode(json, "UTF-8")
        val conn = (URL("$endpoint?data=$enc").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4000
            readTimeout = 5000
        }
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun sayAfterBtRelease(msg: String, onDone: (() -> Unit)? = null) {
        val elapsed = System.currentTimeMillis() - lastScoStoppedAt
        // 블루투스 이어폰이 마이크 모드에서 음악 모드로 돌아오는 동안 앞부분이 잘리므로 1.5초 기다린다
        val waitMs = if (lastScoStoppedAt > 0L && elapsed < 1500L) 1500L - elapsed else 0L
        if (waitMs > 0L) main.postDelayed({ say(msg, onDone) }, waitMs)
        else say(msg, onDone)
    }

    private fun cancelInternal(silent: Boolean) {
        main.removeCallbacks(autoConfirmRunnable)
        main.removeCallbacks(listenTimeout)
        main.removeCallbacks(walkieWatchdog)
        sessionToken++
        pendingAction = null
        activeLiveSender?.cancel()
        activeLiveSender = null
        cleanupRecognition()
        setState(State.IDLE, "대기 중 · 1번 클릭: 주문/완료 · 길게 누르기: 워키토키")
        if (!silent) {
            stopSpeakFn()
            val elapsed = System.currentTimeMillis() - lastScoStoppedAt
            val waitMs = if (lastScoStoppedAt > 0L && elapsed < 600L) 600L - elapsed else 0L
            if (waitMs > 0L) {
                main.postDelayed({
                    playCueTone(high = false)
                    say("취소.")
                }, waitMs)
            } else {
                playCueTone(high = false)
                say("취소.")
            }
        }
    }

    private fun stopRecognizerOnly() {
        main.removeCallbacks(listenTimeout)
        orderSilenceCommitRunnable?.let { main.removeCallbacks(it) }
        orderSilenceCommitRunnable = null
        orderRestartRunnable?.let { main.removeCallbacks(it) }
        orderRestartRunnable = null
        orderListening = false
        orderFinalizing = true
        orderActiveToken = 0
        orderSegments.clear()
        orderActivePartial = ""
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun cleanupRecognition() {
        stopRecognizerOnly()
        main.removeCallbacks(walkieWatchdog)
        walkieRecording = false
        activeAudioRecord?.let { r ->
            runCatching { r.stop() }
        }
        stopBluetoothMic()
    }

    private fun requestCommAudioFocus() {
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            if (Build.VERSION.SDK_INT >= 26) {
                val req = commFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attrs)
                    .build().also { commFocusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                val rc = am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                if (rc == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) legacyCommFocusHeld = true
            }
        }
    }

    private fun abandonCommAudioFocus() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                commFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                commFocusRequest = null
            } else if (legacyCommFocusHeld) {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
                legacyCommFocusHeld = false
            }
        }
    }

    private fun startBluetoothMic(): Boolean {
        btDeviceLabel = ""
        return runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = am.availableCommunicationDevices
                val bt = devs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (bt != null) {
                    requestCommAudioFocus()
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioModeChanged = true
                    val ok = am.setCommunicationDevice(bt)
                    if (ok) {
                        btDeviceLabel = "${bt.productName}(type=${bt.type})"
                        scoActive = true
                        return@runCatching true
                    }
                    stopBluetoothMic()
                }
                false
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) {
                    requestCommAudioFocus()
                    am.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioModeChanged = true
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    btDeviceLabel = "BT_SCO_LEGACY"
                    scoActive = true
                    true
                } else false
            }
        }.getOrElse {
            stopBluetoothMic()
            false
        }
    }

    private fun stopBluetoothMic() {
        unregisterScoReceiver()
        val hadSco = scoActive
        if (scoActive) {
            scoActive = false
            lastScoStoppedAt = System.currentTimeMillis()
            runCatching {
                if (Build.VERSION.SDK_INT >= 31) {
                    am.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    am.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = false
                }
            }
        }
        if (audioModeChanged) {
            audioModeChanged = false
            runCatching { am.mode = AudioManager.MODE_NORMAL }
        }
        if (hadSco || commFocusRequest != null || legacyCommFocusHeld) {
            abandonCommAudioFocus()
        }
    }

    /** 워키토키 시작음/종료음(로저 비프): BT 연결 시 USAGE_VOICE_COMMUNICATION 으로 SCO 채널 직송 */
    private fun playWalkieTone(start: Boolean, useCommStream: Boolean, onDone: () -> Unit) {
        thread(name = "walkie-tone", isDaemon = true) {
            playWalkieToneSync(start, useCommStream)
            main.post { onDone() }
        }
    }

    private fun playWalkieToneSync(start: Boolean, useCommStream: Boolean) {
        runCatching {
            val sr = WALKIE_SAMPLE_RATE
            val pcm: ShortArray = if (start) {
                // 시작음: 기존 앱 고급 3음 벨(또는 실로폰) 상승 멜로디 ("off"여도 송신 시작음은 재생)
                AlertService.buildWalkieBellPcm(sr, prefs.chimeStyle, leadSec = 0.08, gapSec = 0.0, forceSound = true, descending = false)
            } else {
                // 종료음: 같은 벨(또는 실로폰)의 경쾌한 하강 멜로디
                AlertService.buildWalkieBellPcm(sr, prefs.chimeStyle, leadSec = 0.0, gapSec = 0.0, forceSound = true, descending = true)
            }
            val usage = if (useCommStream) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sr)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val durMs = (pcm.size * 1000L) / sr
            val track = AudioTrack(attrs, fmt, pcm.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(durMs + 45L)
                runCatching { track.stop() }
            } finally {
                runCatching { track.release() }
            }
        }.onFailure {
            main.post { logFn("워키토키 신호음 실패(start=$start, comm=$useCommStream): ${it.message}") }
        }
    }

    private fun playCueTone(high: Boolean) {
        val useComm = scoActive
        thread(isDaemon = true) {
            runCatching {
                val sr = 22050
                val n = (sr * 0.11).toInt()
                val buf = ShortArray(n)
                val freq = if (high) 1046.5 else 523.25
                for (i in 0 until n) {
                    val env = sin(PI * i / n)
                    buf[i] = (sin(2.0 * PI * freq * i / sr) * env * 12000).toInt().toShort()
                }
                val usage = if (useComm) {
                    AudioAttributes.USAGE_VOICE_COMMUNICATION
                } else {
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                val t = AudioTrack(attrs, fmt, buf.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
                t.write(buf, 0, buf.size)
                t.play()
                Thread.sleep(160)
                t.stop()
                t.release()
            }.onFailure { main.post { logFn("띠링 재생 실패: ${it.message}") } }
        }
    }

    private fun playSilentPulse() {
        thread(isDaemon = true) {
            runCatching {
                val sr = 8000
                val buf = ShortArray((sr * 0.08).toInt())
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                val t = AudioTrack(attrs, fmt, buf.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
                t.write(buf, 0, buf.size)
                t.play()
                Thread.sleep(100)
                t.stop()
                t.release()
            }
        }
    }
}

package com.chodang.unified.client

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.KeyEvent
import com.chodang.unified.core.MenuCatalogStore
import com.chodang.unified.core.RolePrefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * TWS 이어폰 버튼·음성 주문·실시간 VAD 무전기 컨트롤러.
 * - 이어폰 재생/일시정지 버튼으로 핸즈프리 음성 주문 인식 시작
 * - 실시간 무전 송신(16kHz PCM 스트리밍) 지원
 */
class VoiceOrderController(
    context: Context,
    private val onState: (String) -> Unit
) {
    private val app = context.applicationContext
    private val prefs = RolePrefs(app)
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val audioMgr = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var mediaSession: MediaSession? = null
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var walkieRecording = false

    fun hasMicPerm(): Boolean =
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun startMediaSession() {
        if (mediaSession != null) return
        val ms = MediaSession(app, "UnifiedVoiceOrder")
        ms.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
                .setState(PlaybackState.STATE_PAUSED, 0L, 1f)
                .build()
        )
        ms.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val ev = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                if (ev != null && ev.action == KeyEvent.ACTION_DOWN) {
                    startVoiceOrderRecognition()
                    return true
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }

            override fun onPlay() { startVoiceOrderRecognition() }
            override fun onPause() { startVoiceOrderRecognition() }
        })
        ms.isActive = true
        mediaSession = ms
    }

    fun stopMediaSession() {
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
        main.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    fun startVoiceOrderRecognition() {
        if (!hasMicPerm()) {
            onState("마이크 권한이 필요합니다.")
            return
        }
        main.post {
            runCatching {
                audioMgr?.startBluetoothSco()
                audioMgr?.isBluetoothScoOn = true
                recognizer?.destroy()
                val sr = SpeechRecognizer.createSpeechRecognizer(app)
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { onState("음성 듣는 중...") }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { onState("인식 분석 중...") }
                    override fun onError(error: Int) {
                        releaseSco()
                        onState("음성 인식 대기 (오류 $error)")
                    }
                    override fun onResults(results: Bundle?) {
                        releaseSco()
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        handleRecognizedSpeech(text)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                sr.startListening(intent)
                recognizer = sr
            }.onFailure {
                releaseSco()
                onState("음성 인식 시작 실패: ${it.message}")
            }
        }
    }

    private fun releaseSco() {
        runCatching {
            audioMgr?.isBluetoothScoOn = false
            audioMgr?.stopBluetoothSco()
        }
    }

    private fun handleRecognizedSpeech(text: String) {
        val base = prefs.activeBaseUrl()
        if (base.isBlank()) {
            onState("포스 연결이 필요합니다.")
            return
        }
        net.execute {
            // 서버 최신 메뉴로 동적 파싱
            val catalog = runCatching {
                val raw = URL("$base/api/menu").openStream().bufferedReader().use { it.readText() }
                com.chodang.unified.core.MenuCatalog.fromJson(JSONObject(raw))
            }.getOrElse { MenuCatalogStore.current(app) }

            when (val cmd = VoiceOrderParser.parse(text, catalog.items)) {
                is VoiceOrderParser.ParsedCommand.Order -> {
                    val arr = JSONArray()
                    cmd.items.forEach { (n, q) -> arr.put(JSONObject().put("name", n).put("qty", q)) }
                    val body = JSONObject().put("table", cmd.table).put("items", arr).put("raw", cmd.raw)
                    postJson("$base/api/voice_order", body.toString())
                    onState("주문 전송: ${cmd.table}번 (${cmd.items.joinToString { "${it.first} ${it.second}" }})")
                }
                is VoiceOrderParser.ParsedCommand.Checkout -> {
                    val body = JSONObject().put("table", cmd.table).put("raw", cmd.raw)
                    postJson("$base/api/voice_checkout", body.toString())
                    onState("결제 요청 전송: ${cmd.table}번")
                }
                is VoiceOrderParser.ParsedCommand.PartialCook -> {
                    onState("조리완료 인식: ${cmd.table}번 ${cmd.itemName} ${cmd.qty}")
                }
                is VoiceOrderParser.ParsedCommand.Unknown -> {
                    onState("${cmd.reason} ($text)")
                }
            }
        }
    }

    fun startWalkieTalkie(target: String = "all") {
        if (!hasMicPerm() || walkieRecording) return
        val base = prefs.activeBaseUrl()
        if (base.isBlank()) {
            onState("포스 연결이 필요합니다.")
            return
        }
        walkieRecording = true
        onState("무전 송신 중...")
        Thread {
            var liveId = ""
            runCatching {
                val startRes = postJson("$base/api/walkie/live/start?sender=${enc(prefs.deviceName)}&to=${enc(target)}", "{}")
                liveId = JSONObject(startRes).optString("id")
                val sr = 16000
                val bufSize = maxOf(AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 4096)
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
                rec.startRecording()
                val buf = ByteArray(3200)
                var silentFrames = 0
                while (walkieRecording) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0) {
                        val peak = maxAmplitude(buf, read)
                        if (peak > 450) silentFrames = 0 else silentFrames++
                        if (silentFrames < 18 && liveId.isNotBlank()) {
                            postBytes("$base/api/walkie/live/chunk?id=${enc(liveId)}", buf.copyOf(read))
                        }
                    }
                }
                rec.stop()
                rec.release()
            }
            if (liveId.isNotBlank()) {
                runCatching { postJson("$base/api/walkie/live/end?id=${enc(liveId)}", "{}") }
            }
            onState("대기 중")
        }.start()
    }

    fun stopWalkieTalkie() {
        walkieRecording = false
    }

    private fun maxAmplitude(pcm: ByteArray, len: Int): Int {
        var max = 0
        var i = 0
        while (i + 1 < len) {
            val s = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)
            val a = abs(s)
            if (a > max) max = a
            i += 2
        }
        return max
    }

    private fun postJson(urlStr: String, body: String): String {
        val c = URL(urlStr).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.outputStream.use { it.write(body.toByteArray()) }
        val txt = runCatching { c.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("{}")
        c.disconnect()
        return txt
    }

    private fun postBytes(urlStr: String, bytes: ByteArray) {
        val c = URL(urlStr).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.outputStream.use { it.write(bytes) }
        runCatching { c.inputStream.close() }
        c.disconnect()
    }

    private fun enc(s: String): String = runCatching { URLEncoder.encode(s, "UTF-8") }.getOrDefault(s)
}

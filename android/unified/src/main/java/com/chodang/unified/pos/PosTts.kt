package com.chodang.unified.pos

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 포스기 내장 한국어 TTS(Google TTS 우선)로 WAV 음성을 합성합니다.
 * 직원 폰·주방 태블릿에 로컬 TTS 엔진이 없어도 허브(/api/tts)를 통해 음성을 받아 재생할 수 있습니다.
 */
class PosTts(context: Context) {
    companion object {
        private const val GOOGLE_TTS = "com.google.android.tts"
    }

    private val app = context.applicationContext
    private val lock = Any()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ready = false

    @Volatile
    private var failedInit = false

    private fun ensureReady(timeoutMs: Long): Boolean {
        if (ready) return true
        if (failedInit) return false
        val latch = CountDownLatch(1)
        synchronized(this) {
            if (tts == null) {
                val googleInstalled = runCatching {
                    app.packageManager.getPackageInfo(GOOGLE_TTS, 0)
                }.isSuccess
                val listener = TextToSpeech.OnInitListener { status ->
                    val t = tts
                    if (status == TextToSpeech.SUCCESS && t != null) {
                        val r = t.setLanguage(Locale.KOREAN)
                        ready = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                        failedInit = !ready
                        if (ready) t.setSpeechRate(1.0f)
                    } else {
                        failedInit = true
                    }
                    latch.countDown()
                }
                tts = if (googleInstalled) TextToSpeech(app, listener, GOOGLE_TTS) else TextToSpeech(app, listener)
            } else {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ready
    }

    fun synthesize(text: String, timeoutMs: Long = 5000L): ByteArray? {
        synchronized(lock) {
            val started = System.currentTimeMillis()
            if (!ensureReady(timeoutMs)) return null
            val t = tts ?: return null
            val left = timeoutMs - (System.currentTimeMillis() - started)
            if (left < 300L) return null
            val id = "pos-" + UUID.randomUUID().toString().take(8)
            val out = File(app.cacheDir, "$id.wav")
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == id) {
                        ok.set(true)
                        latch.countDown()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == id) latch.countDown()
                }
            })
            val rc = t.synthesizeToFile(text, Bundle(), out, id)
            if (rc != TextToSpeech.SUCCESS) {
                out.delete()
                return null
            }
            latch.await(left, TimeUnit.MILLISECONDS)
            val bytes = if (ok.get() && out.exists()) runCatching { out.readBytes() }.getOrNull() else null
            out.delete()
            return if (bytes != null && bytes.size > 256) bytes else null
        }
    }
}

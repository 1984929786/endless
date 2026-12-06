package com.xundao.voice.core

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 系统 TTS 兜底。离线模型初始化失败（so 加载不了 / 模型文件损坏 / ROM 砍了 ONNX）时接管。
 *
 * 限制（如实记录，不粉饰）：
 *  - 必须系统装了中文语音引擎，否则 speak 无声。Mate40 Pro 自带华为语音引擎，可用。
 *  - 延迟比离线模型高（首次初始化 100~800ms），不适合做实时对话的主通道。
 * 所以它只是「不哑」的保险，不是方案主线。
 */
class SystemTtsEngine(
    private val ctx: android.content.Context
) : TtsEngine {

    override val name: String = "system"

    private var tts: TextToSpeech? = null
    private val ready = CountDownLatch(1)
    @Volatile private var ok = false
    @Volatile private var currentUtterance: String? = null

    override fun init(): Boolean {
        val engine = TextToSpeech(ctx) { status ->
            ok = status == TextToSpeech.SUCCESS
            if (ok) {
                try { tts?.language = Locale.SIMPLIFIED_CHINESE } catch (_: Throwable) {}
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { if (utteranceId == currentUtterance) done.countDown() }
                    @Deprecated("legacy") override fun onError(utteranceId: String?) { done.countDown() }
                    private val done = CountDownLatch(1)
                    fun reset() {}
                    fun latch(): CountDownLatch = done
                })
            }
            ready.countDown()
        }
        tts = engine
        ready.await(6, TimeUnit.SECONDS)
        return ok
    }

    private var inflight = CountDownLatch(1)

    override fun speak(text: String) {
        val t = tts ?: throw IllegalStateException("系统 TTS 未初始化")
        val id = UUID.randomUUID().toString()
        currentUtterance = id
        inflight = CountDownLatch(1)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == currentUtterance) inflight.countDown() }
            @Deprecated("legacy") override fun onError(utteranceId: String?) { inflight.countDown() }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        // 等播完；stop() 会触发 onDone/onError 让它解阻塞
        inflight.await(120, TimeUnit.SECONDS)
    }

    override fun stop() {
        try { tts?.stop() } catch (_: Throwable) {}
        inflight.countDown()
    }

    override fun release() {
        try { tts?.shutdown() } catch (_: Throwable) {}
        tts = null
    }
}

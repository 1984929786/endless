package com.xundao.voice.core

import android.content.Context
import android.util.Log

/**
 * 阶段 B 的内核实现：真实 TTS（离线优先 + 系统兜底），其余仍是骨架。
 *
 * 与 Stub 的关系：Stub 保留作为「零依赖」参照实现；本类逐步接管，
 * 到阶段 C/D 完成时 Stub 可删。宿主通过 VoiceEngines.create() 选实现。
 */
class VoiceEngineTts(
    private val ctx: Context,
    private val config: VoiceConfig,
    private val llm: LlmStream,
    /** 是否优先离线模型；false 直接用系统 TTS（排查用） */
    private val preferOffline: Boolean = true
) : VoiceEngine {

    private companion object { const val TAG = "VoiceEngineTts" }

    @Volatile private var _state: VoiceState = VoiceState.IDLE
    override val state: VoiceState get() = _state

    private var listener: ((VoiceState) -> Unit)? = null
    private var tts: TtsEngine? = null
    private var speakThread: Thread? = null

    /** 最近一次 TTS 引擎名，供 UI 自检显示（"sherpa-vits" / "system"）。 */
    @Volatile var ttsName: String = "none"
        private set

    private fun transition(next: VoiceState) {
        if (_state == next) return
        _state = next
        listener?.invoke(next)
    }

    override fun start() {
        require(config.sampleRate > 0) { "sampleRate 必须为正" }
        transition(VoiceState.IDLE)
    }

    override fun stop() {
        interrupt()
        try { tts?.release() } catch (_: Throwable) {}
        tts = null
        ttsName = "none"
        transition(VoiceState.IDLE)
    }

    /** 懒加载 TTS：首次 speak 才初始化，避免 App 冷启动就吃 120MB 模型。 */
    private fun ensureTts(): TtsEngine {
        tts?.let { return it }
        val e = TtsFactory.create(ctx, config.ttsModelDir, preferOffline)
        tts = e
        ttsName = e.name
        Log.i(TAG, "TTS 就绪: ${e.name}")
        return e
    }

    /** 同步预加载（给「准备一下」按钮用，避免第一次说话等太久）。 */
    fun prepare() {
        Thread {
            try { ensureTts() } catch (t: Throwable) { Log.w(TAG, "prepare 失败: ${t.message}") }
        }.start()
    }

    override fun speak(text: String) {
        if (text.isBlank()) return
        interrupt()
        transition(VoiceState.SPEAKING)
        val t = Thread {
            try {
                ensureTts().speak(text)
                if (state == VoiceState.SPEAKING) transition(VoiceState.IDLE)
            } catch (e: InterruptedException) {
                // 被打断：状态由 interrupt() 负责，这里不覆盖
            } catch (t2: Throwable) {
                Log.w(TAG, "朗读失败: ${t2.message}")
                if (state == VoiceState.SPEAKING) transition(VoiceState.IDLE)
            }
        }
        speakThread = t
        t.start()
    }

    override fun listen() {
        transition(VoiceState.LISTENING)   // 阶段 C 接 ASR
    }

    override fun interrupt() {
        try { tts?.stop() } catch (_: Throwable) {}
        try { speakThread?.interrupt() } catch (_: Throwable) {}
        speakThread = null
        if (state == VoiceState.SPEAKING || state == VoiceState.LISTENING) {
            transition(VoiceState.INTERRUPTED)
            transition(VoiceState.IDLE)
        }
    }

    override fun setStateListener(listener: (VoiceState) -> Unit) {
        this.listener = listener
    }
}

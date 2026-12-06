package com.xundao.voice.core

/**
 * VoiceEngine 的空壳实现 —— 阶段 A 只立接口，不接任何真实语音能力。
 *
 * 存在意义：证明「内核与宿主分离」的骨架能编译、能出 AAR、能被宿主 App 依赖。
 * 各方法改为真实实现：start/listen/speak/interrupt 分别在阶段 B（TTS）、C（ASR+LLM）、D（打断）填入。
 *
 * 严禁在此放任何宿主相关代码（GatewayClient / WebView / Activity）。
 */
class VoiceEngineStub(
    private val config: VoiceConfig,
    private val llm: LlmStream
) : VoiceEngine {

    @Volatile
    private var _state: VoiceState = VoiceState.IDLE
    override val state: VoiceState get() = _state

    private var listener: ((VoiceState) -> Unit)? = null

    private fun transition(next: VoiceState) {
        _state = next
        listener?.invoke(next)
    }

    override fun start() {
        // 阶段 A：仅校验配置非空，不加载模型。
        require(config.sampleRate > 0) { "sampleRate 必须为正" }
        transition(VoiceState.IDLE)
    }

    override fun stop() {
        transition(VoiceState.IDLE)
    }

    override fun listen() {
        // 阶段 C 接 ASR 后实现真正的采集与判停。
        transition(VoiceState.LISTENING)
    }

    override fun speak(text: String) {
        // 阶段 B 接 TTS 后实现真正的合成与播放。
        if (text.isBlank()) return
        transition(VoiceState.SPEAKING)
        // 占位：立即回到 IDLE，避免状态卡死。
        transition(VoiceState.IDLE)
    }

    override fun interrupt() {
        transition(VoiceState.INTERRUPTED)
        transition(VoiceState.IDLE)
    }

    override fun setStateListener(listener: (VoiceState) -> Unit) {
        this.listener = listener
    }

    /** 阶段 A 暴露，供宿主自检 LlmStream 是否已接上（阶段 C 用）。 */
    fun llm(): LlmStream = llm
}

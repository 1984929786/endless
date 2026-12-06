package com.xundao.voice.core

/**
 * 离线 TTS 引擎接口（内核只认这个，不认 sherpa / 系统 TTS）。
 *
 * 为什么抽象：sherpa-onnx vits 在绝大多数 arm64 机器上能跑，但 so 加载失败
 * （ABI 不符、厂商 ROM 截断）时必须有兜底，否则桌宠直接哑巴。
 * 二者都实现本接口，由 TtsFactory 在运行时择优，失败自动降级。
 */
interface TtsEngine {
    /** 引擎名，用于日志与自检面板显示（"sherpa-vits" / "system"）。 */
    val name: String

    /** 初始化，成功返回 true。 */
    fun init(): Boolean

    /**
     * 合成并播放。阻塞到播放结束（调用方应在后台线程调）。
     * @throws 播放被 interrupt() 打断时抛 InterruptedException
     */
    fun speak(text: String)

    /** 立即停播（打断）。必须线程安全，可从任意线程调用。 */
    fun stop()

    /** 释放 native 资源。 */
    fun release()

    /** 可选：设置音色 id（离线多说话人模型用），不支持则忽略。 */
    fun setSpeaker(id: Int) {}
}

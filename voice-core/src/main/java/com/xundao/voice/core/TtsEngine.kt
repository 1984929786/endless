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

    /**
     * 可选：设置音色 id（离线多说话人模型用），不支持则忽略。
     *
     * 2026-12-12（道友：要带感情的语音）修复一个长期没生效的缺陷：
     * 旧实现只声明了这个方法，两个引擎都**没重写**，`SherpaTtsEngine` 里那句
     * `if (speakerId >= 0) t.generate(text, speakerId, speed) else t.generate(text, 0, speed)`
     * 让 -1 永远落到说话人 0 —— 6 个说话人的模型实际上只用了一个。
     * 现在：重写为真正生效的版本（见实现类），且允许运行中切换（内部持锁重建）。
     */
    fun setSpeaker(id: Int) {}

    /**
     * 可选：设置语速（1.0 正常）。情绪映射用：开心快一点、严肃慢一点。
     * 与 [setSpeaker] 一样要求运行中可切换，不该因此重新初始化整个模型。
     */
    fun setSpeed(speed: Float) {}

    /** 当前说话人 id（-1 = 模型默认）。UI 显示/保存音色时用。 */
    fun currentSpeaker(): Int = -1

    /**
     * 可选：设置句子的整体音量倍数（1.0 = 不变）。
     * 情绪用：不满/惊讶重一点，低落轻一点。实现内部自乘基础增益，不碰系统音量。
     */
    fun setVolumeScale(v: Float) {}
}

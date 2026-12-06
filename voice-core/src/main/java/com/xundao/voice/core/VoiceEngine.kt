package com.xundao.voice.core

/**
 * 语音引擎对外契约（宿主只认这个）。
 *
 * 阶段划分（对应 桌宠语音-总计划-v2.md）：
 *  A 骨架       → VoiceEngineStub
 *  B TTS        → VoiceEngineTts        （已通）
 *  C 收音+识别   → VoiceEngineListen    （本文件之后新建）
 *  D AEC+打断    → 在 C 之上加
 *
 * 刻意只用回调、不暴露 kotlinx.coroutines / Flow：
 * 宿主（永无止境）的线程模型是它自己的，接口层不该把调度策略写死。
 */
interface VoiceEngine {
    /** 当前状态。读线程与写线程不同，实现里必须用 @Volatile 或 Atomic。 */
    val state: VoiceState

    /** 开始监听并进入工作状态。幂等：重复调用无副作用。 */
    fun start()

    /** 释放所有资源（麦克风、模型、线程）。之后可重新 start()。 */
    fun stop()

    /** 开始一轮收音。识别到一句完整的话后回调 onUserSaid。 */
    fun listen()

    /** 直接让引擎说一句话（阶段 C 用于 TTS 回放）。 */
    fun speak(text: String)

    /** 打断当前说话/收音。必须 <=300ms 生效（总计划验收指标）。 */
    fun interrupt()

    /** 状态变化回调。可能在任意线程调用，宿主自己切 UI 线程。 */
    fun setStateListener(l: (VoiceState) -> Unit)
}

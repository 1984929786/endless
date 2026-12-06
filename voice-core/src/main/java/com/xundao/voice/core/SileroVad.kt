package com.xundao.voice.core

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * Silero VAD 封装（sherpa-onnx 的 Vad 类）。
 *
 * 用途已收窄：**只判定「当前是否有人声」**，不用它切句子。
 * 原因（2026-12-06 实测 bug）：Vad 要攒够 minSpeechDuration 才认账，
 * 那之前的 0.25 秒音频就等于被判成静音，直接丢掉 → 用户说「你在干嘛呀」只识别出「干嘛呀」。
 *
 * 现在正确的分工：
 *   VAD   → 开合闸门（有声音就把音频喂给识别器）
 *   识别器 → 自己判句子结束（endpoint），因为它从头就吃到了完整音频
 */
class SileroVad(
    vadModelPath: String,
    sampleRate: Int = 16000,
    threshold: Float = 0.5f,
    minSilenceSec: Float = 0.25f,
    minSpeechSec: Float = 0.001f
) {
    private val vad: Vad

    init {
        val cfg = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadModelPath,
                threshold = threshold,
                minSilenceDuration = minSilenceSec,
                // 注意：不能用 0。native 端把 0 当「未设置」哨兵，带 0 会报
                // Invalid VadConfig: failed to create native Vad（2026-12-06 实测）。
                // 用 0.001——语义上等于「一帧就认账」，但不是 0。
                minSpeechDuration = minSpeechSec.coerceAtLeast(0.001f),
                windowSize = 512,
                maxSpeechDuration = 20.0f
            ),
            sampleRate = sampleRate,
            numThreads = 1,
            provider = "cpu",
            debug = false
        )
        vad = Vad(config = cfg)
    }

    /** 喂一块音频，返回里面是否有语音活动。 */
    fun accept(samples: FloatArray): Boolean {
        vad.acceptWaveform(samples)
        return vad.isSpeechDetected()
    }

    /** 清除内部状态（一句话结束后调，避免上一句的尾巴影响下一句）。 */
    fun reset() = vad.clear()

    fun release() = vad.release()
}

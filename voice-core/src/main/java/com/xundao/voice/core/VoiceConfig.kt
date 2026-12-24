package com.xundao.voice.core

/**
 * 内核的运行配置。所有路径都由宿主传入，内核不写死任何目录。
 *
 * 插件阶段：宿主从 assets 释放模型到 filesDir，把绝对路径填进来。
 * 合入阶段：主 App 用自己的私有目录，填同样的字段即可，内核不改。
 */
data class VoiceConfig(
    /** VAD 模型（Silero ONNX）绝对路径 */
    val vadModelPath: String,
    /** 流式 ASR 模型目录（sherpa-onnx zipformer 中文） */
    val asrModelDir: String,
    /** TTS 模型（sherpa-onnx vits 中文）所属目录 */
    val ttsModelDir: String,
    /** 采样率，sherpa 与 AudioRecord 统一 16000 */
    val sampleRate: Int = 16000,
    /**
     * 2026-12-12（道友：要带感情的语音）：是否按情绪切音色/语速。
     * 关掉则全程用 [fixedSpeaker]/1.0 语速 —— 老用户习惯某个声音时能退回。
     */
    val emotionVoice: Boolean = true,
    /** emotionVoice=false 时锁定的音色（-1 = 模型默认） */
    val fixedSpeaker: Int = -1,
    /** 2026-12-24 S129：ASR 热词文件（人名等），空 = 不用热词偏置 */
    val hotwordsFile: String = ""
)

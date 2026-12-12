package com.xundao.voice.core

/**
 * 情绪 → 语音参数映射（2026-12-12 道友：要带感情的语音）。
 *
 * 为什么单独一个类：情绪判断和引擎实现必须解耦。引擎只认 speakerId/speed，
 * 「开心该用哪个说话人、说快多少」是产品策略，会随听感反复调，不该混进 native 封装。
 * 调参只改这一处，引擎和 UI 都不用动。
 *
 * 现状与边界（如实说）：
 *  - 离线 vits 本身是逐字合成，感情靠三件事模拟：**音色（speaker）、语速、停顿**。
 *  - 这三样能做出「有起伏的说话」而不是「平铺直叙」，但做不到真人那种笑出来、叹气。
 *  - 真要做明显情绪，需要带 emotion 标注的模型（如 Expresso），体积/内存更大，留给下一步。
 *
 * 说话人数量取决于模型（`sherpa-onnx-vits-zh-ll` 有 6 个）。0..n-1 之外一律回落 0，
 * 所以换模型（比如单说话人）不会崩，最多听不出音色差异。
 */
enum class Emotion(val key: String, val label: String) {
    NEUTRAL("neutral", "平常"),
    HAPPY("happy", "开心"),
    SAD("sad", "低落"),
    ANGRY("angry", "不满"),
    SURPRISED("surprised", "惊讶"),
    GENTLE("gentle", "温柔");

    companion object {
        fun of(k: String?): Emotion = values().firstOrNull { it.key == k } ?: NEUTRAL
    }
}

/** 一次合成用的语音参数。 */
data class VoiceParams(
    val speaker: Int,
    val speed: Float,
    /** 句间停顿毫秒（给标点用，目前由 VoiceEngineListen 断句控制，这里预留） */
    val pauseMs: Int = 0,
)

object EmotionMap {
    /**
     * 情绪 → 参数。说话人分配按「听感差异大」原则：
     * 平常/温柔用低声线（0），开心用偏高（2），不满用重一点的（4），低落用最缓的（5）。
     * 这些 id 是按 6 说话人模型给的**默认猜测**，必须在真机上听一遍再定
     * （离线模型各说话人的性别/年龄分布不文档化，只能听）。
     */
    private val MAP: Map<Emotion, VoiceParams> = mapOf(
        Emotion.NEUTRAL to VoiceParams(0, 1.0f),
        Emotion.HAPPY to VoiceParams(2, 1.12f),
        Emotion.SAD to VoiceParams(5, 0.90f),
        Emotion.ANGRY to VoiceParams(4, 1.06f),
        Emotion.SURPRISED to VoiceParams(3, 1.16f),
        Emotion.GENTLE to VoiceParams(1, 0.94f),
    )

    fun params(e: Emotion): VoiceParams = MAP[e] ?: MAP.getValue(Emotion.NEUTRAL)

    /**
     * 从一句回复里猜情绪。这是**兜底**：主路径是让 LLM 在句首吐 `[emotion:happy]` 标记
     * （见 GatewayLlmStream 的 VOICE_SYSTEM_PROMPT），解析得到就最准。
     * 拿不到标记时用标点/关键词猜，比永远平铺好吧。
     */
    fun guess(text: String): Emotion {
        val t = text.trim()
        if (t.isEmpty()) return Emotion.NEUTRAL
        val ex = t.count { it == '!' || it == '！' }
        val q = t.count { it == '?' || it == '？' }
        if (Regex("[哈嘿嘿嘻]").containsMatchIn(t) && ex > 0) return Emotion.HAPPY
        if (ex >= 2) return Emotion.SURPRISED
        if (q > 0 && Regex("(真的|居然|竟然|什么)").containsMatchIn(t)) return Emotion.SURPRISED
        if (Regex("(难过|可惜|遗憾|唉|抱歉|对不起)").containsMatchIn(t)) return Emotion.SAD
        if (Regex("(不行|别|生气|讨厌|烦)").containsMatchIn(t)) return Emotion.ANGRY
        if (Regex("(慢点|小心|早点休息|注意身体|乖)").containsMatchIn(t)) return Emotion.GENTLE
        return Emotion.NEUTRAL
    }

    /** 从 LLM 文本里剥出 `[emotion:xxx]` 标记，返回情绪与去掉标记的正文。 */
    private val TAG_RE = Regex("^\\s*\\[\\s*emotion\\s*[:：]\\s*([a-zA-Z]+)\\s*\\]\\s*")

    fun stripTag(text: String): Pair<Emotion, String> {
        val m = TAG_RE.find(text) ?: return Emotion.NEUTRAL to text
        val body = text.substring(m.range.last + 1)
        return Emotion.of(m.groupValues[1].lowercase()) to body
    }
}

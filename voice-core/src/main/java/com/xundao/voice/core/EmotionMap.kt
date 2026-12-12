package com.xundao.voice.core

// 2026-12-12 s36 修编译失败（Unresolved reference: of）的根治写法：
// 枚举伴生方法在 Kotlin 里必须走类名限定（Emotion.of），裸调 of 或依赖 import 都不进作用域。
// 这里包一层顶层函数，调用点不写类名也不会再炸，且 null / 大小写 / 中文标记一并吃掉。
fun emotionOf(key: String?): Emotion =
    Emotion.values().firstOrNull { it.key.equals(key?.trim()?.lowercase()) } ?: Emotion.NEUTRAL

/**
 * 情绪 → 语音参数映射（2026-12-12 道友：要带感情的语音）。
 *
 * 为什么单独一个类：情绪判断和引擎实现必须解耦。引擎只认 speakerId/speed，
 * 「开心说多快、要不要停顿」是产品策略，会随听感反复调，不该混进 native 封装。
 *
 * 现状与边界（如实说）：
 *  - 离线 vits 是逐字合成，感情只能靠**三个物理量**模拟：语速、句内停顿、响度。
 *  - 2026-12-12 s33 实测结论：**音色不随情绪变**。换 speaker 会让一段话像换了个人
 *    （道友原话「一句话有男声也有女声」），所以 speaker 只由 UI 选，情绪只动韵律。
 *  - 这三样能做出「有起伏的说话」，但做不到真人那种笑出来、叹气。
 *  - 要做真情绪（哭腔/笑意）得上 EmotiVoice 那类模型（VITS 声学模型 + HiFTNet 声码器 +
 *    BERT 风格编码，约 500MB、要自写推理），体积与工程量另算。
 */
enum class Emotion(val key: String, val label: String) {
    NEUTRAL("neutral", "平常"),
    HAPPY("happy", "开心"),
    SAD("sad", "低落"),
    ANGRY("angry", "不满"),
    SURPRISED("surprised", "惊讶"),
    GENTLE("gentle", "温柔");

}


/**
 * 一次合成用的语音参数。四个字段全是「不改音色就能听出情绪」的物理量：
 *  - speed：快慢（开心快、低落慢）
 *  - leadMs：句前留一拍（惊讶、不满前吸口气）
 *  - tailMs：句尾拖长（温柔、低落收得慢）
 *  - gain：响度（不满、惊讶重一点，低落轻一点）
 * speaker = -1 表示「跟随 UI 设置」，情绪不参与音色选择。
 */
data class VoiceParams(
    val speaker: Int = -1,
    val speed: Float = 1.0f,
    val leadMs: Int = 0,
    val tailMs: Int = 0,
    val gain: Float = 1.0f,
)

object EmotionMap {
    /**
     * 情绪 → 参数。幅度原则：宁可小，不能假。
     * 语速 ±16% 以内、停顿一两百毫秒是真人情绪表达的量级；再大就成了播音腔。
     */
    /* 2026-12-12 s35 道友：「停顿不自然导致语气不自然」。
     * 实测教训：在 PCM 两端硬拼静音 = 句子之间插空拍，听起来像机器在换气，比不加更难听。
     * 静音全部归零；情绪只靠**语速**和**响度**这两个连续量表达，这两样不会造成断点。
     * 幅度再收一档：语速 ±13%，响度 ±6%，轻微但连贯。
     */
    private val MAP: Map<Emotion, VoiceParams> = mapOf(
        Emotion.NEUTRAL to VoiceParams(speed = 1.00f, gain = 1.00f),
        Emotion.HAPPY to VoiceParams(speed = 1.13f, gain = 1.04f),
        Emotion.SAD to VoiceParams(speed = 0.88f, gain = 0.94f),
        Emotion.ANGRY to VoiceParams(speed = 1.08f, gain = 1.06f),
        Emotion.SURPRISED to VoiceParams(speed = 1.14f, gain = 1.04f),
        Emotion.GENTLE to VoiceParams(speed = 0.92f, gain = 0.96f),
    )

    fun params(e: Emotion): VoiceParams = MAP[e] ?: MAP.getValue(Emotion.NEUTRAL)

    /**
     * 从一句回复里猜情绪。2026-12-12 s36 起这是**唯一主路径**：情绪标记协议已取消
     * （句首多一个字的根因就是它），情绪全靠标点/关键词判断。宁可粗一点，不让用户听到多余的字。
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
        // 2026-12-12 s36：改调顶层函数 emotionOf，不再依赖伴生对象的类名限定写法。
        return emotionOf(m.groupValues[1]) to body
    }
}

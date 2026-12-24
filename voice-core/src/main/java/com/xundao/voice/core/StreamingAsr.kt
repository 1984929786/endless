package com.xundao.voice.core

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * 流式中文识别（sherpa-onnx streaming zipformer transducer, int8）。
 *
 * 断句责任在这里，不在 VAD：
 *  - 每个采集块**全部**喂进流，包括句首那段还没被 VAD 认出来的音频；
 *  - 用 sherpa 自带的 endpoint 规则判句子结束（尾部静音 0.8s）；
 *  - 另外喂一段静音把末尾字「顶出来」，否则最后一个字的声学状态可能还没落定。
 *
 * 2026-12-06 教训：之前用 VAD.acceptWaveform 的返回值决定「喂不喂识别器」，
 * VAD 要 0.25s 才认账，于是每句话的前两个字都被丢掉。识别器的输入端必须是无损的。
 */
class StreamingAsr(modelDir: String, sampleRate: Int = 16000, hotwordsFile: String = "") {

    private val recognizer: OnlineRecognizer
    private var stream: OnlineStream
    private val sr = sampleRate

    /** 判「一句结束」的尾部静音时长。0.8s 是 sherpa 及各家给出的实用值。 */
    private var lastText = ""

    init {
        val dir = File(modelDir)
        require(dir.isDirectory) { "ASR 模型目录不存在：$modelDir" }
        val enc = File(dir, "encoder-epoch-99-avg-1.int8.onnx")
        val dec = File(dir, "decoder-epoch-99-avg-1.int8.onnx")
        val joi = File(dir, "joiner-epoch-99-avg-1.int8.onnx")
        val tok = File(dir, "tokens.txt")
        for (f in listOf(enc, dec, joi, tok)) require(f.isFile) { "缺 ASR 文件：${f.absolutePath}" }

        val bpe = File(dir, "bpe.vocab")
        // 2026-12-24 S131：bilingual-zh-en 模型是 cjkchar+bpe，热词必须配套 bpe.vocab 且
        // modelingUnit 不能空（空 → EncodeHotwords 直接 SHERPA_ONNX_EXIT(-1)，S129 点球即闪退的根因）。
        // 缺 bpe.vocab 时仍走 greedy，绝不传 hotwords。
        val useHw = hotwordsFile.isNotBlank() && bpe.isFile
        val cfg = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80, dither = 0.0f),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = enc.absolutePath,
                    decoder = dec.absolutePath,
                    joiner = joi.absolutePath
                ),
                tokens = tok.absolutePath,
                // 2026-12-08：2→1。道友实测语音引擎常驻 ~850MB，进程 RSS 1.3GB →
                // 聊久了撞手机可用内存上限(LMK 杀)。numThreads 会按线程数成倍分配 onnx 推理 arena，
                // 降 1 线程能省一块常驻内存；代价是识别稍慢(Mate40 性能够，实测影响小)。
                numThreads = 1,
                modelType = "zipformer",
                modelingUnit = if (bpe.isFile) "cjkchar+bpe" else "",
                bpeVocab = if (bpe.isFile) bpe.absolutePath else ""
            ),
            // 三条端点规则（各条独立生效，命中即判句尾）：
            //  rule1: 已识别出字 + 静音 2.4s  → 说完了（慢一点，防打断思考）
            //  rule2: 已识别出字 + 静音 1.4s  → 说完一句（2026-12-07 道友报“识别不全”，0.8s 太短、句中稍停顿就切→改 1.4s）
            //  rule3: 没识别出字 + 静音 2.4s  → 纯噪音，丢弃
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(true, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.4f, 0.0f),
                rule3 = EndpointRule(false, 2.4f, 0.0f)
            ),
            enableEndpoint = true,
            decodingMethod = if (useHw) "modified_beam_search" else "greedy_search",
            maxActivePaths = 4,
            hotwordsFile = if (useHw) hotwordsFile else "",
            hotwordsScore = if (useHw) 2.0f else 1.5f
        )
        recognizer = OnlineRecognizer(config = cfg)
        stream = recognizer.createStream()
    }

    /** 喂一块音频（16k float）。返回 true 表示识别器认为这句话结束了。 */
    fun accept(samples: FloatArray): Boolean {
        stream.acceptWaveform(samples, sampleRate = sr)
        drain()
        return recognizer.isEndpoint(stream)
    }

    /** 当前已识别文本（可能还在增长）。 */
    fun currentText(): String = recognizer.getResult(stream).text

    /**
     * 一句话结束：喂 0.4s 静音把尾字顶出来 → 解完 → 取文本 → 重置流。
     * 之所以补静音：最后一个字的特征窗口需要右邻上下文，不补会吞字。
     */
    fun finishUtterance(): String {
        val pad = FloatArray(sr * 2 / 5)   // 0.4s
        stream.acceptWaveform(pad, sampleRate = sr)
        drain()
        val t = recognizer.getResult(stream).text
        lastText = t
        stream.release()
        stream = recognizer.createStream()
        return t
    }

    /** 强行结束（用户点停）：不补静音，有多少要多少。 */
    fun finishNow(): String {
        drain()
        val t = recognizer.getResult(stream).text
        lastText = t
        stream.release()
        stream = recognizer.createStream()
        return t
    }

    fun reset() {
        stream.release()
        stream = recognizer.createStream()
        lastText = ""
    }

    fun release() {
        try { stream.release() } catch (_: Throwable) {}
        try { recognizer.release() } catch (_: Throwable) {}
    }

    private fun drain() {
        while (recognizer.isReady(stream)) recognizer.decode(stream)
    }

    companion object {
        private const val SAMPLE_RATE = 16000
    }
}

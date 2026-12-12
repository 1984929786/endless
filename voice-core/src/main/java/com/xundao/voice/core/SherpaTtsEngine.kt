package com.xundao.voice.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

/**
 * sherpa-onnx vits 离线 TTS。
 *
 * 模型目录里需要：model.onnx / tokens.txt / lexicon.txt / G_multisperaker_latest.json
 * （中文 vits 用 lexicon，不需要 espeak。配置里 isKokoro 等一律关掉。）
 *
 * 音质与速度：int8 量化在这里不可用（该模型只有 fp32），fp32 在 Mate40 Pro 上
 * 短句合成约 0.2~0.6s/句，可接受。若日后要更快可换 int8 模型，接口不变。
 */
class SherpaTtsEngine(
    private val modelDir: String,
    /** 说话人 id，-1 = 用模型默认（0）。可变：情绪映射会在播放中切音色。 */
    initialSpeakerId: Int = -1,
    /** 语速，1.0 正常。可变：情绪映射会调语速。 */
    initialSpeed: Float = 1.0f,
    /** 音量增益（道友 2026-12-07“声音比较小”）。模型输出通常偏小，乘一个系数再限幅到 [-1,1]。 */
    private val gain: Float = 2.2f,
    /** 宿主 Context（播前把媒体音量拉满用），可空 */
    private val ctx: android.content.Context? = null
) : TtsEngine {

    override val name: String = "sherpa-vits"

    // 2026-12-12：说话人与语速改为可变 + @Volatile，允许播放中切换音色/语速（情绪映射）。
    // 不重建模型（重建要重载 121MB onnx，1~2 秒，语音场景不能忍）。
    @Volatile private var speakerId: Int = initialSpeakerId
    @Volatile private var speed: Float = initialSpeed
    @Volatile private var numSpeakers: Int = 0
    // 2026-12-12 s34：情绪响度倍数（乘在基础增益上），不碰系统音量。
    @Volatile private var volScale: Float = 1.0f
    // 句前/句尾补静音毫秒数：合成后拼到样本两端，做“吸气/拖长”效果。
    @Volatile private var leadMs: Int = 0
    @Volatile private var tailMs: Int = 0

    private var tts: OfflineTts? = null
    private var track: AudioTrack? = null
    private var sampleRate = 16000
    @Volatile private var stopFlag = false
    @Volatile private var closed = false
    // 2026-12-08：某次 speak 超时（worker 卡 native 未返回）后置 true，拒绝后续合成，
    // 避免新 worker 叠加到旧 worker 上。release() 会重置，重新 init 后可用。
    @Volatile private var ttsUnstable = false
    // 2026-12-07 闪退根因：speak 每次开新线程写同一个 AudioTrack，而 stop()/release()
    // 在另一条线程 pause/flush/release 同一对象 → AudioTrack native 并发使用 SIGSEGV，
    // 进程直接死、不进 Java crash（正好对应道友「有时闪退无痕」）。
    // 一把锁把「构建 track / 写 track / stop / release」全串行化。
    private val lock = Any()

    override fun init(): Boolean = try {
        // 2026-12-08：重新 init 必须先把 closed/ttsUnstable 复位。
        // 根因：tts 是 VoiceEngineListen 里 by lazy 的单例，stop()→release() 会置 closed=true；
        // 之后同一个引擎再 init() 时 native 对象重建了，但 closed 若不复位，speakInner 第一行
        // `if (closed) return` 会让它永远不出声（道友「第二次进去不能说话」）。
        closed = false
        ttsUnstable = false
        stopFlag = false
        val dir = File(modelDir)
        // 2026-12-12：支持两代模型文件名。
        //   旧：model.onnx + G_multisperaker_latest.json（sherpa-onnx-vits-zh-ll，6 说话人）
        //   新：vits-aishell3.onnx（vits-zh-aishell3，真实多说话人女声，无 json 映射）
        // 优先级：有 vits-aishell3.onnx 就用它 —— 文件名本身就是“这批资源是 aishell3”的标志，
        // 不依赖 assets 里残留什么，避免旧 model.onnx 没被清掉时又选回旧模型。
        val model = File(dir, "vits-aishell3.onnx").takeIf { it.exists() } ?: File(dir, "model.onnx")
        val tokens = File(dir, "tokens.txt")
        val lexicon = File(dir, "lexicon.txt")
        if (!model.exists() || !tokens.exists()) {
            throw IllegalStateException("TTS 模型缺失: $modelDir")
        }
        val vits = OfflineTtsVitsModelConfig().apply {
            this.model = model.absolutePath
            this.tokens = tokens.absolutePath
            this.lexicon = lexicon.absolutePath
            this.dataDir = ""
            this.dictDir = ""
            // 2026-12-12（道友“一句话有男声也有女声”）：
            // 两个根源：① 每句断回切被独立合成，进度随机 → 一句里音高/metadata 差别很大；
            //                  ② 不同说话人的分句被分到不同 speaker（vits-zh-ll 的 json 映射不稳定）。
            // 修法：把噪声下限压低（noiseScale/noiseScaleW）→ 同一 speaker 的合成结果接近确定，
            //        不再“同一句里随机变声”；音色差异完全由 speaker 控制。
            // 音质代价：略干一点，但比“忽男忽女”可接受。
            this.noiseScale = 0.25f
            this.noiseScaleW = 0.4f
            this.lengthScale = 1.0f
        }
        val mc = OfflineTtsModelConfig().apply {
            this.vits = vits
            // 2026-12-08：TTS 2→1 线程，省 onnx arena 常驻内存（治聊着聊着闪退）。
            // 短句合成稍慢一点，但保住音色、保内存。
            this.numThreads = 1
            this.debug = false
            this.provider = "cpu"
        }
        val cfg = OfflineTtsConfig().apply {
            this.model = mc
            this.ruleFsts = ""
            this.ruleFars = ""
            this.maxNumSentences = 1
        }
        val t = OfflineTts(null, cfg)   // assetManager 用不上，传 null 在多数版本可接受；
        // 若某版本要求非空，改传宿主 ApplicationContext.assets 的封装（见 TtsFactory 注释）
        tts = t
        sampleRate = t.sampleRate()
        // 2026-12-12：读模型真实说话人数，避免 UI 列出不存在的音色、
        // 也避免把 speakerId 传超出范围导致 native 抛异常。
        numSpeakers = try { t.numSpeakers() } catch (_: Throwable) { 0 }
        android.util.Log.i("SherpaTts", "模型说话人数=$numSpeakers，当前 speaker=${normalizedSpeaker()}")
        // 超范围就当默认，避免一开局就合成失败
        if (speakerId >= numSpeakers && numSpeakers > 0) {
            android.util.Log.w("SherpaTts", "speakerId=$speakerId 超出范围(0..${numSpeakers - 1})，回落 0")
            speakerId = 0
        }
        track = buildTrack(sampleRate)
        true
    } catch (e: Throwable) {
        android.util.Log.w("SherpaTts", "init 失败: ${e.message}")
        releaseNative()
        false
    }

    private fun buildTrack(sr: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val buf = if (minBuf > 0) maxOf(minBuf, sr / 2 * 2) else sr / 2 * 2
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(buf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    override fun speak(text: String) {
        // 2026-12-06：native 合成 / AudioTrack.write 都可能无声卡死（道友实测卡在「在说话」）。
        // 外层包一个带超时的监视线程：超时就 stop() + 报错，绝不让调用方永远挂着。
        val t0 = System.currentTimeMillis()
        var err: Throwable? = null
        val worker = Thread({ try { speakInner(text) } catch (t: Throwable) { err = t } }, "tts-speak")
        worker.start()
        val budgetMs = 8000L + text.length * 300L   // 8s 起步，按字数加（约 0.3s/字很宽裕）
        worker.join(budgetMs)
        if (worker.isAlive) {
            // 2026-12-08：超时后 worker 还卡在 native generate()/AudioTrack.write（持 lock）。
            // 原代码直接 throw → caller(speakQ) 接着跑下一句 → 新 worker 开 speakInner 等 lock
            // → 旧 worker 永不返回 → speakQ 持续堆积卡死；更坑的是随后 destroy→release()
            // 也要 lock，若 native 已坏，AudioTrack.write 写已释放的 track → SIGSEGV（闪退无 Java 栈）。
            // 修法：标记引擎不稳定，发 stop 让 speakInner 尽快 break；不在这里 throw 给 caller
            // （caller 会继续下一句造成叠加）。改为返回，让上层看 unstable 停止后续合成。
            android.util.Log.w("SherpaTts", "播放超时 " + budgetMs + "ms，标记不稳定并停止：" + text.take(20))
            ttsUnstable = true
            try { stop() } catch (_: Throwable) {}
            throw IllegalStateException("TTS 播放超时 " + (budgetMs / 1000) + "s（字数 " + text.length + "）")
        }
        android.util.Log.i("SherpaTts", "speak 总耗时 " + (System.currentTimeMillis() - t0) + "ms")
        err?.let { throw it }
    }

    private fun speakInner(text: String) {
        // 整个合成+写入全程持锁：防止 stop/release 在另一线程改同一 AudioTrack。
        synchronized(lock) {
            if (ttsUnstable) throw IllegalStateException("TTS 已不稳定，拒绝合成")
            val t = tts ?: throw IllegalStateException("TTS 未初始化")
            if (closed) return
            stopFlag = false
            val audio = t.generate(text, normalizedSpeaker(), speed)
            val rawSamples = audio.samples
            if (rawSamples == null || rawSamples.isEmpty()) return
            // 2026-12-12 s34（情绪韵律）：句前/句尾补静音。
            // 为什么在样本层做而不是 Thread.sleep：sleep 期间 AudioTrack 是停止的，
            // 下一句会重新触发起播延迟，听感像“卡了一下”；拼进样本里则是一段自然的静默。
            val sr0 = audio.sampleRate
            val leadN = (leadMs * sr0 / 1000).coerceAtLeast(0)
            val tailN = (tailMs * sr0 / 1000).coerceAtLeast(0)
            val samples = if (leadN + tailN == 0) rawSamples else {
                val out = FloatArray(leadN + rawSamples.size + tailN)
                System.arraycopy(rawSamples, 0, out, leadN, rawSamples.size)
                out
            }
            val effGain = gain * volScale
            val sr = audio.sampleRate
            if (samples.size == 0) return
            if (sr != sampleRate) {
                sampleRate = sr
                try { track?.release() } catch (_: Throwable) {}
                track = buildTrack(sr)
            }
            val at = track ?: return
            if (at.state != AudioTrack.STATE_INITIALIZED) {
                android.util.Log.w("SherpaTts", "AudioTrack state=${at.state}，重建")
                try { track?.release() } catch (_: Throwable) {}
                track = buildTrack(sampleRate)
            }
            val at2 = track ?: return
            // 2026-12-09 s26：道友报「每次打开自动把音量调到最高」。
            // 根因：旧代码每次合成前无条件 setStreamVolume(STREAM_MUSIC, max)，把用户音量硬拉满。
            // 改为：绝不覆盖用户音量；只在音量恰为 0（静音）时提到 60%，避免「没声音以为坏了」。
            ctx?.let { c ->
                try {
                    val am = c.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
                    val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (cur <= 0) {
                        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val target = Math.max(1, Math.round(max * 0.6f))
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    }
                } catch (_: Throwable) {}
            }
            val playRet = at2.play()
            android.util.Log.i("SherpaTts", "开始播：${samples.size} 样本 @ ${sr}Hz，play()=$playRet")
            var i = 0
            val pcm = FloatArray(sr / 10)
            var n = 0
            while (i < samples.size) {
                if (stopFlag || closed) break
                n = minOf(pcm.size, samples.size - i)
                System.arraycopy(samples, i, pcm, 0, n)
                i += n
                val bytes = ByteArray(n * 2)
                for (k in 0 until n) {
                    val v = (pcm[k] * effGain).coerceIn(-1f, 1f) * 32767f
                    val iv = v.toInt()
                    bytes[k * 2] = (iv and 0xFF).toByte()
                    bytes[k * 2 + 1] = ((iv shr 8) and 0xFF).toByte()
                }
                val wrote = at2.write(bytes, 0, bytes.size)
                if (wrote <= 0) {
                    android.util.Log.w("SherpaTts", "write 返回 $wrote（at.state=${at2.state}），中止本轮播放")
                    break
                }
            }
            try { at2.stop() } catch (_: Throwable) {}
            android.util.Log.i("SherpaTts", "播完，共 $i/${samples.size} 样本")
            if (stopFlag) throw InterruptedException("tts stopped")
        }
    }

    override fun setVolumeScale(v: Float) {
        volScale = v.coerceIn(0.5f, 1.5f)
    }

    /**
     * 2026-12-12 s34：设句前/句尾静音（毫秒）。情绪韵律用，语速不变的额外表达手段。
     */
    fun setPauses(lead: Int, tail: Int) {
        leadMs = lead.coerceIn(0, 800)
        tailMs = tail.coerceIn(0, 800)
    }

    override fun stop() {
        // 只设标志：正在写的 speakInner 会在下个 100ms 块看到它主动 break，
        // 绝不在另线程 write 时 pause/flush 同一 AudioTrack（那是闪退根因）。
        stopFlag = true
    }

    /**
     * 2026-12-12：真正生效的音色切换（旧版声明了接口但从未重写，见 TtsEngine.setSpeaker 注释）。
     * 只改一个字段，下次 generate() 就用新说话人；已在播的那句不受影响（不打断）。
     * 不持锁 —— 故意如此：持锁会和正在跑的 speakInner（持锁写 AudioTrack）互等，切个音色把播放卡住。
     */
    override fun setSpeaker(id: Int) {
        val n = numSpeakers
        val v = if (n > 0) id.coerceIn(0, n - 1) else id
        if (v != speakerId) {
            android.util.Log.i("SherpaTts", "切音色 speakerId=$v（模型共 $n 个）")
            speakerId = v
        }
    }

    override fun currentSpeaker(): Int = normalizedSpeaker()

    /** 情绪映射用语速：限幅到 [0.5, 2.0]，超出担心音质炸。 */
    override fun setSpeed(s: Float) {
        val v = s.coerceIn(0.5f, 2.0f)
        if (v != speed) {
            android.util.Log.i("SherpaTts", "切语速 speed=$v")
            speed = v
        }
    }

    /** -1 → 0；超出模型范围 → 0。给 generate() 用的安全值。 */
    private fun normalizedSpeaker(): Int {
        val n = numSpeakers
        return if (speakerId < 0) 0 else if (n > 0) speakerId.coerceAtMost(n - 1) else speakerId
    }

    override fun release() {
        synchronized(lock) {
            closed = true
            stopFlag = true
            ttsUnstable = false
            try { track?.stop() } catch (_: Throwable) {}
            try { track?.release() } catch (_: Throwable) {}
            track = null
            releaseNative()
        }
    }

    private fun releaseNative() {
        try { tts?.release() } catch (_: Throwable) {}
        tts = null
    }
}

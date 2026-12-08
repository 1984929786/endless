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
    /** 说话人 id，-1 = 用模型默认 */
    private val speakerId: Int = -1,
    /** 语速，1.0 正常 */
    private val speed: Float = 1.0f,
    /** 音量增益（道友 2026-12-07“声音比较小”）。模型输出通常偏小，乘一个系数再限幅到 [-1,1]。 */
    private val gain: Float = 2.2f,
    /** 宿主 Context（播前把媒体音量拉满用），可空 */
    private val ctx: android.content.Context? = null
) : TtsEngine {

    override val name: String = "sherpa-vits"

    private var tts: OfflineTts? = null
    private var track: AudioTrack? = null
    private var sampleRate = 16000
    @Volatile private var stopFlag = false
    @Volatile private var closed = false
    // 2026-12-07 闪退根因：speak 每次开新线程写同一个 AudioTrack，而 stop()/release()
    // 在另一条线程 pause/flush/release 同一对象 → AudioTrack native 并发使用 SIGSEGV，
    // 进程直接死、不进 Java crash（正好对应道友「有时闪退无痕」）。
    // 一把锁把「构建 track / 写 track / stop / release」全串行化。
    private val lock = Any()

    override fun init(): Boolean = try {
        val dir = File(modelDir)
        val model = File(dir, "model.onnx")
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
            this.noiseScale = 0.667f
            this.noiseScaleW = 0.8f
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
            android.util.Log.w("SherpaTts", "播放超时 " + budgetMs + "ms，强制停止：" + text.take(20))
            try { stop() } catch (_: Throwable) {}
            throw IllegalStateException("TTS 播放超时 " + (budgetMs / 1000) + "s（字数 " + text.length + "）")
        }
        android.util.Log.i("SherpaTts", "speak 总耗时 " + (System.currentTimeMillis() - t0) + "ms")
        err?.let { throw it }
    }

    private fun speakInner(text: String) {
        // 整个合成+写入全程持锁：防止 stop/release 在另一线程改同一 AudioTrack。
        synchronized(lock) {
            val t = tts ?: throw IllegalStateException("TTS 未初始化")
            if (closed) return
            stopFlag = false
            val audio = if (speakerId >= 0) t.generate(text, speakerId, speed)
                        else t.generate(text, 0, speed)
            val samples = audio.samples
            val sr = audio.sampleRate
            if (samples == null || samples.isEmpty()) return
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
            ctx?.let { c ->
                try {
                    val am = c.getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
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
                    val v = (pcm[k] * gain).coerceIn(-1f, 1f) * 32767f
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

    override fun stop() {
        // 只设标志：正在写的 speakInner 会在下个 100ms 块看到它主动 break，
        // 绝不在另线程 write 时 pause/flush 同一 AudioTrack（那是闪退根因）。
        stopFlag = true
    }

    override fun release() {
        synchronized(lock) {
            closed = true
            stopFlag = true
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

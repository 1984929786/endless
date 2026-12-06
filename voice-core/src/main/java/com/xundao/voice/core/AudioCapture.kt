package com.xundao.voice.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.os.Build
import android.util.Log

/**
 * 麦克风采集：AudioRecord → float[] 分块 → 回调。
 *
 * 阶段 D 起这四件事都归本类管（之前分散在引擎里，或者干脆没做）：
 *
 * 1. **回声消除**：采集源用 VOICE_COMMUNICATION（通话通路，系统会把播放声从录音里减掉），
 *    再显式请求 AcousticEchoCanceler 增强。华为机器上系统 AEC 由 lib_hiecho.so 提供
 *    （/vendor/etc/audio_effects.xml 里有 aec 声明）。不可用时降级，由引擎那层继续用「丢样本」兜底。
 *
 * 2. **音频焦点**：要说话就请求 AUDIOFOCUS_GAIN_TRANSIENT（短时独占），
 *    这会让正在放的音乐让路。用完必须 abandon，否则别人的播放器一直哑着。
 *
 * 3. **采集**：VOICE_COMMUNICATION + 16k 单声道 + 512 帧。
 *
 * 4. **静音开关**：muted=true 时读到的数据直接丢（给 TTS 播放期用的最后保险，
 *    AEC 生效时其实用不上）。
 *
 * 线程模型：start() 起一个专属线程 read 循环，stop() 用 volatile 标志 + join 退出。
 */
class AudioCapture(
    private val appContext: Context,
    private val sampleRate: Int,
    private val blockFrames: Int = 512,
    private val onSamples: (FloatArray) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    /** 是否尝试启用系统 AEC（调试时可关掉对比效果）。 */
    private val enableAec: Boolean = true
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var agc: AutomaticGainControl? = null
    private var focusRequest: AudioFocusRequest? = null

    /** 采集期是否静音（TTS 播放时的最后保险）。 */
    @Volatile var muted: Boolean = false

    /** AEC 是否真的启用了（给自检面板显示）。 */
    @Volatile var aecEnabled: Boolean = false
        private set

    fun start() {
        if (running) return
        running = true
        requestFocus()
        thread = Thread({ loop() }, "voice-mic").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
        releaseAec()
        abandonFocus()
    }

    val isRunning: Boolean get() = running

    /** 采集过程中临时切换 AEC（强噪声环境下可关掉试试）。 */
    fun setAecEnabled(on: Boolean) {
        val rec = recorder ?: return
        if (on) enableAecOn(rec) else releaseAec()
    }

    private fun requestFocus() {
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(true)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "请求音频焦点失败: ${t.message}")
        }
    }

    private fun abandonFocus() {
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Throwable) {}
        focusRequest = null
    }

    private fun loop() {
        val ch = android.media.AudioFormat.CHANNEL_IN_MONO
        val enc = android.media.AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, ch, enc)
        if (minBuf <= 0) {
            onError(IllegalStateException("getMinBufferSize 失败：$minBuf"))
            running = false
            return
        }
        val bufBytes = maxOf(minBuf, blockFrames * 2 * 4)
        val rec = try {
            // VOICE_COMMUNICATION：通话通路，系统在这个通路上做回声消除与降噪。
            // 之前用 VOICE_RECOGNITION（识别通路），它优先保真，不保证做 AEC。
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate, ch, enc, bufBytes
            )
        } catch (e: Throwable) {
            onError(e); running = false; return
        }
        recorder = rec
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            onError(IllegalStateException("AudioRecord 初始化失败 state=${rec.state}"))
            try { rec.release() } catch (_: Throwable) {}
            recorder = null
            running = false
            return
        }
        if (enableAec) enableAecOn(rec)

        try {
            rec.startRecording()
            val shortBuf = ShortArray(blockFrames)
            val floatBuf = FloatArray(blockFrames)
            while (running) {
                val n = rec.read(shortBuf, 0, blockFrames)
                if (n <= 0) {
                    if (n < 0) { onError(IllegalStateException("read 返回 $n")); break }
                    continue
                }
                if (muted) continue
                // PCM16 → float[-1,1]，sherpa 要这个量纲
                for (i in 0 until n) floatBuf[i] = shortBuf[i] / 32768.0f
                onSamples(if (n == blockFrames) floatBuf else floatBuf.copyOf(n))
            }
        } catch (e: Throwable) {
            onError(e)
        } finally {
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
            recorder = null
        }
    }

    /**
     * 申请系统 AEC。三种结果都要能活：
     *  - 可用且启用 → aecEnabled=true
     *  - 声明可用但 enable() 抛异常 → 记日志，靠 VOICE_COMMUNICATION 自带的
     *  - 完全不可用 → 正常继续，引擎层用「丢样本」兜底
     */
    private fun enableAecOn(rec: AudioRecord) {
        try {
            if (!AcousticEchoCanceler.isAvailable()) {
                Log.i(TAG, "系统不提供 AcousticEchoCanceler，依赖 VOICE_COMMUNICATION 通路自带处理")
                aecEnabled = false
                return
            }
            aec = AcousticEchoCanceler.create(rec.audioSessionId)
            if (aec == null) {
                Log.w(TAG, "AEC create 返回 null")
                aecEnabled = false
                return
            }
            val ok = aec!!.setEnabled(true)
            aecEnabled = aec!!.enabled
            Log.i(TAG, "AEC create=${ok} enabled=${aec!!.enabled}")
            // AGC 顺手开一下，远端音量小的时候识别率更稳
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(rec.audioSessionId)?.also {
                    try { it.enabled = true } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AEC 启用失败: ${t.message}（降级为无 AEC）")
            aecEnabled = false
            try { aec?.release() } catch (_: Throwable) {}
            aec = null
        }
    }

    private fun releaseAec() {
        try { aec?.enabled = false } catch (_: Throwable) {}
        try { aec?.release() } catch (_: Throwable) {}
        aec = null
        try { agc?.release() } catch (_: Throwable) {}
        agc = null
        aecEnabled = false
    }

    private companion object { const val TAG = "AudioCapture" }
}

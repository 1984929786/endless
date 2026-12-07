package com.xundao.voice.core

import android.content.Context
import android.util.Log
import java.io.File

/**
 * TTS 引擎工厂：优先离线 sherpa-onnx vits，失败自动降级到系统 TTS。
 *
 * 降级是硬要求 —— 语音应用没声音等于死。两条路都失败才返回错误。
 */
object TtsFactory {
    private const val TAG = "TtsFactory"

    /**
     * @param ctx 宿主 Context（系统 TTS 要用）
     * @param modelDir 离线模型目录；为空或不存在则直接走系统 TTS
     * @param preferOffline 是否优先离线（默认 true）
     */
    fun create(ctx: Context, modelDir: String, preferOffline: Boolean = true): TtsEngine {
        val failures = StringBuilder()
        if (preferOffline && modelDir.isNotBlank() && File(modelDir, "model.onnx").exists()) {
            val e = SherpaTtsEngine(modelDir, ctx = ctx)
            if (e.init()) {
                Log.i(TAG, "使用离线 TTS: sherpa-vits ($modelDir)")
                return e
            }
            failures.append("sherpa 初始化失败;")
            e.release()
        } else {
            failures.append("离线模型缺失($modelDir);")
        }
        val sys = SystemTtsEngine(ctx)
        if (sys.init()) {
            Log.w(TAG, "降级到系统 TTS。原因: $failures")
            return sys
        }
        sys.release()
        throw IllegalStateException("TTS 全部不可用: $failures 系统TTS初始化失败")
    }
}

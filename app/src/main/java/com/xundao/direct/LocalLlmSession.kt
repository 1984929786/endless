package com.xundao.direct

import android.util.Log
import androidx.annotation.Keep

/**
 * 本地模型（MNN LLM）会话的 Java 侧骨架。
 *
 * 严格镜像 MNN 官方 app/src/main/cpp/llm_mnn_jni.cpp 里的 JNI 签名
 * （Java_com_alibaba_mnnllm_android_llm_LlmSession_xxx）。为避免和 endless 的
 * 包名/server 混淆，这里换包名 com.xundao.direct，JNI 侧做一次 RegisterNatives
 * 或者用 GetMethodID 找监听器接口，不依赖类全名里的包路径。
 *
 * 推理链路：
 *   initNative(configPath, history, mergedConfigJson, configJson) -> nativePtr
 *   submitNative(nativePtr, prompt, keepHistory, listener) -> HashMap
 *   releaseNative(nativePtr)
 *
 * 失败不抛，返回 0 让上层判定。
 */
@Keep
class LocalLlmSession(private val modelId: String, private val configPath: String) {

    @Volatile
    private var ptr: Long = 0L

    @Volatile
    var lastError: String? = null
        private set

    fun isLoaded() = ptr != 0L

    /**
     * @param history  历史消息（格式："role\u0001content"），可为空
     * @param mergedConfigJson  config.json 原样内容（MNN 需要 model 结构参数）
     * @param configJson       运行期 map（is_r1 / mmap_dir / keep_history）
     */
    fun load(history: List<String>?, mergedConfigJson: String?, configJson: String?): Boolean {
        return try {
            Log.d(TAG, "initNative start modelId=$modelId")
            ptr = initNative(configPath, history, mergedConfigJson, configJson)
            if (ptr == 0L) lastError = "initNative returned 0（模型目录或 config.json 不对？）"
            ptr != 0L
        } catch (t: Throwable) {
            // 2026-12-13 s43：native 现在会把真因（哪个文件缺 / 内存不够 / json 不认）放在异常 message 里。
            // 以前这里只读 message，null 时就成了个空字符串，用户看到的永远是同一句猜的话。
            lastError = t.message ?: "${t.javaClass.simpleName}"
            Log.e(TAG, "load 失败：$lastError")
            false
        }
    }

    fun generate(prompt: String, keepHistory: Boolean, listener: GenerateProgressListener): HashMap<String, Any>? {
        if (ptr == 0L) { lastError = "not loaded"; return null }
        return try {
            submitNative(ptr, prompt, keepHistory, listener)
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            null
        }
    }

    fun reset() {
        if (ptr != 0L) try { resetNative(ptr) } catch (_: Throwable) {}
    }

    fun release() {
        if (ptr != 0L) {
            try { releaseNative(ptr) } catch (_: Throwable) {}
            ptr = 0L
        }
    }

    fun setSystemPrompt(s: String) {
        if (ptr != 0L) try { updateSystemPromptNative(ptr, s) } catch (_: Throwable) {}
    }

    fun setMaxNewTokens(n: Int) {
        if (ptr != 0L) try { updateMaxNewTokensNative(ptr, n) } catch (_: Throwable) {}
    }

    // ---- native：签名必须与 llm_mnn_jni.cpp 完全一致（类名换成 com/xundao/direct/LocalLlmSession）----
    private external fun initNative(configPath: String?, history: List<String>?, mergedConfigStr: String?, configJsonStr: String?): Long
    private external fun submitNative(instanceId: Long, prompt: String, keepHistory: Boolean, listener: GenerateProgressListener): HashMap<String, Any>
    private external fun resetNative(instanceId: Long)
    private external fun releaseNative(instanceId: Long)
    private external fun updateSystemPromptNative(llmPtr: Long, systemPrompt: String)
    private external fun updateMaxNewTokensNative(llmPtr: Long, maxNewTokens: Int)

    companion object {
        private const val TAG = "LocalLlmSession"
        @Volatile private var libOk = false
        fun loadLibrary(): String? {
            if (libOk) return null
            return try {
                System.loadLibrary("mnnllmapp")
                libOk = true
                null
            } catch (t: Throwable) {
                "${t.javaClass.simpleName}: ${t.message}"
            }
        }
    }
}

/** 与 MNN 官方 GenerateProgressListener 一致：返回 true 表示中断生成。 */
@Keep
fun interface GenerateProgressListener {
    fun onProgress(progress: String?): Boolean
}

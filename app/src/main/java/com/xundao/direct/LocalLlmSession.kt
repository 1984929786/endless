package com.xundao.direct

import android.util.Log
import androidx.annotation.Keep
import kotlin.concurrent.withLock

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

    // 2026-12-21 s65：本地模型只有一个 native 实例（keep_history），
    // 文本/语音两条链能同时进来。以前无锁 → 并发 generate 或 generate 中 release → UAF 崩溃。
    // 现在所有 native 调用串行化；取消仍由 listener 返回 true 生效（generate 返回后 reset 才能拿到锁）。
    private val lock = java.util.concurrent.locks.ReentrantLock()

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
        return lock.withLock {
            try {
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
    }

    /**
     * 2026-12-17 s59：真多轮 messages。历史以 JSON 数组传（[{"role":..,"content":..}]），
     * 由 native 直接当 ChatMessages 过 chat template（ResponseWithHistory），
     * 不再把「用户：…助手：…」拼成一段塞进单条 user 消息（那会被小模型当文本续写）。
     */
    fun generateWithHistory(prompt: String, messagesJson: String, listener: GenerateProgressListener): HashMap<String, Any>? {
        return lock.withLock {
            if (ptr == 0L) { lastError = "not loaded"; return@withLock null }
            try {
                submitWithHistoryNative(ptr, prompt, messagesJson, listener)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                null
            }
        }
    }

    /** 2026-12-23 S120：本地多模态 —— images 里的图片路径会包成 <img>path</img> 拼在本轮 user prompt 前。 */
    fun generateWithImages(prompt: String, messagesJson: String, images: Array<String>, listener: GenerateProgressListener): HashMap<String, Any>? {
        return lock.withLock {
            if (ptr == 0L) { lastError = "not loaded"; return@withLock null }
            try {
                submitWithImagesNative(ptr, prompt, messagesJson, images, listener)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                null
            }
        }
    }

    fun generate(prompt: String, keepHistory: Boolean, listener: GenerateProgressListener): HashMap<String, Any>? {
        return lock.withLock {
            if (ptr == 0L) { lastError = "not loaded"; return@withLock null }
            try {
                submitNative(ptr, prompt, keepHistory, listener)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                null
            }
        }
    }

    fun reset() {
        lock.withLock { if (ptr != 0L) try { resetNative(ptr) } catch (_: Throwable) {} }
    }

    fun release() {
        lock.withLock {
            if (ptr != 0L) {
                try { releaseNative(ptr) } catch (_: Throwable) {}
                ptr = 0L
            }
        }
    }

    fun setSystemPrompt(s: String) {
        lock.withLock { if (ptr != 0L) try { updateSystemPromptNative(ptr, s) } catch (_: Throwable) {} }
    }

    fun setMaxNewTokens(n: Int) {
        lock.withLock { if (ptr != 0L) try { updateMaxNewTokensNative(ptr, n) } catch (_: Throwable) {} }
    }

    // ---- native：签名必须与 llm_mnn_jni.cpp 完全一致（类名换成 com/xundao/direct/LocalLlmSession）----
    private external fun initNative(configPath: String?, history: List<String>?, mergedConfigStr: String?, configJsonStr: String?): Long
    private external fun submitNative(instanceId: Long, prompt: String, keepHistory: Boolean, listener: GenerateProgressListener): HashMap<String, Any>
    private external fun resetNative(instanceId: Long)
    private external fun releaseNative(instanceId: Long)
    private external fun updateSystemPromptNative(llmPtr: Long, systemPrompt: String)
    private external fun updateMaxNewTokensNative(llmPtr: Long, maxNewTokens: Int)
    private external fun submitWithHistoryNative(instanceId: Long, prompt: String, messagesJson: String, listener: GenerateProgressListener): HashMap<String, Any>
    private external fun submitWithImagesNative(instanceId: Long, prompt: String, messagesJson: String, images: Array<String>, listener: GenerateProgressListener): HashMap<String, Any>

    companion object {
        private const val TAG = "LocalLlmSession"
        @Volatile private var libOk = false

        // 2026-12-14 s51：问题不能只报「No implementation found」。
        // 那个报错把三件事揉成了一句：①so 没加载上 ②so 加载了但 JNI_OnLoad 没跑 ③注册表没盖到这个方法。
        // 这里把三步分开探，每一步都给客观结果，并附上构建期生成的 jni_report.txt。
        @Volatile var lastLoadTrace: String? = null
            private set

        fun loadLibrary(): String? {
            if (libOk) return null
            val trace = StringBuilder()
            // MNN 引擎 so 的 NEEDED 含 libMNN/libMNN_Express，它们自己又依赖 libc++_ndkstl。
            // Android 的 linker 从 API 24 起不再传递性解析 loadLibrary 的依赖，
            // 所以按依赖顺序显式预加载；失败也不算致命（主 so 加载时会再试一次）。
            for (dep in listOf("c++_ndkstl", "MNN", "MNN_Express")) {
                try {
                    System.loadLibrary(dep)
                    trace.append("load ").append(dep).append(": ok\n")
                } catch (t: Throwable) {
                    trace.append("load ").append(dep).append(": ").append(t.javaClass.simpleName).append(' ')
                        .append((t.message ?: "").take(160)).append('\n')
                }
            }
            val err = try {
                System.loadLibrary("mnnllmapp")
                libOk = true
                trace.append("load mnnllmapp: ok\n")
                trace.append("report:\n").append(buildAssetReport())
                lastLoadTrace = trace.toString()
                null
            } catch (t: Throwable) {
                trace.append("load mnnllmapp: ").append(t.javaClass.simpleName).append(' ')
                    .append(t.message ?: "").append('\n')
                trace.append("report:\n").append(buildAssetReport())
                lastLoadTrace = trace.toString()
                "${t.javaClass.simpleName}: ${t.message}\n===== 加载跟踪 =====\n" + lastLoadTrace
            }
            return err
        }

        /** 读构建期写进 assets 的 JNI 事实（哪个 so 导出 JNI_OnLoad / 本地方法）。读不到返回提示。 */
        private fun buildAssetReport(): String {
            val cp = LocalLlmSession::class.java.classLoader ?: return "(classLoader 为 null)"
            return try {
                val ins = cp.getResourceAsStream("node_dir/jni_report.txt") ?: return "(无 jni_report.txt，旧包)"
                ins.bufferedReader().use { it.readText() }.ifBlank { "(jni_report.txt 为空)" }
            } catch (t: Throwable) {
                "(读 jni_report.txt 失败: ${t.message})"
            }
        }
    }
}

/** 与 MNN 官方 GenerateProgressListener 一致：返回 true 表示中断生成。 */
@Keep
fun interface GenerateProgressListener {
    fun onProgress(progress: String?): Boolean
}

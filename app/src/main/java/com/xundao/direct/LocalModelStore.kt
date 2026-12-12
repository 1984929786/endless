package com.xundao.direct

import android.content.Context
import android.util.Log
import com.xundao.voice.core.CancelHandle
import com.xundao.voice.core.LlmStream
import com.xundao.voice.core.VOICE_SYSTEM_PROMPT
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地模型（MNN）落地：模型仓库 + 下载 + 推理流。
 *
 * 设计要点（2026-12-12）：
 * - 模型文件放 App 私有目录 filesDir/llm/<id>/，不进 APK（APK 已 596MB）。
 * - 下载走 ModelScope（国内直连，HuggingFace 在本机不通），支持断点续传（Range）。
 * - 推理接 voice-core 的 LlmStream 接口，跟 GatewayLlmStream 互换，VoiceController 不用改逻辑。
 * - 一模型一 session，常驻内存；切换时 release。
 */
object LocalModelStore {

    private const val TAG = "LocalModel"

    /** 内置可选模型。只放「中文可用 + 手机扛得住」的，体积按下载量排序。 */
    data class Entry(val id: String, val name: String, val note: String, val bytes: Long, val files: List<String>)

    val CATALOG: List<Entry> = listOf(
        Entry(
            id = "Qwen3-0.6B-MNN", name = "Qwen3 0.6B", note = "中文最稳，推荐（约 400MB）",
            bytes = 419_000_000L,
            files = listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.json", "llm.mnn.weight", "tokenizer.mtok")
        ),
        Entry(
            id = "MiniCPM4-0.5B-MNN", name = "MiniCPM4 0.5B", note = "中文好、更小（约 297MB）",
            bytes = 311_000_000L,
            files = listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.json", "llm.mnn.weight", "tokenizer.mtok")
        ),
        Entry(
            id = "gemma-3-270m-it-MNN", name = "Gemma3 270M", note = "最小最快，中文一般（约 294MB）",
            bytes = 308_000_000L,
            files = listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.json", "llm.mnn.weight", "tokenizer.mtok")
        )
    )

    private fun root(ctx: Context) = File(ctx.filesDir, "llm")
    fun dir(ctx: Context, id: String) = File(root(ctx), id)

    fun isReady(ctx: Context, id: String): Boolean {
        val d = dir(ctx, id)
        return File(d, "config.json").exists() && File(d, "llm.mnn").exists() &&
            File(d, "llm.mnn.weight").exists() && File(d, "tokenizer.mtok").exists()
    }

    fun installedBytes(ctx: Context, id: String): Long {
        val d = dir(ctx, id)
        if (!d.exists()) return 0
        return d.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0
    }

    fun remove(ctx: Context, id: String): Boolean = try {
        dir(ctx, id).deleteRecursively()
    } catch (t: Throwable) { false }

    // ---------------- 下载 ----------------

    private const val MS_HOST = "modelscope.cn"

    /** 断点续传下载单个文件。返回 true 表示完整。 */
    private fun fetchFile(ctx: Context, id: String, name: String, onBytes: (Long) -> Unit): Boolean {
        val dest = File(dir(ctx, id), name)
        dest.parentFile?.mkdirs()
        var have = if (dest.exists()) dest.length() else 0L
        // ModelScope 文件接口：/api/v1/models/{repo}/repo?Revision=master&FilePath={name}
        val urlStr = "https://$MS_HOST/api/v1/models/MNN/$id/repo?Revision=master&FilePath=$name"
        var attempt = 0
        while (attempt < 4) {
            attempt++
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
                val code = conn.responseCode
                val append = code == 206
                if (code != 200 && code != 206) {
                    Log.w(TAG, "HTTP $code for $name (have=$have)")
                    if (code in 400..499) return false
                    continue
                }
                val total = conn.contentLengthLong.let { if (append) it + have else it }
                conn.inputStream.use { ins ->
                    FileOutputStream(dest, append).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            read += n
                            onBytes(n.toLong())
                        }
                    }
                }
                val now = dest.length()
                if (total > 0 && now < total) {
                    Log.w(TAG, "$name 不完整 $now/$total，重试")
                    have = now
                    continue
                }
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "下载 $name 出错: ${t.message}")
                have = if (dest.exists()) dest.length() else 0L
            } finally {
                try { conn.disconnect() } catch (_: Throwable) {}
            }
        }
        return false
    }

    /**
     * 下载整模型。阻塞调用（调用方放线程池）。
     * @param onProgress (已下载字节, 总字节, 当前文件)
     */
    fun download(ctx: Context, id: String, entry: Entry?, onProgress: (Long, Long, String) -> Unit): Boolean {
        val e = entry ?: CATALOG.firstOrNull { it.id == id } ?: return false
        dir(ctx, id).mkdirs()
        for (name in e.files) {
            val ok = fetchFile(ctx, id, name) { n -> onProgress(installedBytes(ctx, id), e.bytes, name) }
            if (!ok) {
                Log.w(TAG, "下载失败: $id/$name")
                return false
            }
        }
        return isReady(ctx, id)
    }

    // ---------------- 推理 ----------------

    @Volatile private var cachedId: String? = null
    @Volatile private var cachedSession: LocalLlmSession? = null

    fun session(ctx: Context, id: String): LocalLlmSession? {
        cachedSession?.let { if (cachedId == id && it.isLoaded()) return it }
        cachedSession?.release()
        cachedSession = null
        cachedId = null
        val libErr = LocalLlmSession.loadLibrary()
        if (libErr != null) {
            Log.e(TAG, "loadLibrary 失败: $libErr")
            return null
        }
        val d = dir(ctx, id)
        if (!isReady(ctx, id)) {
            Log.e(TAG, "模型未就绪: $id")
            return null
        }
        // mergedConfig = llm_config.json（模型结构参数），configJson = config.json（运行参数）
        val llmConfig = try { File(d, "llm_config.json").readText() } catch (t: Throwable) { "{}" }
        val runConfig = try {
            val o = JSONObject(File(d, "config.json").readText())
            o.put("is_r1", false)
            o.put("keep_history", true)
            o.put("system_prompt", VOICE_SYSTEM_PROMPT)
            o.put("max_new_tokens", 512)
            o.toString()
        } catch (t: Throwable) {
            JSONObject().put("system_prompt", VOICE_SYSTEM_PROMPT).put("max_new_tokens", 512).toString()
        }
        val s = LocalLlmSession(id, d.absolutePath)
        val ok = s.load(null, llmConfig, runConfig)
        if (!ok) {
            Log.e(TAG, "load 失败: ${s.lastError}")
            s.release()
            return null
        }
        cachedSession = s
        cachedId = id
        return s
    }

    fun releaseCurrent() {
        cachedSession?.release()
        cachedSession = null
        cachedId = null
    }
}

/**
 * 把本地模型接成 voice-core 的 LlmStream —— 与 GatewayLlmStream 完全互换。
 * 先在后台线程把模型加载完，再逐块吐字。
 */
class LocalLlmStream(
    private val ctx: Context,
    private val modelId: String
) : LlmStream {

    private companion object { const val TAG = "LocalLlmStream" }

    private val cancelled = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null

    override fun send(
        text: String,
        onChunk: (String) -> Unit,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): CancelHandle {
        cancelled.set(false)
        val t = Thread {
            // 2026-12-12 CI：原本在 Thread{} 里直接 `return` → "'return' is not allowed here"
            // （Thread 的 lambda 不是 inline，不能 non-local return）。改成带标签的 run 块。
            // 另外 session() 返回可空，val 局部变量在判空后才能 smart cast。
            run job@{
            try {
                val s = LocalModelStore.session(ctx, modelId)
                if (s == null) {
                    onError(IllegalStateException("本地模型未就绪：请先在「添加模型 → 本机运行」里下载"))
                    return@job
                }
                s.setMaxNewTokens(512)
                s.setSystemPrompt(VOICE_SYSTEM_PROMPT)
                val sb = StringBuilder()
                s.generate(text, false) { chunk ->
                    if (cancelled.get()) {
                        true
                    } else {
                        if (!chunk.isNullOrEmpty()) {
                            sb.append(chunk)
                            onChunk(chunk)
                        }
                        false
                    }
                }
                if (cancelled.get()) onError(Throwable("cancelled")) else onDone()
            } catch (t2: Throwable) {
                if (cancelled.get()) onError(Throwable("cancelled")) else onError(t2)
            }
            }
        }
        t.name = "local-llm"
        worker = t
        t.isDaemon = true
        t.start()
        return object : CancelHandle {
            override fun cancel() {
                cancelled.set(true)
                LocalModelStore.session(ctx, modelId)?.reset()
            }
        }
    }
}

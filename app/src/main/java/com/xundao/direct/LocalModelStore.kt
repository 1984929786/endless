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
        // 2026-12-23 S113（道友定：0.8B 不行就换更好的）：默认改用 Qwen3.5 2B。
        // 同一系列同构（llm_config.json model_type=qwen3_5，is_visual=true），libllm.so 已支持 tokenizer_file。
        // 实测仓库清单 8 个文件 / 1.27GB（权重 1.06GB + visual 0.20GB）。
        Entry(
            id = "Qwen3.5-2B-MNN", name = "Qwen3.5 2B", note = "推荐 · 脑子够用 · 约 1.2GB",
            bytes = 1_271_698_484L,
            files = listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.json", "llm.mnn.weight",
                "tokenizer.mtok", "visual.mnn", "visual.mnn.weight")
        ),
        // 2026-12-21 s66：轻量备选，保住；内存吃紧时可以退回去。
        Entry(
            id = "Qwen3.5-0.8B-MNN", name = "Qwen3.5 0.8B", note = "轻量备选 · 约 550MB",
            bytes = 547_648_308L,
            files = listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.json", "llm.mnn.weight",
                "tokenizer.txt", "visual.mnn", "visual.mnn.weight")
        )
    )

    /** 2026-12-21 s66：只留 CATALOG 里的模型，其它旧内置模型目录删掉释放空间。 */
    fun cleanupLegacy(ctx: Context) {
        try {
            val keep = CATALOG.map { it.id }.toSet()
            root(ctx).listFiles()?.forEach { f ->
                if (f.isDirectory && !keep.contains(f.name)) {
                    com.xundao.yongwuzhijing.Boot.trace(ctx, "清理旧内置模型 " + f.name)
                    f.deleteRecursively()
                }
            }
        } catch (_: Throwable) {}
    }

    /**
     * 下载前先探文件清单（2026-12-13 s43）：
     * 以前 CATALOG 里写死 6 个文件名，但 MNN 各模型的仓库实际文件名/数量不完全一样 ——
     * 少下一个文件，加载就失败，而界面还报「下载完成」。现在用 ModelScope 的仓库目录接口
     * 拿真实文件列表，只下这一模型真正需要的，下完按总字节数对账。
     */
    /**
     * 只保留模型真正需要的文件（2026-12-13 s45）。
     * 以前把仓库里的 README/LICENSE/.gitattributes/refresh_metadata 也照单全下，
     * 既浪费流量，也把“文件数”搞得不一致（MiniCPM4 根本没有 llm.mnn.json）。
     */
    private fun isModelFile(p: String, id: String): Boolean {
        val n = p.substringAfterLast('/')
        return when {
            n == "config.json" || n == "llm_config.json" -> true
            n == "llm.mnn" || n == "llm.mnn.weight" || n == "llm.mnn.json" -> true
            n == "embeddings_int4.bin" || n == "embeddings_bf16.bin" -> true
            n == "visual.mnn" || n == "visual.mnn.weight" -> true
            n.startsWith("tokenizer") -> true
            else -> false
        }
    }

    fun remoteFiles(id: String): List<Pair<String, Long>>? {
        // 2026-12-13 s45：URL 之前写成了 /api/v1/models/MNN/<id>/repo/files —— 实际路径是
        // /api/v1/models/<namespace>/<name>/repo/files，多了一层 models/，永远 404，
        // 于是 remoteFiles 永远返回 null、回退到写死的 6 个名字（还漏了配置/子目录）。
        // Recursive=false：拿根目录平铺列表，Path 就是文件名，落盘位置才对。
        val urlStr = "https://$MS_HOST/api/v1/models/MNN/$id/repo/files?Revision=master&Recursive=false"
        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            val txt = conn.inputStream.bufferedReader().readText()
            val o = JSONObject(txt)
            val data = o.optJSONObject("Data") ?: o
            val arr = data.optJSONArray("Files") ?: return null
            val out = ArrayList<Pair<String, Long>>()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                if (f.optString("Type") == "tree") continue
                val p = f.optString("Path")
                if (p.isBlank() || !isModelFile(p, id)) continue
                out.add(p to f.optLong("Size", 0L))
            }
            if (out.isEmpty()) null else out
        } catch (t: Throwable) {
            Log.w(TAG, "列远程文件失败 $id: ${t.message}")
            null
        }
    }

    private fun root(ctx: Context) = File(ctx.filesDir, "llm")

    /**
     * 结构参数兜底（2026-12-13 s43）。模型目录里没有 llm_config.json 时，MNN createLLM 直接失败。
     * 有真文件就用真文件，这个只防止「文件不全 = 加载失败一条死路」。
     */
    private fun fallbackLlmConfig(): String {
        // 2026-12-13 s45：旧版本这里写的是 hid_size / num_head / num_kvhead / max_context —— 全是猜的，
        // Qwen3 官方 llm_config.json 里根本没有这些 key。用真实导出字段（从 ModelScope 拿的实测值）。
        val o = JSONObject()
        o.put("model_type", "qwen3")
        o.put("hidden_size", 1024)
        o.put("layer_nums", 28)
        o.put("attention_mask", "float")
        o.put("attention_type", "full")
        o.put("is_mrope", false)
        o.put("max_position_embeddings", 40960)
        o.put("attn_scale", 0.08838834764831845)
        return o.toString()
    }
    fun dir(ctx: Context, id: String) = File(root(ctx), id)

    /** 2026-12-13 s47：nativeLibraryDir（系统已解压的 .so 目录），给 MNN 解析依赖用 */
    fun libDir(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir)

    fun isReady(ctx: Context, id: String): Boolean {
        val d = dir(ctx, id)
        // 2026-12-13 s45：以前只查 4 个文件，漏了 llm_config.json（模型结构）和 tokenizer。
        // 少任一一个，MNN 加载都会失败，而界面早就报了“已下载”——这是「文件不完整」的真正来源。
        val need = listOf("config.json", "llm_config.json", "llm.mnn", "llm.mnn.weight")
        if (need.any { !File(d, it).exists() }) return false
        if (!File(d, "tokenizer.mtok").exists() && !File(d, "tokenizer.txt").exists()) return false
        // 2026-12-17 s58：MiniCPM5 这类模型有单独的 embedding 文件（config.json 里指名 embedding_file，
        // 如 embeddings_int4.bin）。缺它 MNN 加载 DiskEmbedding 会直接失败。
        try {
            val cfg = JSONObject(File(d, "config.json").readText())
            val ef = cfg.optString("embedding_file", "")
            if (ef.isNotBlank() && !File(d, ef).exists()) return false
        } catch (_: Throwable) {}
        // 2026-12-21 s66：多模态模型（Qwen3.5 带 is_visual=true）缺 visual.* 加载会失败
        try {
            val lc = JSONObject(File(d, "llm_config.json").readText())
            if (lc.optBoolean("is_visual", false) &&
                (!File(d, "visual.mnn").exists() || !File(d, "visual.mnn.weight").exists())) return false
        } catch (_: Throwable) {}
        // 权重文件必须是有内容的（0 字节 / 下载中断会留下空文件）
        val wLen = File(d, "llm.mnn.weight").length()
        if (wLen <= 1_000_000L) return false
        // 2026-12-21 s65e：原来只查 >1MB —— 下到 31MB/311MB 的残包也当「已下载」，
        // 道友点它当模型用，模型吐出一个「—」（输入 376 词 / 输出 5 词）。
        // 先看 .manifest.json（下载时按仓库清单写的每个文件字节数）— 有就逐文件精确核对。
        val mf = File(d, ".manifest.json")
        if (mf.exists()) {
            try {
                val files = JSONObject(mf.readText()).optJSONObject("files")
                if (files != null && files.length() > 0) {
                    val ks = files.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        val sz = files.optLong(k, 0L)
                        val f = File(d, k)
                        if (sz > 0 && (!f.exists() || f.length() != sz)) return false
                    }
                    return true
                }
            } catch (_: Throwable) {}
        }
        // 没清单（旧安装）只能用总量兜底：不到目录估算值的 90% 就不算下完。
        val e = CATALOG.firstOrNull { it.id == id }
        if (e != null && e.bytes > 0) {
            val tot = d.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
            if (tot < e.bytes * 9 / 10) return false
        }
        return true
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
    private fun fetchFile(ctx: Context, id: String, name: String, expect: Long = 0L, onBytes: (Long) -> Unit): Boolean {
        val dest = File(dir(ctx, id), name)
        dest.parentFile?.mkdirs()
        var have = if (dest.exists()) dest.length() else 0L
        // ModelScope 文件接口：/api/v1/models/{repo}/repo?Revision=master&FilePath={name}
        val urlStr = "https://$MS_HOST/api/v1/models/MNN/$id/repo?Revision=master&FilePath=$name"
        var attempt = 0
        while (attempt < 6) {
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
                    try { com.xundao.yongwuzhijing.Diag.step(ctx, "本地模型下载 HTTP $code $name 第${attempt}次") } catch (_: Throwable) {}
                    // 408/429 是限流/超时，值得重试；其它 4xx 直接放弃
                    if (code in 400..499 && code != 408 && code != 429) return false
                    Thread.sleep(800L * attempt)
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
                // 2026-12-21 s65e：服务端 chunked 没有 content-length 时 total=-1 → 以前直接 return true，
                // 下到一半的权重文件也被当完整。现在拿仓库清单里的 expect 字节数兜底比对。
                val want = if (total > 0) total else expect
                if (want > 0 && now < want) {
                    Log.w(TAG, "$name 不完整 $now/$want，重试")
                    try { com.xundao.yongwuzhijing.Diag.step(ctx, "本地模型下载不完整 $name $now/$want") } catch (_: Throwable) {}
                    have = now
                    Thread.sleep(500L * attempt)
                    continue
                }
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "下载 $name 出错: ${t.message}")
                try { com.xundao.yongwuzhijing.Diag.step(ctx, "本地模型下载出错 $name: ${t.message}") } catch (_: Throwable) {}
                have = if (dest.exists()) dest.length() else 0L
                try { Thread.sleep(600L * attempt) } catch (_: Throwable) {}
            } finally {
                try { conn.disconnect() } catch (_: Throwable) {}
            }
        }
        return false
    }

    /** 2026-12-21 s65e：正在下载的模型 id（null 表示没在下载），给 UI 区分「下载中」和「失败未下完」。 */
    @Volatile private var dlId: String? = null
    fun isDownloading(id: String): Boolean = dlId == id

    /**
     * 下载整模型。阻塞调用（调用方放线程池）。
     * @param onProgress (已下载字节, 总字节, 当前文件)
     */
    fun download(ctx: Context, id: String, entry: Entry?, onProgress: (Long, Long, String) -> Unit): Boolean {
        dlId = id
        try { return downloadInner(ctx, id, entry, onProgress) } finally { if (dlId == id) dlId = null }
    }

    private fun downloadInner(ctx: Context, id: String, entry: Entry?, onProgress: (Long, Long, String) -> Unit): Boolean {
        val e = entry ?: CATALOG.firstOrNull { it.id == id } ?: return false
        dir(ctx, id).mkdirs()
        // 2026-12-13 s43：先问仓库真实文件清单。CATALOG 里那 6 个名字是猜的，
        // 少下一个权重文件 → isReady() 过了但 load 失败，用户看到的只是「加载失败」。
        val remote = remoteFiles(id)
        val names: List<String> = if (remote != null) {
            remote.map { it.first }.filter { !it.endsWith("/") }
                // 子目录会带路径，落盘时同样带路径（fetchFile 已 mkdirs 父目录）
        } else e.files
        val total = if (remote != null) remote.sumOf { it.second } else e.bytes
        // 2026-12-21 s65e：写一份清单（每个文件应有多少字节），isReady 以后按它精确核对，
        // 不再靠「>1MB」「超过一半」这种拍脑袋的阈值。
        if (remote != null) {
            try {
                val m = JSONObject()
                for ((p, sz) in remote) m.put(p, sz)
                File(dir(ctx, id), ".manifest.json").writeText(JSONObject().put("files", m).toString())
            } catch (_: Throwable) {}
        }
        val list = names.ifEmpty { e.files }
        Log.d(TAG, "下载 $id 文件数 ${list.size} 总量 $total")
        for (name in list) {
            // 2026-12-13 s45：已存在但字节数不对的（旧版本少下的/空文件）必须重下，
            // 不能让 fetchFile 的断点续传把半截文件当成完整。
            val expect = remote?.firstOrNull { it.first == name }?.second ?: 0L
            val local = File(dir(ctx, id), name)
            if (expect > 0 && local.exists() && local.length() == expect) {
                Log.d(TAG, "跳过（已完整）$name ${local.length()}")
                onProgress(installedBytes(ctx, id), total, name)
                continue
            }
            if (local.exists() && expect > 0 && local.length() > expect) local.delete()
            val ok = fetchFile(ctx, id, name, expect) { _ -> onProgress(installedBytes(ctx, id), total, name) }
            if (!ok) {
                Log.w(TAG, "下载失败: $id/$name")
                return false
            }
        }
        // 最终对账：每一个文件的字节数都必须跟仓库一致，否则不算下完
        if (remote != null) {
            for ((p, sz) in remote) {
                val lf = File(dir(ctx, id), p)
                if (sz > 0 && (!lf.exists() || lf.length() != sz)) {
                    Log.w(TAG, "字节数不对 $p ${lf.length()}/$sz")
                    return false
                }
            }
        }
        return isReady(ctx, id)
    }

    // ---------------- 推理 ----------------

    @Volatile private var cachedId: String? = null
    @Volatile private var cachedSession: LocalLlmSession? = null

    @Synchronized
    fun session(ctx: Context, id: String): LocalLlmSession? {
        cachedSession?.let { if (cachedId == id && it.isLoaded()) return it }
        cachedSession?.release()
        cachedSession = null
        cachedId = null
        // 2026-12-13 s47（实机自检块定案）：模型 6 个文件全齐、isReady 通过，卡在
        //   dlopen failed: library "libMNN_Vulkan.so" not found (needed by libllm.so)
        // 拆 ELF 得知 libllm.so 的 NEEDED 里硬绑了 4 个插件库：
        //   libMNN_Vulkan.so / libMNN_CL.so / libMNNOpenCV.so / libMNNAudio.so
        // 它们只存在于 MNN 官方 APK，我们仓库从来没有，所以 cp 预编译 so 那一步一直是缺的。
        // 修法不去碰 MNN 编译（要交叉编整套 ARM64 kernel），而是把这 4 个同版本官方库
        // 一起放进 jniLibs（见 .github/workflows/build.yml 的 MNN 插件下载步骤）。
        // 这里仅做「缺哪个就说哪个」— 不再靠后续 UnsatisfiedLinkError 里一句 dlopen 报错去猜。
        val missLib = listOf("libMNN_Vulkan.so", "libMNN_CL.so", "libMNNOpenCV.so", "libMNNAudio.so")
            .filter { !File(libDir(ctx), it).exists() }
        if (missLib.isNotEmpty()) Log.w(TAG, "MNN 插件库缺失（将影响 dlopen）：" + missLib.joinToString(","))
        val d = dir(ctx, id)
        // 2026-12-13 s47：libllm.so 依赖四个 dlopen 插件（Vulkan/CL/OpenCV/Audio），
        // 统一从 nativeLibraryDir 找，先把它登记进 java.library.path。
        // （dlopen 优先走 LD_LIBRARY_PATH，这本就在 nativeLibraryDir —— 若仍报找不到，
        //  说明是 Android linker namespace 限制，不再靠猜，直接看 s46 自检块的原文。）
        try {
            val lp = System.getProperty("java.library.path") ?: ""
            val mine = libDir(ctx).absolutePath
            if (!lp.contains(mine)) System.setProperty("java.library.path", mine + ":" + lp)
        } catch (_: Throwable) {}
        if (!isReady(ctx, id)) {
            Log.e(TAG, "模型未就绪: $id")
            throw IllegalStateException("模型还没下完（目录 " + d.absolutePath + "）")
        }
        // mergedConfig = 模型结构参数，configJson = 运行参数
        //
        // 2026-12-13 s43（实机「本地模型加载失败」）：以前这两个都读磁盘文件，但：
        //   1. llm_config.json 读不到时喂的是 "{}" —— MNN 拿空结构加载必然失败，而且失败信息
        //      在 native 里没传出来，用户只看到一句「文件不完整或内存不够」。
        //   2. config.json 的 json 没解析直接当字符串塞给 native，native 那边 json::parse 会抛。
        // 现在：优先用磁盘 llm_config.json（有的话），没有就用工程里同名的内置配置；
        // config.json 只取字段做运行参数，解析失败也不影响加载。
        // 2026-12-13 s45（全面排查后的结论）：MNN 自己会从模型目录读这些文件——
        //   1. config.json（运行时指针：base_dir / llm_model / llm_weight / tokenizer_file）
        //   2. llm_config.json（模型结构：model_type / hidden_size / layer_nums / chat 模板）
        //   3. llm.mnn + llm.mnn.weight / tokenizer.*
        // 缺任一个 createLLM 都可能返 nullptr，而 nullptr 只能报一句笼统错误。
        // 所以这里先自己逐个查一遍，把「到底缺哪个」当场说清楚，再进 native。
        val missing = ArrayList<String>()
        for (f in listOf("config.json", "llm_config.json", "llm.mnn")) {
            if (!File(d, f).exists()) missing.add(f)
        }
        if (!File(d, "llm.mnn.weight").exists()) missing.add("llm.mnn.weight") else if (File(d, "llm.mnn.weight").length() < 1_000_000L) missing.add("llm.mnn.weight(没下完)")
        if (!File(d, "tokenizer.mtok").exists() && !File(d, "tokenizer.txt").exists()) missing.add("tokenizer")
        // 2026-12-17 s58：embedding 文件（MiniCPM5 = embeddings_int4.bin）缺了 MNN 加载 DiskEmbedding 会失败
        run {
            val ef = try { JSONObject(File(d, "config.json").readText()).optString("embedding_file", "") } catch (_: Throwable) { "" }
            if (ef.isNotBlank() && !File(d, ef).exists()) missing.add(ef)
        }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("模型文件缺：" + missing.joinToString("、") + "，请在模型页删掉重下")
        }
        val diskLlm = try { File(d, "llm_config.json").readText() } catch (t: Throwable) { "" }
        // 2026-12-13 s45：llm_config.json 才是模型结构真相（model_type/hidden_size/layer_nums/chat 模板）。
        // 之前把 config.json（只有 457 字节元信息）当结构参数，加载必失败。
        val llmConfig = if (diskLlm.isNotBlank() && diskLlm.trim().startsWith("{")) diskLlm else fallbackLlmConfig()
        val modelCfg = try { JSONObject(File(d, "config.json").readText()) } catch (t: Throwable) { JSONObject() }
        // 结构参数里带 model_type / hid_size 等，运行参数只在此基础上追加行为开关
        val runConfig = try {
            JSONObject(llmConfig).apply {
                put("is_r1", false)
                put("keep_history", true)
                put("system_prompt", VOICE_SYSTEM_PROMPT)
                put("max_new_tokens", 512)
                put("mmap_dir", "")
                // 2026-12-17 s60：小模型没给采样参数时走引擎默认（temperature=1.0, topK=40,
                // topP=0.9, 无重复惩罚）—— 实机撞到「代码注释」×19 的死循环。
                // MiniCPM5 官方建议非思考模式 temperature=0.7, top_p=0.95；
                // 再加 repetition_penalty=1.1（sampler 会自动把它插到管道首位）。
                put("temperature", 0.7)
                put("topP", 0.95)
                put("penalty", 1.1)
                put("penalty_window", 128)
                if (modelCfg.has("precision")) put("precision", modelCfg.optString("precision"))
            }.toString()
        } catch (t: Throwable) {
            JSONObject().put("system_prompt", VOICE_SYSTEM_PROMPT).put("max_new_tokens", 512)
                .put("mmap_dir", "").put("keep_history", true).put("is_r1", false).toString()
        }
        // 加载日志：真因写进 logcat，用户截图时能看见到底哪一步失败
        Log.d(TAG, "load " + id + " files=" + (d.list()?.joinToString(",") ?: "none") + " llmCfg=" + llmConfig.length + "B")
        // 2026-12-14 s51d（实机报「No implementation found for ... initNative」的**真正原因**）：
        //   loadLibrary() 全工程只有一个调用点，还是在 localDiag() 里（只有手动点开自检才跑）。
        //   真正的推理路径 session() 从来没调过它 —— System.loadLibrary("mnnllmapp") 根本没执行，
        //   so 没进进程，所以 external 方法自然找不到实现。
        //   教训（一类问题）：写了一个「加载库」的函数，却没接进真正的调用链，等于没写。
        val libErr = LocalLlmSession.loadLibrary()
        if (libErr != null) {
            val trace = LocalLlmSession.lastLoadTrace ?: "(无加载跟踪)"
            Log.e(TAG, "native 库加载失败: " + libErr + "\n" + trace)
            throw IllegalStateException("native 库加载失败：" + libErr + "\n===== 加载跟踪 =====\n" + trace)
        }
        val s = LocalLlmSession(id, d.absolutePath)
        // 2026-12-13 s43：native 现在会抛带真因的 IllegalStateException，必须原样往上抛，
        // 不能吞成 null —— 否则界面永远只能显示“可能是文件不完整”这句猜的话。
        val ok = s.load(null, llmConfig, runConfig)
        if (!ok) {
            val err = s.lastError ?: "未知原因"
            Log.e(TAG, "load 失败: $err")
            s.release()
            throw IllegalStateException(err)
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

    /** 2026-12-17 s56：清掉当前已加载 session 的对话历史（系统提示保留）。 */
    @Synchronized
    fun resetCached() {
        cachedSession?.reset()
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

    /**
     * 2026-12-17 s56：本地模型 session 是复用的、且 keep_history=true，
     * 历史会跨轮累积在 native 侧。语音链路同时又用 recentTurns 拼了一份纯文本历史，
     * 两套历史叠在一起 → 称呼错乱、记忆串台。
     * 修法：通话开始时调 resetConversation 把 native 历史清回只有 system 一条。
     */
    override fun resetConversation() {
        // 只在已加载过时清历史（别在这里触发模型加载，那是 send 的活）。
        try { LocalModelStore.resetCached() } catch (_: Throwable) {}
    }

    /** native session keep_history=true，自己会把每轮 user/assistant 写进 history_。 */
    override val keepsOwnHistory: Boolean get() = true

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
                val s = try { LocalModelStore.session(ctx, modelId) } catch (e: Throwable) {
                    onError(e)
                    return@job
                }
                if (s == null) {
                    onError(IllegalStateException("本地模型未就绪：请先在「添加模型 → 本机运行」里下载"))
                    return@job
                }
                s.setMaxNewTokens(512)
                s.setSystemPrompt(VOICE_SYSTEM_PROMPT)
                val sb = StringBuilder()
                // 2026-12-17 s56：语音链路开启 native 历史（keepHistory=true），
                // 由 VoiceEngineListen 不再拼 recentTurns 前缀 + 挂断/resetConversation 清空。
                // 这样多轮对话是真的「记住」而不是两套文本历史打架。
                s.generate(text, true) { chunk ->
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

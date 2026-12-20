package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 「脑」= 提供商配置
 *
 * 能力分三档（决定聊天怎么走）：
 *  - native    ：OpenClaw 内建提供商（stepfun/openai/anthropic/deepseek/…），走网关，会话/工具/记忆原生
 *  - sdk       ：OpenClaw 插件支持但非 native 的知名服务（anthropic 直连、zai、moonshot 等），走 openclaw agent
 *  - openai    ：任意 OpenAI 兼容端点（本地 Ollama/LM Studio/vLLM/LlamaBox/局域网机器），直连流式
 *
 * 原生能力优先：只要是 OpenClaw 认识的，就把网关当「手」，脑换了它们照样能读写文件、跑命令、用记忆。
 */
class BrainStore(private val ctx: Context) {

    companion object {
        private const val FILE = "brain.json"

        @Volatile private var INSTANCE: BrainStore? = null
        fun get(ctx: Context): BrainStore = INSTANCE ?: synchronized(this) {
            INSTANCE ?: BrainStore(ctx.applicationContext).also { INSTANCE = it }
        }

        /** native 能力：OpenClaw 内置 provider 插件 id（自定义 provider 也注册在这里） */
        val NATIVE = setOf(
            "stepfun", "openai", "anthropic", "deepseek", "google", "gemini", "openrouter",
            "xai", "groq", "mistral", "qwen", "dashscope", "zai", "moonshot", "minimax",
            "volcengine", "doubao", "byteplus", "ollama", "lmstudio", "vllm", "sglang", "custom"
        )

        /**
         * 2026-12-02：哪些模型能看图。
         *
         * 为什么必须显式声明：网关 resolveGatewayModelSupportsImages 只认模型定义里的
         * input 数组含不含 "image"。不写 → supportsImages=false → parseMessageWithAttachments
         * 直接把图片**静默丢掉**（不报错，模型回你「我看不到图」），而且
         * models[].input 在 apply() 里被写死成 ["text"]，所以以前 100% 丢图。
         *
         * 无法可靠判断的（本地模型、小众模型）一律按「不支持」处理：
         * 宁可提前提示用户换模型，也不要让它假装看过。
         */
        private val VISION_PREFIX = listOf(
            "gpt-5", "gpt-4.1", "gpt-4o", "gpt-4-turbo", "o3", "o4",
            "claude-", "gemini-", "step-3", "glm-5", "glm-4", "glm-4v", "glm-45v",
            "qwen3-max", "qwen-vl", "qwen2-vl", "qwen2.5-vl", "qwen3-vl",
            "kimi-k2", "moonshot-v1", "doubao-seed", "doubao-1.5-vision", "doubao-vision",
            "pixtral", "llava", "minicpm-v", "internvl", "deepseek-vl",
            // 2026-12-17 s61：DeepSeek-V4.1-Flash-1214（API 名 deepseek-flash）官方 /v1/models
            // 声明 input 含 image，实测传图 200。
            "deepseek-flash"
        )
        private val NO_VISION = setOf(
            "deepseek-chat", "deepseek-reasoner", "deepseek-coder", "MiniMax-M2",
            "llama3.3:70b", "local-model"
        )

        /** 该模型是否支持读图（决定 input 里写不写 image） */
        fun modelSeesImage(id: String): Boolean {
            val m = id.trim().lowercase()
            if (m.isBlank()) return false
            if (m in NO_VISION) return false
            return VISION_PREFIX.any { m.startsWith(it) }
        }

        /** SDK 能力（网关插件支持，非内置直连） */
        val SDK = setOf("moonshot-cn", "zai-cn", "zai-coding", "minimax-cn", "kimi-code", "qianfan", "modelscope")

        /** 给 UI 的预设模板（baseUrl 可改） */
        fun presetById(id: String): JSONObject? {
            val arr = presets()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == id) return o
            }
            return null
        }

        fun presets(): JSONArray {
            val arr = JSONArray()
            fun p(id: String, name: String, base: String, caps: List<String>, auth: String, models: List<List<String>>) {
                val o = JSONObject().put("id", id).put("name", name).put("baseUrl", base)
                    .put("caps", JSONArray(caps)).put("auth", auth)
                val ms = JSONArray()
                for (m in models) ms.put(JSONObject().put("id", m[0]).put("name", m[1]).put("ctx", m[2].toIntOrNull() ?: 128000))
                o.put("models", ms)
                arr.put(o)
            }
            p("stepfun", "阶跃星辰 StepFun", "https://api.stepfun.com/v1", listOf("native"),
                "sk-", listOf(
                    listOf("step-3.7-flash", "Step 3.7 Flash", "262144"),
                    listOf("step-3.7", "Step 3.7", "262144"),
                    listOf("step-3.5-flash", "Step 3.5 Flash", "262144")))
            p("openai", "OpenAI", "https://api.openai.com/v1", listOf("native"),
                "sk-", listOf(
                    listOf("gpt-5.4", "GPT-5.4", "400000"),
                    listOf("gpt-5.4-mini", "GPT-5.4 Mini", "400000"),
                    listOf("gpt-4.1", "GPT-4.1", "1047576")))
            p("anthropic", "Anthropic Claude", "https://api.anthropic.com/v1", listOf("native"),
                "sk-ant-", listOf(
                    listOf("claude-opus-4-6", "Claude Opus 4.6", "1000000"),
                    listOf("claude-sonnet-4-6", "Claude Sonnet 4.6", "1000000"),
                    listOf("claude-haiku-4-5", "Claude Haiku 4.5", "200000")))
            p("deepseek", "DeepSeek", "https://api.deepseek.com/v1", listOf("native"),
                "sk-", listOf(
                    // 2026-12-17 s61：道友点名要 V4.1-Flash-1214。API 只认 deepseek-flash
                    // （/v1/models 的 display name 是 DeepSeek-V4.1-Flash，badge 1214，ctx 1M），
                    // 传 deepseek-v4.1-flash-1214 会 400。放第一位当默认。
                    listOf("deepseek-flash", "DeepSeek V4.1 Flash 1214", "1048576"),
                    listOf("deepseek-chat", "DeepSeek V3", "131072"),
                    listOf("deepseek-reasoner", "DeepSeek R1", "131072")))
            p("qwen", "阿里通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", listOf("native"),
                "sk-", listOf(
                    listOf("qwen-max", "Qwen Max", "32768"),
                    listOf("qwen-plus", "Qwen Plus", "131072"),
                    listOf("qwen3-max", "Qwen3 Max", "262144")))
            p("zai", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", listOf("native"),
                "", listOf(
                    listOf("glm-5", "GLM-5", "200000"),
                    listOf("glm-4.7", "GLM-4.7", "200000")))
            p("moonshot", "月之暗面 Kimi", "https://api.moonshot.cn/v1", listOf("native"),
                "sk-", listOf(
                    listOf("kimi-k2.5", "Kimi K2.5", "262144"),
                    listOf("kimi-k2-turbo-preview", "Kimi K2 Turbo", "262144")))
            p("minimax", "MiniMax", "https://api.minimax.chat/v1", listOf("sdk"),
                "", listOf(
                    listOf("MiniMax-M2", "MiniMax M2", "200000")))
            p("volcengine", "火山方舟 豆包", "https://ark.cn-beijing.volces.com/api/v3", listOf("native"),
                "", listOf(
                    listOf("doubao-seed-1-6", "豆包 Seed 1.6", "262144")))
            p("ollama", "本地 Ollama", "http://127.0.0.1:11434/v1", listOf("openai", "native"),
                "ollama", listOf(
                    listOf("qwen3:8b", "Qwen3 8B", "32768"),
                    listOf("llama3.3:70b", "Llama 3.3 70B", "131072")))
            p("lmstudio", "本地 LM Studio", "http://127.0.0.1:1234/v1", listOf("openai", "native"),
                "lmstudio", listOf(
                    listOf("local-model", "LM Studio 模型", "196608")))
            p("vllm", "本地 vLLM / llama.cpp", "http://192.168.1.10:8000/v1", listOf("openai", "native"),
                "sk-local", listOf(
                    listOf("local-model", "本地模型", "32768")))
            return arr
        }
    }

    private fun file() = File(ctx.filesDir, "openclaw/" + FILE)

    private fun cfgFile() = File(ctx.filesDir, "openclaw/home/openclaw.json")

    /** 读取（首次自动迁移旧版：只有 StepFun + EncryptedSharedPreferences 的 key） */
    private fun load(): JSONObject {
        val f = file()
        if (f.exists()) {
            return try { JSONObject(f.readText()) } catch (t: Throwable) { fresh() }
        }
        // 迁移旧配置
        val old = migrateLegacy()
        save(old)
        return old
    }

    private fun fresh(): JSONObject = JSONObject()
        .put("providers", JSONArray())
        .put("active", "")

    private fun save(o: JSONObject) {
        val f = file()
        f.parentFile?.mkdirs()
        writeAtomic(f, o.toString(2))
    }

    /** 2026-12-21 s65：先写临时文件再 rename，防写到一半被杀把 brain.json/openclaw.json 截成空文件。 */
    private fun writeAtomic(f: File, text: String) {
        try {
            val tmp = File(f.absolutePath + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.writeText(text)
                try { tmp.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            try { f.writeText(text) } catch (_: Throwable) {}
        }
    }

    /** 迁移旧版：EncryptedSharedPreferences 里的 StepFun key */
    private fun migrateLegacy(): JSONObject {
        val o = fresh()
        val arr = o.getJSONArray("providers")
        // 旧版存在 EncryptedSharedPreferences("ywzj_secure_prefs") 里，加密文件是 Tink 格式，
        // 需要 security-crypto 才能读。v5 不带这个依赖（它在部分 ROM 上启动就崩），
        // 所以这里退一步：读同一份 XML 里明文的兜底键；加密的读不到就让用户重新填一次，
        // 并在 UI 上提示「请重新填一次 Key」，不让 App 因为一个读不了的旧配置崩掉。
        // 旧仓库里键名被脱敏成 "***"，所以候选名在这里逐个试。
        var key = ""
        try {
            @Suppress("DEPRECATION")
            val sp = ctx.getSharedPreferences("ywzj_secure_prefs", Context.MODE_PRIVATE)
            for (k in listOf("stepfun_api_key", "step_fun_api_key", "apiKey", "api_key", "api_key_plain")) {
                val v = sp.getString(k, "") ?: ""
                if (v.isNotBlank()) { key = v.trim(); break }
            }
        } catch (_: Throwable) {}
        if (key.isBlank()) return o
        val ms = JSONArray()
        ms.put(JSONObject().put("id", "step-3.7-flash").put("name", "Step 3.7 Flash").put("ctx", 262144).put("maxTokens", 8192))
        ms.put(JSONObject().put("id", "step-3.5-flash").put("name", "Step 3.5 Flash").put("ctx", 262144).put("maxTokens", 8192))
        arr.put(JSONObject()
            .put("id", "stepfun")
            .put("name", "阶跃星辰 StepFun")
            .put("baseUrl", "https://api.stepfun.com/v1")
            .put("key", key)
            .put("api", "openai-completions")
            .put("cap", "native")
            .put("models", ms))
        o.put("active", "stepfun")
        o.put("activeModel", "step-3.7-flash")
        return o
    }

    // ---------------- 查询 ----------------

    fun listProviders(): JSONArray = load().optJSONArray("providers") ?: JSONArray()

    fun activeId(): String = load().optString("active", "")

    /** brain.json 里是否已有生效的提供商（有则可据此自动补 openclaw.json） */
    fun hasActive(): Boolean = activeId().isNotBlank() && currentProvider().optString("baseUrl").isNotBlank()

    fun active(): JSONObject {
        val o = load()
        val id = o.optString("active", "")
        val arr = o.optJSONArray("providers") ?: JSONArray()
        var found: JSONObject? = null
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            if (p.optString("id") == id) { found = p; break }
        }
        return JSONObject()
            .put("id", id)
            .put("model", o.optString("activeModel", ""))
            .put("provider", found ?: JSONObject())
    }

    fun currentProvider(): JSONObject = active().optJSONObject("provider") ?: JSONObject()

    fun activeModel(): String = load().optString("activeModel", "")

    // ---------------- 增删改 ----------------

    fun addProvider(a: JSONObject): Boolean {
        val o = load()
        val id = clean(a.optString("id"))
        if (id.isBlank()) return false
        val arr = o.getJSONArray("providers")
        for (i in 0 until arr.length()) {
            if (arr.getJSONObject(i).optString("id") == id) return updateProvider(a)
        }
        arr.put(normalize(a).put("id", id))
        // 第一个自动设为当前
        if (o.optString("active").isBlank()) {
            o.put("active", id)
            val ms = a.optJSONArray("models")
            if (ms != null && ms.length() > 0) o.put("activeModel", ms.getJSONObject(0).optString("id"))
        }
        save(o)
        return true
    }

    fun updateProvider(a: JSONObject): Boolean {
        val o = load()
        val id = clean(a.optString("id"))
        val arr = o.getJSONArray("providers")
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            if (p.optString("id") != id) continue
            val merged = normalize(a).put("id", id)
            arr.put(i, merged)
            save(o)
            return true
        }
        return false
    }

    fun removeProvider(id: String): Boolean {
        val o = load()
        val arr = o.getJSONArray("providers")
        if (arr.length() <= 1) return false
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            if (p.optString("id") != id) kept.put(p)
        }
        if (kept.length() == arr.length()) return false
        o.put("providers", kept)
        if (o.optString("active") == id) {
            o.put("active", "")
            o.put("activeModel", "")
        }
        save(o)
        return true
    }

    private fun normalize(a: JSONObject): JSONObject {
        val id = clean(a.optString("id"))
        val p = JSONObject()
            .put("id", id)
            .put("name", a.optString("name").ifBlank { id })
            .put("baseUrl", a.optString("baseUrl").trim().trimEnd('/'))
            .put("key", a.optString("key"))
            .put("api", a.optString("api", "openai-completions"))
            .put("cap", a.optString("cap", capOf(id, a.optString("api"))))
        val ms = a.optJSONArray("models")
        val out = JSONArray()
        if (ms != null) for (i in 0 until ms.length()) {
            val m = ms.optJSONObject(i) ?: continue
            val mid = m.optString("id").trim()
            if (mid.isBlank()) continue
            out.put(JSONObject()
                .put("id", mid)
                .put("name", m.optString("name").ifBlank { mid })
                .put("ctx", m.optInt("ctx", 131072))
                .put("maxTokens", m.optInt("maxTokens", 8192)))
        }
        p.put("models", out)
        return p
    }

    private fun capOf(id: String, api: String): String = when {
        id in NATIVE -> "native"
        id in SDK -> "sdk"
        else -> "openai"
    }

    private fun clean(s: String): String = s.trim().lowercase().replace(Regex("[^a-z0-9_.-]"), "-")

    // ---------------- 应用（写网关配置 + 重启） ----------------

    /**
     * 切到本地模型（MNN 引擎，进程内推理，不经过网关）。
     *
     * 为什么单独一个方法而不复用 apply()：apply 会把 provider 写进 openclaw.json 让网关去连，
     * 本地模型根本没有 HTTP 端点，写进去只会让网关报连接失败。这里只落 brain.json 的
     * active/activeModel，VoiceController 看到 provider id == "mnn-local" 就走 LocalLlmStream。
     */
    fun applyLocal(modelId: String): Boolean {
        val o = load()
        o.put("active", "mnn-local")
        o.put("activeModel", modelId)
        save(o)
        Boot.trace(ctx, "脑已切换到本地模型: " + modelId)
        return true
    }

    /** 当前是否本地模型（voice 侧据此决定用 LocalLlmStream 还是网关流）。 */
    fun isLocalActive(): Boolean = activeId() == "mnn-local"

    fun apply(id: String, model: String): Boolean {
        val o = load()
        val arr = o.getJSONArray("providers")
        var p: JSONObject? = null
        for (i in 0 until arr.length()) {
            val t = arr.getJSONObject(i)
            if (t.optString("id") == id) { p = t; break }
        }
        val prov = p ?: return false
        if (prov.optString("baseUrl").isBlank()) return false
        val models = prov.optJSONArray("models") ?: JSONArray()
        if (models.length() == 0) return false
        var useModel = model
        if (useModel.isBlank() || useModel !in modelIds(models)) useModel = models.getJSONObject(0).optString("id")

        // 写入 brain.json
        o.put("active", id)
        o.put("activeModel", useModel)
        save(o)

        // 写 openclaw.json（真格式）
        val cfg = try { JSONObject(cfgFile().readText()) } catch (t: Throwable) { JSONObject() }
        val gateway = cfg.optJSONObject("gateway") ?: JSONObject()
        val authObj = gateway.optJSONObject("auth") ?: JSONObject().also { gateway.put("auth", it) }
        if (authObj.optString("token").isBlank()) {
            authObj.put("mode", "token")
            authObj.put("token", java.util.UUID.randomUUID().toString().replace("-", ""))
        }
        gateway.put("mode", "local")
        gateway.put("port", GatewayLauncher.port(ctx))
        gateway.put("bind", "loopback")
        val http = gateway.optJSONObject("http") ?: JSONObject()
        val eps = http.optJSONObject("endpoints") ?: JSONObject()
        eps.put("chatCompletions", JSONObject().put("enabled", true))
        http.put("endpoints", eps)
        gateway.put("http", http)
        cfg.put("gateway", gateway)

        val modelsCfg = cfg.optJSONObject("models") ?: JSONObject()
        modelsCfg.put("mode", "merge")
        val providers = modelsCfg.optJSONObject("providers") ?: JSONObject()
        val pm = JSONObject()
            .put("baseUrl", prov.optString("baseUrl"))
            .put("apiKey", prov.optString("key"))
            .put("api", prov.optString("api", "openai-completions"))
        val ms = JSONArray()
        for (i in 0 until models.length()) {
            val m = models.getJSONObject(i)
            ms.put(JSONObject()
                .put("id", m.optString("id"))
                .put("name", m.optString("name"))
                .put("reasoning", true)
                // 按模型能力声明输入类型：只写 text 会让网关静默丢弃图片
                .put("input", JSONArray(if (modelSeesImage(m.optString("id"))) listOf("text", "image") else listOf("text")))
                .put("contextWindow", m.optInt("ctx", 131072))
                .put("maxTokens", m.optInt("maxTokens", 8192))
                .put("cost", JSONObject().put("input", 0).put("output", 0).put("cacheRead", 0).put("cacheWrite", 0)))
        }
        pm.put("models", ms)
        providers.put(id, pm)
        modelsCfg.put("providers", providers)
        cfg.put("models", modelsCfg)

        val agents = cfg.optJSONObject("agents") ?: JSONObject()
        val defaults = agents.optJSONObject("defaults") ?: JSONObject()
        defaults.put("model", JSONObject().put("primary", id + "/" + useModel))

        // 2026-12-01 修：网关 buildAllowedModelSet 里，agents.defaults.models 只要非空
        // 就变成**白名单**，不在名单里的模型一律 400 “not allowed for agent”。
        // 而这里以前从不写 models 字段（或只留旧值）→ 切到 stepfun 就报错，
        // App 又把报错吞成空气泡。现在把当前提供商全部模型 + 其他已配置提供商的模型都写进去。
        val allow = defaults.optJSONObject("models") ?: JSONObject()
        for (i in 0 until models.length()) {
            val mid = models.getJSONObject(i).optString("id")
            if (mid.isNotBlank()) allow.put(id + "/" + mid, JSONObject().put("alias", models.getJSONObject(i).optString("name", mid)))
        }
        allow.put(id + "/" + useModel, JSONObject().put("alias", prov.optString("name", id)))
        for (i in 0 until arr.length()) {
            val other = arr.getJSONObject(i)
            val oid = other.optString("id")
            if (oid.isBlank()) continue
            val oms = other.optJSONArray("models") ?: continue
            for (j in 0 until oms.length()) {
                val m = oms.getJSONObject(j).optString("id")
                if (m.isNotBlank() && !allow.has(oid + "/" + m)) {
                    allow.put(oid + "/" + m, JSONObject().put("alias", m))
                }
            }
        }
        defaults.put("models", allow)

        agents.put("defaults", defaults)
        cfg.put("agents", agents)
        cfgFile().parentFile?.mkdirs()
        writeAtomic(cfgFile(), cfg.toString(2))
        Boot.trace(ctx, "脑已切换: " + id + "/" + useModel)
        return true
    }

    private fun modelIds(ms: JSONArray): List<String> {
        val l = ArrayList<String>()
        for (i in 0 until ms.length()) l.add(ms.getJSONObject(i).optString("id"))
        return l
    }

    // ---------------- 探测 / 拉模型列表 ----------------

    fun probe(id: String, model: String): JSONObject {
        val p = find(id) ?: return JSONObject().put("ok", false).put("err", "提供商不存在")
        val mid = model.ifBlank { (p.optJSONArray("models")?.optJSONObject(0)?.optString("id")) ?: "" }
        if (mid.isBlank()) return JSONObject().put("ok", false).put("err", "没有可用模型")
        return try {
            val body = JSONObject()
                .put("model", mid)
                .put("stream", false)
                .put("max_tokens", 32)
                .put("messages", JSONArray(listOf(JSONObject().put("role", "user").put("content", "只回答两个字：在线"))))
            val r = Http.json(p.optString("baseUrl") + "/chat/completions", "POST",
                mapOf("Authorization" to "Bearer " + p.optString("key")), body.toString(), 45000)
            if (r.code in 200..299) {
                val j = JSONObject(r.text)
                val text = j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "") ?: ""
                JSONObject().put("ok", true).put("ms", r.ms).put("text", text.take(40))
            } else {
                // 2026-12-01：把常见错误翻成人话，别只堆一串 JSON
                val raw = r.text
                val hint = when {
                    r.code == 401 || r.code == 403 || raw.contains("invalid_api_key", true) || raw.contains("Incorrect API key", true) ->
                        "API Key 无效或没权限。请到服务商后台重新复制完整的 key（一般以 sk- 开头）"
                    r.code == 404 -> "接口地址不对（404）。检查 baseUrl 是否以 /v1 结尾，模型名是否拼对"
                    r.code == 429 -> "请求太频繁或额度用尽（429）"
                    r.code == 402 || raw.contains("insufficient", true) -> "余额不足（402），去服务商充值"
                    r.code >= 500 -> "服务商内部错误（" + r.code + "），稍后再试"
                    else -> "HTTP " + r.code
                }
                JSONObject().put("ok", false).put("err", hint + "\n原始返回：" + raw.take(220))
            }
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("err", (t.message ?: t.javaClass.simpleName).take(160))
        }
    }

    fun fetchModels(id: String): JSONObject {
        val p = find(id) ?: return JSONObject().put("ok", false).put("err", "提供商不存在")
        return try {
            val r = Http.json(p.optString("baseUrl") + "/models", "GET",
                mapOf("Authorization" to "Bearer " + p.optString("key")), null, 20000)
            if (r.code !in 200..299) return JSONObject().put("ok", false).put("err", "HTTP " + r.code)
            val j = JSONObject(r.text)
            val arr = j.optJSONArray("data") ?: j.optJSONArray("models") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val mid = m.optString("id").ifBlank { m.optString("name") }
                if (mid.isNotBlank()) out.put(JSONObject().put("id", mid).put("name", mid))
            }
            JSONObject().put("ok", true).put("models", out)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("err", (t.message ?: "").take(160))
        }
    }

    /**
     * 扫描本机 / 局域网的推理服务。
     * 为什么是“探端口”而不是真扫网：手机扫整个网段要几十秒还大概率被防火墙拦；
     * 而推理服务的端口基本固定（Ollama 11434 / LM Studio 1234 / llama.cpp 8080 / vLLM 8000），
     * 逐端口试一把就能覆盖 95% 场景。通了再问 /v1/models，模型名直接就有。
     */
    fun scanLocal(extraHosts: List<String>): JSONObject {
        val rules = listOf(
            Triple("ollama", "Ollama", listOf(11434)),
            Triple("lmstudio", "LM Studio", listOf(1234)),
            Triple("llamacpp", "llama.cpp", listOf(8080, 8000)),
            Triple("vllm", "vLLM", listOf(8000)),
            Triple("localai", "LocalAI", listOf(8080))
        )
        val hosts = (listOf("127.0.0.1") + extraHosts).distinct()
        val found = JSONArray()
        val seen = HashSet<String>()
        for (h in hosts) for (rule in rules) for (port in rule.third) {
            val base = "http://$h:$port/v1"
            if (base in seen) continue
            val models = try {
                val r = Http.json("$base/models", "GET", mapOf("Authorization" to "Bearer x"), null, 2500)
                if (r.code !in 200..299) continue
                val j = JSONObject(r.text)
                val arr = j.optJSONArray("data") ?: j.optJSONArray("models") ?: JSONArray()
                val ms = JSONArray()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val mid = m.optString("id").ifBlank { m.optString("name") }.ifBlank {
                        m.optString("model")  // Ollama 原生接口用 model 字段
                    }
                    if (mid.isNotBlank()) ms.put(mid)
                }
                ms
            } catch (t: Throwable) { continue }
            seen.add(base)
            found.put(JSONObject()
                .put("id", rule.first)
                .put("name", rule.second)
                .put("baseUrl", base)
                .put("models", models))
            break  // 同一服务只报一次
        }
        return JSONObject().put("ok", true).put("found", found)
    }

    private fun find(id: String): JSONObject? {
        val arr = listProviders()
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            if (p.optString("id") == id) return p
        }
        return null
    }

    // ---------------- 从环境导入（新设备预填用得上） ----------------

    fun importEnv(): JSONArray {
        val keys = mapOf(
            "STEPFUN_API_KEY" to "stepfun", "OPENAI_API_KEY" to "openai",
            "ANTHROPIC_API_KEY" to "anthropic", "DEEPSEEK_API_KEY" to "deepseek",
            "DASHSCOPE_API_KEY" to "qwen", "MOONSHOT_API_KEY" to "moonshot",
            "ZAI_API_KEY" to "zai", "MINIMAX_API_KEY" to "minimax",
            "VOLCENGINE_API_KEY" to "volcengine", "ARK_API_KEY" to "volcengine"
        )
        val out = JSONArray()
        for ((env, id) in keys) {
            val v = System.getenv(env) ?: continue
            if (v.isBlank()) continue
            val preset = findPreset(id) ?: continue
            val p = normalize(preset)
            p.put("key", v)
            if (addProvider(p)) out.put(id)
        }
        return out
    }

    private fun findPreset(id: String): JSONObject? {
        val arr = presets()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("id") == id) return o
        }
        return null
    }
}

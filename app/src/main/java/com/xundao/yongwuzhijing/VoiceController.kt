package com.xundao.yongwuzhijing

import android.content.Context
import android.util.Log
import com.xundao.voice.core.VoiceConfig
import com.xundao.voice.core.LlmStream
import com.xundao.voice.core.VoiceEngineListen
import com.xundao.voice.core.VoiceState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** 麦克风权限请求器：由宿主 Activity 装进来（NativeBridge 只有 context，不能弹权限）。 */
object VoiceMic {
    @Volatile var request: (() -> Unit)? = null
}

/**
 * 桌宠语音总控（主 App 内进程运行）。
 *
 * 起因：独立 App com.xundao.ywzj.voice 跨 App 走 IPC 调网关，实测「不开分屏就回复超时」。
 * 根治：内核（voice-core）直接搬进主 App，同进程跑 ASR/TTS/VAD，只通过本机回环 HTTP
 * 调自己的 :18800 网关（localhost 一跳，不跨进程通信）。
 *
 * 与 UI 的接缝：WebView 里的太极球（orb.js）通过 Native.invoke("voice", ...) 驱动：
 *   - start   开始听（释放模型 → 建引擎 → listen）
 *   - stop    停
 *   - interrupt 打断当前说话
 *   - status  取当前状态（IDLE/LISTENING/PROCESSING/SPEAKING）
 *   - info    引擎是否就绪 / 报错原因
 *
 * 状态回推：引擎状态变化 → 通过 WebView.evaluateJavascript 推一个 CustomEvent 给 orb.js。
 *
 * 模型释放：assets/{tts,asr,vad} 首次启动拷到 filesDir/voice/，按哨兵文件大小判断是否重拷。
 * 拷 141MB 走后台线程（主线程必 ANR）。绝不在 onCreate 同步拷。
 */
object VoiceController {
    private const val TAG = "VoiceController"
    private const val ASSET_TTS = "tts"
    private const val ASSET_ASR = "asr"
    private const val ASSET_VAD = "vad"
    // 网关入口名（body.model 填 openclaw；真实模型靠 x-openclaw-model 头，这是 GatewayLlmStream 内部逻辑）
    private const val DEFAULT_MODEL = "openclaw"

    @Volatile private var engine: VoiceEngineListen? = null
    /** 2026-12-17 s56：当前 LlmStream（本地/网关），挂断时用它清历史。 */
    @Volatile private var llmRef: LlmStream? = null

    // 2026-12-12：音色偏好。默认 emotionVoice=true（按情绪切音色/语速）。
    @Volatile private var emotionVoice: Boolean = true
    @Volatile private var fixedSpeaker: Int = -1
    @Volatile private var lastCtx: Context? = null
    @Volatile private var loading = false
    @Volatile private var lastError: String? = null
    @Volatile private var lastPartial = ""
    @Volatile private var lastUtterance = ""

    /** 状态变化回调（线程可能是工作线程；宿主负责切主线程）。 */
    @Volatile var onState: ((VoiceState) -> Unit)? = null
    /** 2026-12-21 S91：系统浮层（太极球/3D 人物）的状态钩子，和宿主 onState 互不干扰。 */
    @Volatile var onOverlayState: ((String) -> Unit)? = null
    /** 识别到告别词 → 通知浮层散回太极球。 */
    @Volatile var onOverlayHangup: (() -> Unit)? = null
    /** 识别到告别词 → 通知 UI 散回太极球（宿主负责发 ywzj-hangup 事件）。 */
    @Volatile var onHangup: (() -> Unit)? = null

    fun stateName(): String = when (engine?.state) {
        VoiceState.IDLE -> "IDLE"
        VoiceState.LISTENING -> "LISTENING"
        VoiceState.PROCESSING -> "PROCESSING"
        VoiceState.SPEAKING -> "SPEAKING"
        VoiceState.INTERRUPTED -> "INTERRUPTED"
        null -> if (loading) "LOADING" else "IDLE"
    }

    fun infoJson(): org.json.JSONObject {
        val needMic = try {
            lastCtx?.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }
        return org.json.JSONObject()
            .put("ready", engine != null)
            .put("loading", loading)
            .put("needMic", needMic)
            .put("state", stateName())
            .put("error", lastError ?: "")
            .put("partial", lastPartial)
            .put("utterance", lastUtterance)
            // 2026-12-12：音色设置回传，UI 才能把选择器勾在当前值上
            .put("emotionVoice", emotionVoice)
            .put("fixedSpeaker", fixedSpeaker)
    }

    // ---------------- 音色设置（2026-12-12 道友：要带感情的语音） ----------------

    /**
     * 设置语音风格。**立即对当前引擎生效**（不重启对话）：
     * `setSpeaker`/`setSpeed` 已重写为运行中可切，下一次合成就用新参数。
     * 设置同时落盘，下次进通话仍生效。
     *
     * @param emotionVoice true = 按情绪自动切音色/语速；false = 锁定 speaker 的嗓音
     * @param speaker 锁定时用的音色 id（-1 = 模型默认）
     */
    fun setVoiceStyle(emotionVoice: Boolean, speaker: Int) {
        this.emotionVoice = emotionVoice
        this.fixedSpeaker = speaker
        savePref()
        // engine 的 config 是建引擎时定的，运行中改不到；这里直接喂给 TTS：
        //  ① 锁定模式 → setTtsVoice(speaker)，下一句就是这个声音；
        //  ② 情绪模式 → 不清空，下一句按情绪重新分配。
        try { engine?.setTtsVoice(if (emotionVoice) -2 else speaker) } catch (_: Throwable) {}
        notifyState()
    }

    private fun prefFile(ctx: Context) =
        ctx.getSharedPreferences("voice", android.content.Context.MODE_PRIVATE)

    private fun loadPref(ctx: Context) {
        try {
            val p = prefFile(ctx)
            emotionVoice = p.getBoolean("emotionVoice", true)
            fixedSpeaker = p.getInt("fixedSpeaker", -1)
        } catch (_: Throwable) {}
    }

    private fun savePref() {
        val ctx = lastCtx ?: return
        try {
            prefFile(ctx).edit()
                .putBoolean("emotionVoice", emotionVoice)
                .putInt("fixedSpeaker", fixedSpeaker)
                .apply()
        } catch (_: Throwable) {}
    }

    /**
     * 开始听。第一次会释放模型 + 建引擎（后台线程，几秒到十几秒）。
     * 已就绪就直接 listen()。
     */
    fun start(ctx: Context): String {
        val e = engine
        if (e != null) {
            e.listen()
            return "listening"
        }
        if (loading) return "loading"
        lastCtx = ctx
        loading = true
        lastError = null
        Diag.step(ctx, "voice.start 进入（将要释放模型+建引擎）")
        // 2026-12-08 内存闸门：通话启动峰值需 ~200-300MB（141MB 模型 + onnx runtime）。
        // 可用内存不足时硬上会被 LMK 整进程杀（表现为 App 从桌面消失）。先挡一道，明确回报。
        val availMb = availMemMb()
        if (availMb in 1..399) {
            loading = false
            lastError = "内存不足（可用 ${availMb}MB，需≥400MB）。请关掉其他 App 再试"
            Diag.step(ctx, "voice.start 被内存闸门拦下：${availMb}MB")
            notifyState()
            return "lowmem"
        }
        Thread {
            try {
                val app = ctx.applicationContext
                Diag.step(ctx, "开始 releaseAssets TTS")
                val ttsDir = releaseAssets(app, ASSET_TTS, "vits-aishell3.onnx")
                Diag.step(ctx, "TTS 释放完 → 开始 ASR")
                val asrDir = releaseAssets(app, ASSET_ASR, "encoder-epoch-99-avg-1.int8.onnx")
                Diag.step(ctx, "ASR 释放完 → VAD")
                val vadPath = releaseSingle(app, ASSET_VAD, "silero_vad.onnx", asrDir)
                if (ttsDir.isEmpty() || asrDir.isEmpty() || vadPath.isEmpty()) {
                    throw IllegalStateException("模型释放失败（tts=$ttsDir asr=$asrDir vad=$vadPath）")
                }
                Diag.step(ctx, "模型就位 → buildLlm")
                val llm = buildLlm(app)
                val hotwords = buildHotwords(app)
                Diag.step(ctx, "热词：" + (if (hotwords.isBlank()) "无" else hotwords))
                llmRef = llm
                // 2026-12-17 s56：每次开新通话都把跨轮历史清回只有 system 一条，
                // 否则上一次通话的对话会留本地 session 里（keep_history=true）→ 称呼错乱/记忆串台。
                try { llm.resetConversation() } catch (_: Throwable) {}
                Diag.step(ctx, "构造 VoiceEngineListen（加载 native 库+模型，内存峰值点）")
                val built = VoiceEngineListen(
                    ctx = app,
                    config = VoiceConfig(
                        vadModelPath = vadPath,
                        asrModelDir = asrDir,
                        ttsModelDir = ttsDir,
                        sampleRate = 16000,
                        // 2026-12-12：音色设置持久化（道友要带感情的语音，也要能挑声音）
                        emotionVoice = emotionVoice,
                        fixedSpeaker = fixedSpeaker,
                        hotwordsFile = hotwords
                    ),
                    llm = llm
                )
                built.setOnPartial { t -> lastPartial = t; notifyState() }
                built.setOnUtterance { t -> lastUtterance = t; notifyState() }
                // 2026-12-08：补上 onHangup 接线。之前 VoiceController 定义了 onHangup 回调，
                // 但从未 built.setOnHangup 注册到引擎 → 识别到「拜拜/再见」后 hangupCb 为 null，
                // 什么也不发生 → 不散回太极球（道友实测）。
                built.setOnHangup {
                    try { onHangup?.invoke() } catch (_: Throwable) {}
                    try { onOverlayHangup?.invoke() } catch (_: Throwable) {}
                }
                built.setOnLog { m -> Log.i(TAG, m) }
                built.setStateListener { st -> onState?.invoke(st); notifyState() }
                built.start()
                Diag.step(ctx, "VoiceEngineListen.start 完成 → listen")
                engine = built
                loading = false
                built.listen()
                notifyState()
                Diag.step(ctx, "voice 就绪，正在听")
            } catch (t: Throwable) {
                loading = false
                lastError = t.message ?: t.javaClass.simpleName
                Diag.crash(ctx, t)
                Log.e(TAG, "引擎初始化失败", t)
                notifyState()
            }
        }.start()
        return "loading"
    }

    fun stop() {
        try { engine?.stop() } catch (_: Throwable) {}
        // 2026-12-17 s56：挂断即清本地模型会话历史，下一次通话是干净的（否则上轮对话会串台）。
        // 引擎实例保留（下次 start 走 engine!=null 分支直接 listen），所以清历史必须在这里做。
        try { llmRef?.resetConversation() } catch (_: Throwable) {}
    }

    /**
     * 2026-12-08：模型预热。道友反馈「第一次进通话用不了，第二次才行」——
     * 首次要拷 141MB 模型(tts/asr/vad)到 filesDir，慢且与引擎加载抢内存。
     * 这里 App 启动后后台线程先幂等地把模型拷好（不建引擎、不吃 850MB），
     * 进通话时直接跳过拷贝，首次就快。已有最新模型时会秒跳，无副作用。
     */
    fun prewarm(ctx: Context) {
        Thread({
            try {
                val app = ctx.applicationContext
                loadPref(ctx)   // 2026-12-12：预热也可能先于 start 建引擎，这里一并读回音色
                // 仅当三套模型尚未就位时才拷（releaseAssets 内部有哨兵校验，幂等）
                // 2026-12-12：TTS 哨兵从 model.onnx 换成 vits-aishell3.onnx（新模型文件名）。
                // 原因：旧机器上 model.onnx 已存在，与新 assets 大小永不相等 → 每次重拷；
                // 且 SherpaTtsEngine 优先选 vits-aishell3.onnx，哨兵不对齐会让人误判“没换模型”。
                Diag.step(ctx, "模型预热：检查/拷贝 tts/asr/vad")
                val ttsDir = releaseAssets(app, ASSET_TTS, "vits-aishell3.onnx")
                val asrDir = releaseAssets(app, ASSET_ASR, "encoder-epoch-99-avg-1.int8.onnx")
                val vadPath = releaseSingle(app, ASSET_VAD, "silero_vad.onnx", asrDir)
                Diag.step(ctx, "模型预热完成 tts=${if (ttsDir.isEmpty()) "缺" else "ok"} asr=${if (asrDir.isEmpty()) "缺" else "ok"} vad=${if (vadPath.isEmpty()) "缺" else "ok"}")
            } catch (t: Throwable) {
                Diag.step(ctx, "模型预热失败：${t.message}")
            }
        }, "voice-prewarm").start()
    }

    fun interrupt() {
        try { engine?.interrupt() } catch (_: Throwable) {}
    }

    fun destroy() {
        // 2026-12-09：挂断时彻底释放（stop + close 关线程池）。
        // 关键：close()/stop() 内部会 join 采集线程、等 work 队列，绝不能在 main 线程同步跑，
        // 否则点挂断瞬间 ANR。引擎已置 null 立即让 UI 看到「已停」，真正的释放丢后台。
        val old = engine
        engine = null
        val c = lastCtx
        if (old == null) return
        Thread {
            try { old.close() } catch (_: Throwable) {}
            c?.let { Diag.step(it, "voice.destroy 已释放引擎（stop+close）") }
        }.start()
    }

    private fun notifyState() {
        val st = engine?.state ?: VoiceState.IDLE
        onState?.invoke(st)
        try { onOverlayState?.invoke(st.name) } catch (_: Throwable) {}
    }

    /** 读 /proc/meminfo 的 MemAvailable（MB）；读不到返回 -1。 */
    private fun availMemMb(): Int = try {
        var kb = -1L
        java.io.File("/proc/meminfo").forEachLine { ln ->
            if (ln.startsWith("MemAvailable")) {
                val m = Regex("(\\d+)").find(ln); if (m != null) kb = m.groupValues[1].toLong()
            }
        }
        if (kb < 0) -1 else (kb / 1024).toInt()
    } catch (_: Throwable) { -1 }

    /**
     * LLM：走本机回环 HTTP 到自己的 :18800 网关。
     * 直接复用 voice-core 的 GatewayLlmStream（插件版实测跑通的实现），
     * 只是把端点从 ContentProvider 桥换成进程内 GatewayLauncher 取（同 App，不必跨进程）。
     * 真实模型名：从 BrainStore 当前 provider 取，填进 x-openclaw-model 头。
     */
    private fun buildLlm(app: Context): com.xundao.voice.core.LlmStream {
        // 2026-12-22 S108b：外套 VoiceFastLlm —— 语音里也能走 Freefall 式快命令 + 手机操作。
        val base: com.xundao.voice.core.LlmStream = if (BrainStore.get(app).isLocalActive()) {
            val mid = BrainStore.get(app).activeModel()
            if (com.xundao.direct.LocalModelStore.isReady(app, mid)) {
                Diag.step(app, "语音 LLM：本地模型 $mid")
                com.xundao.direct.LocalLlmStream(app, mid)
            } else {
                Diag.step(app, "本地模型 $mid 未就绪，回退网关")
                buildGatewayVoice(app, null, "voice-pet")
            }
        } else buildGatewayVoice(app, null, "voice-pet")
        Diag.step(app, "语音 LLM：已接快路径（InstantKit）+ 手机任务路由，工具已开放")
        return VoiceFastLlm(app, base) {
            buildGatewayVoice(app, VOICE_PHONE_PROMPT, VoiceFastLlm.PHONE_SESSION)
        }
    }

    private fun buildGatewayVoice(app: Context, prompt: String?, sessionKey: String): com.xundao.voice.core.LlmStream {
        val gw = GatewayLauncher.get(app)
        val port = gw.port()
        val token = gw.token()
        val model = currentModelName(app)
        val ep = com.xundao.voice.core.GatewayBridgeClient.Endpoint(
            url = "http://127.0.0.1:$port",
            token = token,
            port = port,
            version = NativeBridge.VERSION,
            model = model
        )
        return com.xundao.voice.core.GatewayLlmStream(
            appContext = app,
            bridge = com.xundao.voice.core.GatewayBridgeClient("", ""),  // 不走桥：fixedEndpoint 已给定
            model = model,
            sessionKey = sessionKey,
            fixedEndpoint = ep,
            systemPrompt = prompt ?: com.xundao.voice.core.VOICE_SYSTEM_PROMPT
        )
    }

    /** 从 BrainStore 取当前主模型的完整 id（provider/model 形式，与网关 x-openclaw-model 头一致）。 */
    /**
     * 网关的 x-openclaw-model 头要的是「provider/model」（如 stepfun/step-3.7-flash），
     * 而 BrainStore 里 activeModel 只是裸模型 id（如 step-3.7-flash）→ 原来直接传裸名
     * 被网关 parseModelRef 当成 deepseek/step-3.7-flash → 400 not allowed → 语音的网关
     * 链路（复杂手机任务 / API 闲聊）全部静默失败。这里补上 provider 前缀。
     * 本地模型（mnn-local）不是网关口，返回空串让网关照它的默认 API 模型走。
     */
    private fun currentModelName(app: Context): String {
        return try {
            val bs = BrainStore.get(app)
            if (bs.isLocalActive()) return ""
            val act = bs.active()
            val id = act.optString("id").trim()
            val m = act.optString("model").trim()
            when {
                m.isEmpty() -> ""
                m.contains("/") -> m
                id.isNotEmpty() -> "$id/$m"
                else -> m
            }
        } catch (_: Throwable) { "" }
    }

    /**
     * 2026-12-24 S129：ASR 热词文件。抄 sherpa-onnx 的 hotwords + modified_beam_search：
     * 把人名（通讯录 + 以前纠正过的名字）作为上下文偏置，源头上少听错。
     * 文件格式：一行一个短语、按字拆 token 用空格隔开（中文 zipformer tokens 就是单字）。
     */
    private fun buildHotwords(ctx: Context): String {
        return try {
            val names = LinkedHashSet<String>()
            names.addAll(listOf("微信", "支付宝", "抖音", "淘宝", "相机", "设置"))
            try {
                val f = File(ctx.filesDir, "voice/names.txt")
                if (f.exists()) f.forEachLine { if (it.isNotBlank()) names.add(it.trim()) }
            } catch (_: Throwable) {}
            // 通讯录（需授权；没授权就只用已学名字，不报错）
            if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                try {
                    val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                    val cols = arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                    ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val n = c.getString(0)?.trim() ?: continue
                            if (n.length in 2..8) names.add(n)
                        }
                    }
                } catch (_: Throwable) {}
            }
            val out = File(ctx.filesDir, "voice/hotwords.txt")
            out.parentFile?.mkdirs()
            val sb = StringBuilder()
            for (n in names) {
                val toks = n.filter { it.isLetterOrDigit() }.map { it.toString() }.take(12)
                if (toks.size >= 2) sb.append(toks.joinToString(" ")).append('\n')
            }
            out.writeText(sb.toString())
            if (sb.isEmpty()) "" else out.absolutePath
        } catch (_: Throwable) { "" }
    }

    /** 学会一个新的正确名字（纠正时 / 发成功时），下次建引擎进热词。 */
    fun learnName(ctx: Context, name: String) {
        try {
            val n = name.trim()
            if (n.isEmpty() || n.length > 10) return
            val f = File(ctx.filesDir, "voice/names.txt")
            f.parentFile?.mkdirs()
            val old = if (f.exists()) f.readText() else ""
            if (old.lines().any { it.trim() == n }) return
            f.appendText((if (old.isEmpty() || old.endsWith("\n")) "" else "\n") + n + "\n")
        } catch (_: Throwable) {}
    }

    // ---------------- 模型释放 ----------------

    private fun voiceRoot(ctx: Context) = File(ctx.filesDir, "voice")

    private fun releaseAssets(ctx: Context, assetDir: String, sentinel: String): String {
        val root = voiceRoot(ctx)
        val dest = File(root, assetDir)
        val marker = File(dest, sentinel)
        val assetSize = assetSize(ctx, "$assetDir/$sentinel")
        if (assetSize <= 0) {
            Log.w(TAG, "assets/$assetDir 为空")
            return ""
        }
        if (marker.exists() && marker.length() == assetSize) {
            Log.i(TAG, "$assetDir 已是最新，跳过拷贝")
            return dest.absolutePath
        }
        dest.mkdirs()
        val names = ctx.assets.list(assetDir) ?: emptyArray()
        Log.i(TAG, "拷贝 $assetDir（${names.size} 个文件）→ $dest")
        for (n in names) {
            copyAsset(ctx, "$assetDir/$n", File(dest, n))
        }
        return dest.absolutePath
    }

    private fun releaseSingle(ctx: Context, assetDir: String, fileName: String, intoDir: String): String {
        val out = File(intoDir, fileName)
        val assetSize = assetSize(ctx, "$assetDir/$fileName")
        if (assetSize <= 0) return ""
        if (out.exists() && out.length() == assetSize) return out.absolutePath
        out.parentFile?.mkdirs()
        copyAsset(ctx, "$assetDir/$fileName", out)
        return out.absolutePath
    }

    private fun assetSize(ctx: Context, path: String): Long = try {
        ctx.assets.openFd(path).use { it.length }
    } catch (e: Exception) {
        try { ctx.assets.open(path).use { it.available().toLong() } } catch (e2: Exception) { -1L }
    }

    private fun copyAsset(ctx: Context, assetPath: String, dest: File) {
        ctx.assets.open(assetPath).use { ins ->
            dest.outputStream().use { outs -> ins.copyTo(outs, 64 * 1024) }
        }
    }
}

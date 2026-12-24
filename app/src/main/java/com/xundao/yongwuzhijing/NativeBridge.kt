package com.xundao.yongwuzhijing

import android.content.Context
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * WebView ↔ Kotlin 桥梁（v5）
 *
 * 职责：
 *  - 启动页入口
 *  - 网关控制 / 探活 / 诊断 / 日志
 *  - 提供商（"脑"）配置：增删改 + 生效（写 openclaw.json 并重启网关）
 *  - 会话：读 OpenClaw 原生会话（jsonl），聊天写入同一会话
 *  - 对话：同步 HTTP，流式通过轮询 streamRead 实现
 *
 * JS 侧一律用 YWZJ.bridge（JSON 字符串 + invoke 通道），本类的 @JavascriptInterface 只保留基础方法。
 */
class NativeBridge(private val context: Context) {

    companion object {
        private val cache = ConcurrentHashMap<String, Any?>()
        private val pool = Executors.newCachedThreadPool()
        const val VERSION = "5.0.0"
    }

    private val gw get() = GatewayLauncher.get(context)

    init {
        // 2026-12-05：让 InternalDiag 能读到网关日志（流里出现 "internal error" 时去查真因）
        try { InternalDiag.attach(context) } catch (_: Throwable) {}
    }
    private val store get() = BrainStore.get(context)

    // ================= 启动 =================

    @JavascriptInterface fun enterMain(): String = "ok"
    fun appVersion(): String = VERSION

    // ================= 通用 invoke（JSON 进 JSON 出） =================

    @JavascriptInterface
    fun invoke(domain: String, action: String, argsJson: String?): String {
        val args = try {
            if (argsJson.isNullOrBlank()) JSONObject() else JSONObject(argsJson)
        } catch (t: Throwable) { JSONObject() }
        val out = try {
            when (domain) {
                "gateway" -> gateway(action, args, context)
                "brain" -> brain(action, args, context)
                "chat" -> chat(action, args, context)
                "gw" -> gw(action, args, context)
                "session" -> session(action, args)
                "diag" -> diag(action, args)
                "ui" -> ui(action, args)
                "skill" -> skill(action, args)
                "wallet" -> wallet(action, args)
                "retrieve" -> retrieve(action, args)
                "kb" -> kb(action, args)
                "search" -> search(action, args)
                "launch" -> launch(action, args, context)
                "voice" -> voice(action, args, context)
                "mem" -> mem(action, args)
                "tool" -> tool(action, args)
                "proj" -> proj(action, args)
                "shell" -> shell(action, args)
                else -> err("未知域: " + domain)
            }
        } catch (t: Throwable) {
            err(t.javaClass.simpleName + ": " + (t.message ?: ""))
        }
        return out
    }

    // ================= launch =================
    //
    // 2026-12-02（道友：“为什么你能做它做不到”）：
    // 网关 agent 在 App 进程里跑，**没有能力拉起别的 App**（exec 被华为 ROM 拒，已记 F39）。
    // 所以“播放某首歌”这类需求，模型再聪明也只能说“你手动打开”。
    // 这里给前端一个直接的 intent 通道，UI 侧可以一键跳转。
    //
    // 注意：这是 **App 自己发 intent**，用的是 App 的 uid，不是网关子进程。
    // 只开放"打开某个包"和"搜一个 query"两种，不做任意 intent —— 任意 intent 等于后门。
    private fun launch(action: String, a: JSONObject, ctx: android.content.Context): String {
        // 2026-12-02：CI 报 "Returns are not allowed for functions with expression body"。
        // 块体内不能用 return 已经从 `= when {…}` 改成普通块体，
        // 但里面仍有 return —— 一并改成 when 表达式直接返回值。
        return when (action) {
        "app" -> {
            val pkg = a.optString("pkg").trim()
            if (pkg.isBlank()) err("缺少 pkg")
            else try {
                val it = ctx.packageManager.getLaunchIntentForPackage(pkg)
                if (it == null) err("未安装或无可启动入口: " + pkg)
                else {
                    it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (a.optString("q").isNotBlank()) {
                        // 部分播放器/浏览器认 ACTION_SEARCH
                        it.action = android.content.Intent.ACTION_SEARCH
                        it.putExtra(android.app.SearchManager.QUERY, a.optString("q"))
                    }
                    ctx.startActivity(it)
                    ok(JSONObject().put("opened", pkg))
                }
            } catch (t: Throwable) {
                err("拉起失败: " + t.javaClass.simpleName)
            }
        }
        "installed" -> {
            // 给模型/前端查“手机上到底装了什么播放器”
            val want = a.optString("match")
            val pm = ctx.packageManager
            val list = JSONArray()
            pm.getInstalledApplications(0).forEach { ai ->
                val n = pm.getApplicationLabel(ai).toString()
                if (want.isBlank() || ai.packageName.contains(want, true) || n.contains(want, true)) {
                    list.put(JSONObject().put("pkg", ai.packageName).put("label", n))
                }
            }
            ok(JSONObject().put("items", list))
        }
        else -> err("未知 launch 动作: " + action)
        }
    }

    // ================= search =================

    /**
     * 本机搜索。不走网关的 web_search（它默认后端 DuckDuckGo 在国内直接不通），
     * 走 SearchKit 的 bing → baidu → sogou 降级链。
     *
     * actions:
     *   web   { q, count?, engine? }  → { ok, engine, items:[{title,url,snippet}] }
     *   ctx   { q, count? }           → { ok, text }  （整理成给模型看的段落）
     */
    private fun search(action: String, a: JSONObject): String = when (action) {
        "web" -> ok(SearchKit.search(
            context,
            a.optString("q"),
            a.optInt("count", 8),
            a.optString("engine", "auto")
        ))
        "ctx" -> {
            val r = SearchKit.search(context, a.optString("q"), a.optInt("count", 6), a.optString("engine", "auto"))
            ok(JSONObject().put("text", SearchKit.asContext(r)).put("raw", r))
        }
        else -> err("未知 search 动作: " + action)
    }

    // ================= gateway =================

    // 2026-12-05 道友报「进程一直存活，但 HTTP 灯经常变颜色」：
    // 根因是这一盏灯原来**每次问状态都当场探一次端口**（开一次 TCP）。
    // 网关正忙、刚 GC、backlog 瞬时满，那一次探测就超时 → 灯变红；
    // 下一次探又通 → 灯又绿。网络没断，是**探测抖动被当成了状态变化**。
    // 这和 isRunning 的抖动是同一类病：瞬时失败 ≠ 状态改变。
    //
    // 修法：迟滞（hysteresis）。连续 3 次探不通才算 down，
    // 探通一次立刻回升。中间过程保持上次结论，不刷中间态。
    private var httpFailStreak = 0
    private var httpLastOk = true

    @Synchronized
    private fun httpHealthy(): Boolean {
        if (!gw.isRunning()) { httpFailStreak = 0; httpLastOk = true; return true }
        // 2026-12-07：启动空窗期（进程活但端口还没起来）不算"挂了"。
        // 刚启动的 1~3 秒内 probePort 必然 false，若照红就是"前期频繁变红"的根因。
        if (gw.isStarting) { httpFailStreak = 0; return httpLastOk }
        return try {
            val okNow = gw.probePort(gw.port())
            if (okNow) {
                httpFailStreak = 0
                httpLastOk = true
            } else {
                httpFailStreak++
                // 连续 3 次（约 3 个轮询周期）都不通，才承认真挂了
                if (httpFailStreak >= 3) httpLastOk = false
            }
            httpLastOk
        } catch (t: Throwable) { httpLastOk }
    }

    private fun gateway(action: String, a: JSONObject, c: Context): String = when (action) {
        "status" -> ok(JSONObject()
            .put("running", gw.isRunning())
            .put("starting", gw.isStarting)
            .put("port", gw.port())
            .put("procAlive", gw.procAlive())
            // 2026-12-05：三盏灯的 HTTP 那一盏。带迟滞，不再因单次探测失败变红。
            // 未运行时返回 null（UI 显示 idle，不谎报 off）。
            .put("http", if (gw.isRunning()) httpHealthy() else JSONObject.NULL)
            .put("err", gw.lastError())
            .put("pid", gw.pid()))
        "start" -> ok(JSONObject().put("ok", gw.start()).put("err", gw.lastError()).put("ms", 0))
        "stop" -> { gw.stop(); ok(JSONObject().put("ok", true)) }
        "restart" -> ok(JSONObject().put("ok", gw.restart()).put("err", gw.lastError()))
        "info" -> ok(gw.diagJson(context))
        // 2026-12-01：网络自检 —— 用本 App 自己的 node 发一次真实请求，
        // 把完整错误栈显示出来。日志里只有 “Connection error.” 这种一句话，
        // 根本看不出是 DNS、TLS 还是超时。
        "netcheck" -> ok(gw.netCheck(a.optString("url", "https://api.stepfun.com/v1/models")))
        // 2026-12-01：链路中间有人替证书（SELF_SIGNED_CERT_IN_CHAIN）。
        // 默认只拼信任库（安全）；实在拼不上时允许手动放宽，重启后生效。
        "setTls" -> {
            val on = a.optBoolean("on", false)
            context.getSharedPreferences("gw", Context.MODE_PRIVATE).edit().putBoolean("tlsRelaxed", on).apply()
            ok(JSONObject().put("ok", true).put("tlsRelaxed", on))
        }
        "getTls" -> ok(JSONObject().put("tlsRelaxed",
            context.getSharedPreferences("gw", Context.MODE_PRIVATE).getBoolean("tlsRelaxed", false)))
        "log" -> {
            val n = a.optInt("lines", 200)
            ok(JSONObject().put("text", Tail.read(gw.logFile(), n)))
        }
        "clearLog" -> { gw.logFile().writeText(""); ok(JSONObject()) }
        else -> err("未知 gateway 动作")
    }

    // ================= brain =================

    private fun brain(action: String, a: JSONObject, c: Context): String = when (action) {
        "list" -> ok(JSONObject()
            .put("providers", store.listProviders())
            .put("active", store.active()))
        "addProvider" -> ok(JSONObject().put("ok", store.addProvider(a))) // 不直接生效，等 apply
        "updateProvider" -> ok(JSONObject().put("ok", store.updateProvider(a)))
        "removeProvider" -> ok(JSONObject().put("ok", store.removeProvider(a.optString("id"))))
        "apply" -> {
            val id = a.optString("id")
            val model = a.optString("model")
            // 2026-12-17 s56：本地模型（mnn-local）是进程内推理的假 provider，
            // 不能走 store.apply（那会把 mnn-local 写进 openclaw.json → 网关判 api 非法退不启动，
            // 也不会触发 isLocalActive() 广播）。直接 applyLocal。
            if (id == "mnn-local") {
                val m = if (model.isNotBlank()) model else store.activeModel()
                val okLocal = store.applyLocal(m)
                ok(JSONObject().put("ok", okLocal).put("async", false).put("err", ""))
            } else {
            val okApply = store.apply(id, model)
            if (okApply) {
                // 2026-12-01：以前这里同步 gw.restart()（停进程 + sleep 1.2s + 起进程 + 等端口），
                // 整段跑在 WebView 的 JS 调用线程上 → 界面卡死，点完什么都点不动。
                // 现在配置写完立刻返回，重启丢后台；前端轮询 gateway.status 看结果。
                pool.execute {
                    try { gw.restart() } catch (t: Throwable) {
                        Boot.trace(context, "apply 后台重启失败: " + t.message)
                    }
                }
                ok(JSONObject().put("ok", true).put("restarted", true).put("async", true).put("err", ""))
            } else err("应用失败: 提供商不存在或缺少地址/模型")
            }
        }
        "preset" -> {
            val pid = a.optString("id")
            val p = BrainStore.presetById(pid)
            if (p == null) err("没有这个预设: " + pid)
            else ok(JSONObject().put("provider", p))
        }
        "presets" -> ok(JSONObject().put("items", BrainStore.presets()))
        "scanLocal" -> {
            val hs = ArrayList<String>()
            a.optJSONArray("hosts")?.let { for (i in 0 until it.length()) hs.add(it.optString(i)) }
            // 默认再探一下本机网关所在网卡的常见局域网地址（.1 和自身 IP）
            ok(store.scanLocal(hs))
        }
        "probe" -> ok(store.probe(a.optString("id"), a.optString("model")))
        "models" -> ok(store.fetchModels(a.optString("id")))
        "importEnv" -> ok(JSONObject().put("providers", store.importEnv()))

        // ---------------- 本地模型（MNN，内置引擎） ----------------
        // 2026-12-12：不靠外部推理服务，模型文件下到 files/llm/<id>/，用包内 libmnnllmapp.so 推理。
        "localList" -> {
            // 2026-12-21 s66：只留一个内置模型。旧的目录删掉，active 指向旧模型的改指唯一的新模型。
            try {
                com.xundao.direct.LocalModelStore.cleanupLegacy(c)
                val bs = BrainStore.get(c)
                if (bs.isLocalActive() && com.xundao.direct.LocalModelStore.CATALOG.none { it.id == bs.activeModel() }) {
                    bs.applyLocal(com.xundao.direct.LocalModelStore.CATALOG[0].id)
                }
            } catch (_: Throwable) {}
            val arr = JSONArray()
            for (e in com.xundao.direct.LocalModelStore.CATALOG) {
                arr.put(JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("note", e.note)
                    .put("bytes", e.bytes)
                    .put("installed", com.xundao.direct.LocalModelStore.isReady(c, e.id))
                    .put("downloaded", com.xundao.direct.LocalModelStore.installedBytes(c, e.id))
                    .put("downloading", com.xundao.direct.LocalModelStore.isDownloading(e.id)))
            }
            ok(JSONObject().put("items", arr))
        }
        "localDownload" -> {
            val id = a.optString("id")
            if (id.isBlank()) err("缺少模型 id") else {
                if (com.xundao.direct.LocalModelStore.isReady(c, id)) {
                    ok(JSONObject().put("ready", true).put("msg", "已下载"))
                } else if (com.xundao.direct.LocalModelStore.isDownloading(id)) {
                    ok(JSONObject().put("started", true).put("msg", "已在下载中"))
                } else {
                    // 同步下载会卡住 WebView 调用；丢后台线程，前端轮询 localList 看进度
                    Thread({
                        val e = com.xundao.direct.LocalModelStore.CATALOG.firstOrNull { it.id == id }
                        val r = com.xundao.direct.LocalModelStore.download(c, id, e) { done, total, file ->
                            Diag.step(c, "本地模型下载 $file $done/$total")
                        }
                        Diag.step(c, "本地模型下载结束 id=$id ok=$r")
                    }, "local-dl").start()
                    ok(JSONObject().put("started", true))
                }
            }
        }
        "localRemove" -> ok(JSONObject().put("ok", com.xundao.direct.LocalModelStore.remove(c, a.optString("id"))))
        "localUse" -> {
            // 把本地模型注册成一个 provider（baseUrl 用 local://，判定用 id 前缀），并切过去。
            val id = a.optString("id")
            if (id.isBlank()) err("缺少模型 id") else if (!com.xundao.direct.LocalModelStore.isReady(c, id)) {
                err("模型还没下载完")
            } else {
                val pid = "mnn-local"
                val prov = JSONObject()
                    .put("id", pid)
                    .put("name", "本地模型（MNN）")
                    .put("baseUrl", "local://mnn")
                    .put("api", "local-mnn")
                    .put("key", "")
                    .put("models", JSONArray().put(JSONObject().put("id", id).put("name", id)))
                store.addProvider(prov)
                val applied = store.applyLocal(id)
                ok(JSONObject().put("applied", applied).put("provider", pid).put("model", id))
            }
        }
        else -> err("未知 brain 动作")
    }

    // ================= chat =================

    private fun chat(action: String, a: JSONObject, c: Context): String = when (action) {
        // 2026-12-01：聊天发图。图片以 base64 传进来（WebView 读文件受限于 FileProvider，
        // 用系统选择器 + JS 读 base64 最稳），存到 files/attachments/ 下，返回绝对路径给 send 引用。
        "attach" -> {
            try {
                val b64 = a.optString("data").substringAfter(",")
                val mime = a.optString("mime", "image/jpeg")
                if (b64.isBlank()) {
                    err("图片数据为空")
                } else {
                    val ext = when {
                        mime.contains("png") -> "png"
                        mime.contains("webp") -> "webp"
                        mime.contains("gif") -> "gif"
                        else -> "jpg"
                    }
                    val dir = File(gw.root, "attachments").apply { mkdirs() }
                    val f = File(dir, "img-" + System.currentTimeMillis() + "-" + (1000..9999).random() + "." + ext)
                    f.writeBytes(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP))
                    ok(JSONObject().put("path", f.absolutePath).put("size", f.length())
                        .put("data", "data:" + mime + ";base64," + android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))
                        .put("mime", mime))
                }
            } catch (t: Throwable) { err("写入附件失败: " + t.message) }
        }
        // 2026-12-02：视频抽帧。模型没有原生的视频输入（能收视频的只有 Gemini/GPT 原生接口，
        // 而我们走的是通用 chat/completions），所以把视频拆成几帧静态图送给模型。
        // 帧数：首/1/4/1/2/3/4/尾，最多 5 帧；时长超过 3 分钟只取前 3 分钟。
        // 抽帧失败必须明确报错，不许「假装成功返回空」——那是和当年静默丢图一样的坑。
        "attachVideo" -> {
            try {
                val b64 = a.optString("data").substringAfter(",")
                if (b64.isBlank()) {
                    err("视频数据为空")
                } else {
                    val dir = File(gw.root, "attachments").apply { mkdirs() }
                    val src = File(dir, "vid-" + System.currentTimeMillis() + "-" + (1000..9999).random() + ".mp4")
                    src.writeBytes(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP))
                    val frames = extractVideoFrames(src, 5)
                    src.delete() // 原始视频不留（几十 MB，没意义）
                    if (frames.isEmpty()) {
                        err("无法从视频里取到画面（格式不支持或文件损坏）")
                    } else {
                        val arr = JSONArray()
                        for (f in frames) {
                            arr.put(JSONObject()
                                .put("path", f.absolutePath)
                                .put("data", "data:image/jpeg;base64," + android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))
                                .put("mime", "image/jpeg"))
                        }
                        ok(JSONObject().put("frames", arr).put("count", arr.length()))
                    }
                }
            } catch (t: Throwable) { err("视频处理失败: " + (t.message ?: t.javaClass.simpleName)) }
        }
        "send" -> ok(beginChat(a))
        // 2026-12-02 卡顿根因：以前 "send" 里同步跑 beginChat，其中包含搜索
        // （bing→百度→sogou，每个都要联网，最坏 3~5 秒）和 gateway.status 等。
        // 这些都跑在 WebView 的 JS 调用线程上 → 点发送后界面直接冻住。
        // 改成：先把句柄建好、立刻返回 id，搜索+发起请求全丢到后台线程。
        // 界面拿到 id 就能上屏气泡、开始轮询，不会卡死。
        "sendAsync" -> {
            val hid = "s" + System.nanoTime().toString(36)
            // 2026-12-05：以前这里 `ifBlank { gw.newSessionId() }` —— 前端一旦漏传/传空，
            // 就**每发一条消息就新开一个会话**。这与「自动新开会话」的症状完全一致。
            // 现在：空则一律回退到固定主会话 'main'，绝不隐式新建。
            // 新建会话只能由用户点「新对话」（走 session new → createSession）触发。
            val sid = a.optString("sessionId").trim().ifBlank { "main" }
            val h = StreamHandle(hid, sid)
            cache["stream:" + hid] = h
            val args = JSONObject(a.toString())
            pool.execute {
                try {
                    beginChat(args, h)
                } catch (t: Throwable) {
                    h.fail("发送失败: " + (t.message ?: t.javaClass.simpleName))
                }
            }
            ok(JSONObject().put("ok", true).put("id", hid).put("sessionId", h.sessionId))
        }
        "streamRead" -> {
            val id = a.optString("id")
            val h = cache["stream:" + id] as? StreamHandle
            if (h == null) err("流不存在") else ok(h.snapshot())
        }
        "streamStop" -> {
            val h = cache.remove("stream:" + a.optString("id")) as? StreamHandle
            h?.cancel()
            // 2026-12-22 S107：网关 agent 在网关进程里循环跑工具，断开 SSE 停不住它
            // → 必须另发 WS RPC chat.abort，否则会继续操作屏幕。
            if (h != null && h.gwRun) { try { gw.abortSession(h.sessionId) } catch (_: Throwable) {} }
            ok(JSONObject().put("ok", true))
        }
        "abort" -> {
            for (k in cache.keys.toList()) {
                if (k.startsWith("stream:")) {
                    val h = cache.remove(k) as? StreamHandle
                    h?.cancel()
                    if (h != null && h.gwRun) { try { gw.abortSession(h.sessionId) } catch (_: Throwable) {} }
                }
            }
            ok(JSONObject().put("ok", true))
        }
        else -> err("未知 chat 动作")
    }

    /**
     * 三档策略：
     *  - direct：直连提供商（OpenAI 兼容 SSE，带现场推理）
     *  - gateway_stream：网关 /v1/chat/completions（会话原生，无推理中间态）
     *  - gateway_cli：SDK 型提供商（Anthropic/GLM/混元…），走 openclaw agent，轮询 jsonl
     */
    /**
     * 2026-12-02：beginChat 重构成「可先建句柄、后填内容」。
     * 无 h 参数时保持老行为（自建句柄），供其他地方直接调。
     */
    private fun beginChat(a: JSONObject): JSONObject {
        // 同上：空 sessionId 不新建，回退主会话
        val sessionId = a.optString("sessionId").trim().ifBlank { "main" }
        return beginChat(a, StreamHandle("s" + System.nanoTime().toString(36), sessionId))
    }

    /**
     * h 由调用方预先建好并已放进 cache（sendAsync 就是这么做的），
     * 这样界面能先拿到 id 上屏，搜索/联网在后台跑，不阻塞 UI 线程。
     */
    private fun beginChat(a: JSONObject, h: StreamHandle): JSONObject {
        val sessionId = h.sessionId
        val text = a.optString("text").trim()
        // 2026-12-01：本轮图片（本地绝对路径）。有图时文本可为空。
        val imgPath = a.optString("image").trim()
        val imgMime = a.optString("mime", "image/jpeg")
        // 2026-12-02：视频抽帧后，第一帧在 image，其余在 images[] 里
        val imgPaths = ArrayList<String>()
        if (imgPath.isNotBlank()) imgPaths.add(imgPath)
        a.optJSONArray("images")?.let { for (i in 0 until it.length()) { val x = it.optString(i).trim(); if (x.isNotBlank()) imgPaths.add(x) } }
        val mode = a.optString("mode", "auto")
        // 2026-12-02：联网搜索开关。
        // 为什么放在这里而不是让模型自己调 web_search：网关默认后端 DuckDuckGo 在国内
        // DNS 直接被拒（实测 ECONNREFUSED），模型调 web_search 必然失败，然后它会
        // 拿「搜索失败」当结论继续编。改成：开关打开时先在本地搜一遍，
        // 把结果作为事实依据直接塞进本轮上下文——用户看到的就是「它真的查了」。
        val userText = text
        // 2026-12-21：进化机制 —— 用户纠正/教新东西时自动记一条教训（下次提示词里带上）。
        if (text.isNotBlank() && Knowledge.isCorrection(text)) {
            try {
                val prev = gw.lastAssistantText(sessionId)
                if (prev.isNotBlank()) Knowledge.recordCorrection(context, text, prev)
            } catch (_: Throwable) {}
        }
        // 2026-12-02 道友点破：不能发什么都搜一遍。
        // 现在两道门：① web 开关（默认开）② Knowledge.needSearch 判断这句话该不该查。
        // 闲聊/算数/操作指令/写代码 → 一次网络请求都不发；查了还搜不对 → 明说没查到。
        // 2026-12-04 道友定：不再用「关键词表猜要不要搜」。
        // 那是笨办法 —— 猜错就把整句丢给必应，猜对也只会搜不会想。
        // 寻道从来没干过这件事：它把完整历史发给模型，搜索做成工具，
        // 由模型自己判断「这句话在问什么、要不要查、查什么词」。
        // 这里保留 web 开关：关掉时沿用旧行为（不预先搜），
        // 开的时候也不再预先搜 —— 一律交给 ToolLoop 里的 search_web。
        // 2026-12-02：句柄由 sendAsync 预先建好（已入 cache），这里不再重复创建
        val hid = h.id
        // 2026-12-03：把本轮用户发言落进当天流水（memory/YYYY-MM-DD.md）。
        // 天道/寻道的连续性就靠这个；App 以前连「昨天聊了什么」都留不下。
        // 只记用户侧，助手回复由会话 jsonl 保底，避免记忆文件被长回复灌满。
        if (text.isNotBlank()) {
            try { Knowledge.appendDaily(context, "用户：" + text.replace(Regex("\\s+"), " ").take(200)) } catch (_: Throwable) {}
        }
        // 2026-12-22 S108：Freefall 式免模型快路径。
        // 单动作命令（打开XX / 返回 / 看屏幕 / 下滑 / 点 x y / 输入 xx / 再来一次）
        // 本地语法表直接命中就当场执行（0 网络、0 推理），只有复杂任务才进模型。
        if (text.isNotBlank() && imgPaths.isEmpty()) {
            // 2026-12-23 S111：常见聊天任务确定性执行（不靠 0.8B 模型演）。
            val pt = try { PhoneTask.match(text) } catch (_: Throwable) { null }
            if (pt != null) {
                try { gw.appendUserMessage(sessionId, text) } catch (_: Throwable) {}
                h.onFinish = { done -> gw.appendAssistantMessage(sessionId, done) }
                val out = PhoneTask.run(context, pt, { h.isCancelled() }) { msg -> h.upsertStep(msg, done = true) }
                h.appendText(out)
                h.markDone()
                return JSONObject().put("ok", true).put("id", hid).put("sessionId", sessionId).put("strategy", "instant")
            }
            val fast = try { InstantKit.run(context, text) } catch (_: Throwable) { null }
            if (fast != null) {
                try { gw.appendUserMessage(sessionId, text) } catch (_: Throwable) {}
                h.onFinish = { done -> gw.appendAssistantMessage(sessionId, done) }
                h.step("快速执行", done = true)
                h.appendText(fast)
                h.markDone()
                return JSONObject().put("ok", true).put("id", hid).put("sessionId", sessionId).put("strategy", "instant")
            }
        }
        // 本地模型走哪条路：brain 里 active 就是 mnn-local，或前端点名 mnn-local/xxx
        val isLocal = BrainStore.get(context).isLocalActive() || a.optString("model").startsWith("mnn-local/")
        val strategy: String
        when {
            // 2026-12-13 s42（实机：聊天区报 `unknown protocol: local`）：
            // 「本机运行」的模型不走 HTTP —— 网关收到 model=mnn-local/xxx 会当成未知协议拒掉（还连带拒绝启动）。
            // 所以聊天要走 JNI，和语音同一条路。
            isLocal -> {
                strategy = "local_mnn"
                val mid = BrainStore.get(context).activeModel()
                gw.appendUserMessage(sessionId, text, imgPath, imgMime)
                h.onFinish = { done -> gw.appendAssistantMessage(sessionId, done) }
                // 2026-12-21：上下文预算 —— 模型位置上限 ~40k token；本地按「历史 ~9600 字(约 12~16 轮)
                // + 系统/工具/记忆 ~3300 字 + 工具结果累计 ≤12000 字 + 输出 1024 token」估约 15k token 封顶，
                // 在容量内，同时不让 0.8B 每轮预填太大导致手机太慢。
                val hist = gw.openaiHistoryMulti(sessionId, userText, imgPaths, imgMime, appendUser = false, limit = 16)
                // 2026-12-21 s66c 诊断：历史为什么每轮只有 1 条（道友实机：每轮都在答第一句「你好」）
                try {
                    val hLast = if (hist.length() > 0) hist.optJSONObject(hist.length() - 1) else null
                    Diag.step(context, "本地会话 sid=" + sessionId + " hist=" + hist.length() + " 末条=" +
                        (hLast?.optString("role") ?: "-") + ":" + (hLast?.optString("content") ?: "").take(24) +
                        " 文本=" + text.take(16))
                } catch (_: Throwable) {}
                if (!com.xundao.direct.LocalModelStore.isReady(context, mid)) {
                    h.fail("本地模型 " + mid + " 还没下载完，去「添加模型 → 本机运行」下载")
                } else {
                    pool.execute { agentLocal(mid, hist, h) }
                }
            }
            mode == "direct" -> {
                strategy = "direct"
                // 2026-12-18：先取历史（此时文件里还没本轮），再写入本轮 —— 避免同一句 user 出现两次
                val hist = gw.directHistoryMulti(sessionId, userText, imgPaths, imgMime)
                gw.appendUserMessage(sessionId, text, imgPath, imgMime)
                val model = a.optString("model")
                val ref = Knowledge.contextFor(context, text, 2600)
                // 2026-12-02：身份/能力/事实/行为四条纪律统一走 Knowledge.sysPrompt
                h.sysPrompt = Knowledge.sysPrompt(context, ref, Knowledge.memoryContext(context, text, 4000))
                // 2026-12-03：带工具的循环版 —— 模型能真的查/读/写，而不是"我做不到"
                h.onFinish = { done -> gw.appendAssistantMessage(sessionId, done) }
                pool.execute { agentStream(store.currentProvider(), model, hist, h) }
            }
            mode == "gateway_cli" -> {
                strategy = "gateway_cli"
                h.gwRun = true
                h.onGatewayAbort = { try { gw.abortSession(sessionId) } catch (_: Throwable) {} }
                // 2026-12-01：CLI 模式由 openclaw agent 自己写会话文件，
                // 以前这里先 appendUserMessage 会写出一条孤立的用户消息，读回时对不上。
                // CLI 模式网关自己写会话文件，这里只在它没写成功时兜底（幂等检查在同名最后一条）
                h.onFinish = { done -> gw.appendAssistantMessage(sessionId, done) }
                pool.execute { gw.runAgentTurn(sessionId, userText, h) }
            }
            else -> {
                strategy = "gateway_stream"
                h.gwRun = true
                h.onGatewayAbort = { try { gw.abortSession(sessionId) } catch (_: Throwable) {} }
                // 2026-12-01：/v1 是无状态接口，网关不会替这次请求写会话。
                // 不写 → 历史里没有本轮用户消息，模型看不到上下文，重开会话也看不到用户说过什么。
                gw.appendUserMessage(sessionId, text, imgPath, imgMime)
                val hist = gw.openaiHistoryMulti(sessionId, userText, imgPaths, imgMime, appendUser = false)
                val port = gw.port(); val tok = gw.token(); val model = a.optString("model")
                // 2026-12-02：默认走的就是这条，但以前根本没有 system ——
                // 模型不知道自己是「无极」、不知道手机能干什么，一遇事就答「我做不到」。
                h.sysPrompt = Knowledge.sysPrompt(context, Knowledge.contextFor(context, text, 2000), Knowledge.memoryContext(context, text, 4000))
                h.onFinish = { done -> gw.appendAssistantMessage(sessionId, done) }
                pool.execute { agentGwStream(port, tok, model, hist, h) }
            }
        }
        val ret = JSONObject().put("ok", true).put("id", hid).put("sessionId", sessionId).put("strategy", strategy)
        return ret
    }

    // ================= session =================

    // ================= 工具循环（2026-12-03） =================
    //
    // 道友："增加一些开发项目的技能和工具，权限可以放开点，要不然开发编程无法展开。"
    // 真正的"放开"不是给个开关，而是让模型自己能把事做完：
    //   想查 → search_web；要记 → remember_fact；要写代码 → file_write → code_check → 自己修。
    // 这一层就是那个闭环。上限 6 轮，防止它在两个工具之间打转。
    // ================= 本地模型（MNN）聊天流（2026-12-13 s42） =================
    //
    // 和 agentStream 的差别：不发 HTTP。直接把拼好的历史拼成一段 prompt 丢给 JNI，
    // 逐块写进同一个 StreamHandle —— 界面用不用区分来源，所以不用改前端。
    // 不带工具：本地 0.5B 模型不会走 tool_calls，硬塞只会乱。
    /**
     * 2026-12-13 s46：把本地模型目录的实际情况报给界面。
     * 道友实机：模型页显示“已下载”，聊天却报“加载失败”——说明界面的状态跟磁盘不一致。
     * 不再猜，直接把目录、每个文件的真实字节数和校验结果摆出来。
     */
    private fun localDiag(id: String): String {
        val d = try { com.xundao.direct.LocalModelStore.dir(context, id) } catch (t: Throwable) {
            return "无法定位模型目录：" + (t.message ?: t.javaClass.simpleName)
        }
        val sb = StringBuilder()
        sb.append("目录：").append(d.absolutePath).append('\n')
        if (!d.exists()) {
            sb.append("目录不存在 —— 模型根本没下载到这个位置")
            return sb.toString()
        }
        val fs = d.listFiles()?.sortedBy { it.name } ?: emptyList()
        sb.append("文件数：").append(fs.size).append('\n')
        for (f in fs) sb.append(f.name).append("  ").append(f.length()).append(" B\n")
        val libErr = com.xundao.direct.LocalLlmSession.loadLibrary()
        sb.append("native 库：").append(if (libErr == null) "加载正常" else "加载失败 " + libErr).append('\n')
        sb.append("就绪判定：").append(if (com.xundao.direct.LocalModelStore.isReady(context, id)) "通过" else "不通过")
        return sb.toString()
    }

    /**
     * 2026-12-17 s62：本地 1B 模型没有 repetition penalty，会陷入复读。
     * 实机（04:46）：用户只说「你好」，它连吐 20 多遍
     * 「当前时间是…。用户希望获取…。需要调用相关工具获取信息。」直到 512 token 用完。
     * 判据：任一句（≥6 字）在输出里出现 3 次 → 复读。
     */
    private fun looksLooped(text: String): Boolean {
        val parts = text.split(Regex("[。！？!?\n]+")).map { it.trim() }.filter { it.length >= 6 }
        if (parts.size < 4) return false
        val counts = HashMap<String, Int>()
        for (p in parts) {
            val n = (counts[p] ?: 0) + 1
            counts[p] = n
            if (n >= 3) return true
        }
        return false
    }

    /** 把复读的尾巴砍掉：找到复读句第 2 次出现的位置，只留前面的。 */
    private fun trimLoop(text: String): String {
        val parts = text.split(Regex("[。！？!?\n]+")).map { it.trim() }.filter { it.length >= 6 }
        if (parts.size < 4) return text
        val counts = HashMap<String, Int>()
        var bad: String? = null
        for (p in parts) {
            val n = (counts[p] ?: 0) + 1
            counts[p] = n
            if (n >= 3) { bad = p; break }
        }
        val s = bad ?: return text
        var seen = 0
        var idx = 0
        while (true) {
            val i = text.indexOf(s, idx)
            if (i < 0) break
            seen++
            if (seen == 2) return text.substring(0, i).trimEnd()
            idx = i + s.length
        }
        return text
    }

    private fun agentLocal(modelId: String, history: JSONArray, h: StreamHandle) {
        try {
            val s = try { com.xundao.direct.LocalModelStore.session(context, modelId) } catch (e: Throwable) {
                // 2026-12-13 s43：native 现在会把真因（哪个文件缺/内存不够）包在 IllegalStateException 里，
                // 这里必须显式接住并报给用户，否则异常被外层 catch 吞成「推理失败」看不到原因。
                h.fail("本地模型加载失败（" + modelId + "）：" + (e.message ?: e.javaClass.simpleName))
                return
            }
            if (s == null) {
                h.fail("本地模型加载失败（" + modelId + "）：可能是模型文件不完整或内存不够\n===== 自检 =====\n" + localDiag(modelId))
                return
            }
            // 2026-12-23 S127（道友：回复最后被截断）：1024 词不够 → S127b 按道友要求再提到 4096；
            // 真撞到上限时明确告知可继续，而不是默默截一半。
            val maxNewTokens = 4096
            s.setMaxNewTokens(maxNewTokens)
            // 2026-12-17 s57：原来喂的是 Knowledge.sysPrompt（约 2700 字、写给联网大模型的）。
            // 0.6B 背不住会把提示词里的元话语当回答（实机：「身份卡已插入提示词前」）。
            // 小模型只吃极简提示。
            // 2026-12-17 s61：道友要的是本地模型也能联网、调工具、报实时时间。
            // 做法：不再告诉它「你不能联网没工具」，而是把同一个 ToolLoop 的工具清单
            // 以 <function name="..."><param>...</param></function> 形式写进 system prompt，
            // 由 agentLocal 解析它的调用来真执行（search_web / current_time / recall_memory…）。
            // 2026-12-21 s65d：Gemma3 270M 这类极小模型（<0.5B）背不住一长串工具说明，
            // 而且 Gemma3 滑窗只有 512 tok：system + 工具清单就超了 → 每轮只会回「你好！」。
            // 对极小模型：不给工具清单，用极简 system（仅身份 + 时间）。
            val tiny = modelId.contains("270m", true) || modelId.contains("0.3b", true) || modelId.contains("500m", true)
            val localTools = if (tiny) JSONArray() else try { ToolLoop.localSpec() } catch (t: Throwable) { JSONArray() }
            // 2026-12-17 s59：以前把整段历史拼成「用户：…\n助手：…\n」当成一条 user 消息发。
            // MiniCPM5/Qwen3 的 chat template 会把它当「对话文本」续写：第 3 轮实机输出
            // 「用户：有什么能力？ 助手：有什么能力？」（答非所问）。
            // 根因：历史格式错。现在走 native ResponseWithHistory，真多轮 messages 过模板。
            // 注：history 的最后一条就是本轮的 user 消息（openaiHistoryMulti 已追加）。
            fun textOf(m: JSONObject): String {
                val c = m.opt("content")
                return when (c) {
                    is String -> c
                    is JSONArray -> {
                        val b = StringBuilder()
                        for (k in 0 until c.length()) {
                            val p = c.optJSONObject(k) ?: continue
                            if (p.optString("type") == "text") b.append(p.optString("text"))
                        }
                        b.toString()
                    }
                    else -> ""
                }
            }
            val n = history.length()
            var upto = n
            var lastUserText = ""
            if (n > 0) {
                val last = history.optJSONObject(n - 1)
                if (last != null && last.optString("role") == "user") {
                    lastUserText = textOf(last).trim()
                    upto = n - 1
                }
            }
            // 2026-12-21：系统提示带上本轮问题相关的记忆 + 已有技能清单（技能可自造）。
            val localSys = Knowledge.localSysPrompt(context, localTools, lastUserText)
            s.setSystemPrompt(localSys)
            val msgs = JSONArray()
            msgs.put(JSONObject().put("role", "system").put("content", localSys))
            val cleanRe = Regex("^\\s*(用户|助手)\\s*[:：]\\s*")
            var lastRole = ""
            var lastContent = StringBuilder()
            fun flush() {
                if (lastRole == "user" || lastRole == "assistant") {
                    val c = lastContent.toString().trim()
                    if (c.isNotEmpty()) msgs.put(JSONObject().put("role", lastRole).put("content", c))
                }
                lastContent = StringBuilder()
                lastRole = ""
            }
            for (i in 0 until upto) {
                val m = history.optJSONObject(i) ?: continue
                val role = m.optString("role")
                if (role != "user" && role != "assistant") continue
                val t = textOf(m)
                if (t.isBlank()) continue
                // 历史文本里可能的同名前缀去掉（s56）；role 边界交给 chat template
                val clean = t.trim().replace(cleanRe, "")
                if (clean.isEmpty()) continue
                // 同角色连续合并（chat template 假设 user/assistant 交替）
                if (role == lastRole) {
                    if (lastContent.isNotEmpty()) lastContent.append("\n")
                    lastContent.append(clean)
                } else {
                    flush()
                    lastRole = role
                    lastContent.append(clean)
                }
            }
            flush()
            h.step("本地模型 " + modelId + " 推理中…")
            h.markStarted()
            // 2026-12-17 s61：本地工具循环。小模型（MiniCPM5-1B）的 chat template 原生支持
            // <function name="x"><param name="q">...</param></function> 形式调用，
            // 但也可能写成纯文本/带标签各种变体；ToolLoop.parseLocalCalls 做宽容解析。
            // 2026-12-21：能力对齐 API 模型 —— 全部工具可用（搜索/记忆/读写文件/校验/shell申请），
            // 轮次与 API 共用 MAX_ROUNDS（6 轮），不再只放行 search_web/current_time。
            val projRoot = ProjectKit.root(context)
            var round = 0
            var finalText = ""
            var lastPromptTok = -1L
            var lastDecodeTok = -1L
            // 累积本轮已执行的工具结果，下一轮把它们拼到 user 消息里（不污染已有的 msgs）
            val toolTrace = StringBuilder()
            var pending: String = lastUserText
            // 2026-12-21：展示前剥两样东西 —— 思考段（可能缺开标签或未闭合）和原始工具标签
            fun presentLocal(t: String): String {
                var s = ToolLoop.stripLocalToolTags(t)
                val close = s.lastIndexOf("</think>")
                val open = s.lastIndexOf("<think>")
                if (close >= 0) s = s.substring(close + 8)
                else if (open >= 0) s = s.substring(0, open)
                return s.replace("<think>", "").replace("</think>", "").trim()
            }
            var lastSig = ""
            var lastKick = 0L
            // 2026-12-23 S118：连续两次「屏幕没变化」= 卡住 → 注入升级提示；三次直接停手
            var phoneNoChange = 0
            val pendingImgs = ArrayList<String>()
            while (round < ToolLoop.MAX_ROUNDS) {
                val out = StringBuilder()
                // pending 已经包含累积的工具结果（见循环尾部）；msgs 仍保留真实历史
                val sentPrompt = pending
                var looped = false
                // 2026-12-23 S120：本地多模态 —— 上一轮 phone_screenshot 截了图就带图进这一轮
                val useImgs = if (pendingImgs.isNotEmpty()) pendingImgs.toTypedArray() else null
                pendingImgs.clear()
                val onChunk: (String?) -> Boolean = onChunk@{ chunk ->
                    if (h.isCancelled()) {
                        true
                    } else {
                        if (!chunk.isNullOrEmpty()) {
                            out.append(chunk)
                            // 0.8B 本地推理慢：每秒喂一次心跳，别让看门狗（110s/300s）误杀正在干活的模型
                            val now = System.currentTimeMillis()
                            if (now - lastKick > 1000L) { lastKick = now; h.progress() }
                            if (looksLooped(out.toString())) { looped = true; return@onChunk true }
                        }
                        false
                    }
                }
                val gres = if (useImgs != null) s.generateWithImages(sentPrompt, msgs.toString(), useImgs) { chunk -> onChunk(chunk) }
                    else s.generateWithHistory(sentPrompt, msgs.toString()) { chunk -> onChunk(chunk) }
                // 2026-12-21 s65d：把引擎返回的 token 数记下来（界面可见）——
                // 用来区分「模型没收到 prompt / 模板坏了」还是「模型本身不行」。
                try {
                    (gres?.get("prompt_len") as? Number)?.let { lastPromptTok = it.toLong() }
                    (gres?.get("decode_len") as? Number)?.let { lastDecodeTok = it.toLong() }
                } catch (_: Throwable) {}
                if (h.isCancelled()) return
                val raw = if (looped) trimLoop(out.toString()) else out.toString()
                // 2026-12-21 s65f：把本轮看到的 prompt 头 / 模型原始出字记进日志页，
                // 下次再“只会说你好/吐—”，日志里能直接看出是提示问题还是模型问题。
                try {
                    if (round == 0) com.xundao.yongwuzhijing.Diag.step(context, "本地提示 " + modelId + "(" + msgs.length() + "条): " + msgs.toString().take(180).replace("\n", " "))
                    com.xundao.yongwuzhijing.Diag.step(context, "本地出字 " + raw.length + "字: " + raw.take(120).replace("\n", " "))
                } catch (_: Throwable) {}
                val calls = try { ToolLoop.parseLocalCalls(raw) } catch (t: Throwable) { ArrayList<JSONObject>() }
                // 解析出调用：执行 → 把 tool 结果拼回 prompt 再问一轮
                if (calls.isEmpty() || round >= ToolLoop.MAX_ROUNDS - 1) {
                    finalText = presentLocal(raw)
                    break
                }
                // 同样的调用连着再来一次 = 小模型卡住了，别再空转
                val sig = calls.joinToString("|") { it.optString("name") + ":" + it.optString("args") }
                if (sig == lastSig) break
                lastSig = sig
                round++
                val results = StringBuilder()
                for (c in calls) {
                    val name = c.optString("name")
                    val args = c.optString("args")
                    h.upsertStep("本地调 " + name + ToolLoop.shortArgs(args))
                    val outStr = try { ToolLoop.exec(name, args, context, projRoot) } catch (t: Throwable) { "工具出错：" + (t.message ?: t.javaClass.simpleName) }
                    h.progress()
                    h.upsertStep("完成：" + name + "（" + outStr.length + " 字）", done = true)
                    if (name == "phone_tree") phoneNoChange = 0
                    else if (name.startsWith("phone_")) {
                        if (outStr.contains("[屏幕没有变化")) phoneNoChange++ else phoneNoChange = 0
                    }
                    if (outStr.startsWith("已截图：")) {
                        val sp = outStr.removePrefix("已截图：").trim()
                        if (sp.startsWith("/") && java.io.File(sp).exists()) pendingImgs.add(sp)
                    }
                    // 与 API 路径一致：最多带 8000 字结果给模型（读文件/搜索摘要才够用）
                    results.append("上一轮你调用了 ").append(name).append(ToolLoop.shortArgs(args)).append("，结果：\n")
                    results.append("<tool_response name=\"").append(name).append("\">")
                        .append(outStr.take(8000))
                        .append("</tool_response>\n")
                }
                if (results.isEmpty()) { finalText = presentLocal(raw); break }
                if (phoneNoChange >= 2) {
                    results.append("\n🚨连续两次屏幕没有变化：你卡住了。不要再点同一个位置；先 phone_tree 看现在屏幕，或 phone_key back/home 重新进；还不行就停下如实告诉用户卡在哪（不要编已完成）。\n")
                    if (phoneNoChange >= 3) {
                        finalText = "卡住了：连续多次操作屏幕没有变化，已停手。"
                        break
                    }
                }
                toolTrace.append(results)
                // 多轮工具累积，但别把上下文灌爆（保留最近 12000 字）
                if (toolTrace.length > 12000) toolTrace.delete(0, toolTrace.length - 12000)
                // 原始问题必须带上：msgs 里已把最后一条 user 剔掉当成 pending，
                // 不带问题的话模型拿到工具结果也不知道要回答什么。
                pending = "用户问题：" + lastUserText + "\n\n" + toolTrace.toString().trimEnd() +
                    "\n请根据上面的工具结果，直接回答用户问题。"
                // sentPrompt 已经不是「用户问题」，下一轮 pending 就是问题+结果+指令
            }
            h.finishStepContaining("推理中")
            var doneText = finalText.trim()
            if (doneText.isNotBlank() && lastDecodeTok >= 0 && lastDecodeTok >= maxNewTokens - 8) {
                doneText += "\n\n（已达本轮输出上限，内容可能被截断；说「继续」我接着写）"
            }
            if (doneText.isBlank() && toolTrace.isNotEmpty()) {
                // 到轮次上限时模型可能只吐了工具调用：把最后结果摘要给用户，而不是报「没有输出」
                doneText = "（已到工具轮次上限，最后结果）\n" + toolTrace.toString().take(1200)
            }
            if (doneText.isBlank()) h.fail("本地模型没有输出" + (s.lastError?.let { "：" + it } ?: ""))
            else {
                // 最终文本回放一次（流式阶段不直接上屏，避免输出工具调用杂音）
                h.appendText(doneText)
                // 2026-12-21 s65d：收尾把「推理中」改成完成信息（此前一直挂着转圈）+ token 计数。
                if (lastPromptTok >= 0) {
                    h.upsertStep("本地模型 " + modelId + " · 输入 " + lastPromptTok + " 词 / 输出 " + lastDecodeTok + " 词", done = true)
                }
                h.progress()
                h.markDone()
            }
        } catch (t: Throwable) {
            h.fail("本地推理失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun agentStream(provider: JSONObject, model: String, history: JSONArray, h: StreamHandle) {
        val projRoot = ProjectKit.root(context)
        val tools = try { ToolLoop.spec() } catch (t: Throwable) { JSONArray() }
        val msgs = JSONArray()
        for (i in 0 until history.length()) msgs.put(history.getJSONObject(i))
        try {
            var phoneNoChange = 0
            for (round in 0 until ToolLoop.MAX_ROUNDS) {
                val textBuf = StringBuilder()
                val calls = ArrayList<JSONObject>()
                // 2026-12-17 s61：DeepSeek V4.1-Flash-1214 思考模式下一轮带 tool_calls 的
                // assistant 消息必须回传 reasoning_content（否则 400）。这里把本轮思考收集起来回填。
                val rsnBuf = StringBuilder()
                DirectClient.stream(provider, model, msgs, h, tools, textBuf, calls, round, rsnBuf)
                if (h.isCancelled()) return
                if (calls.isEmpty()) { h.markDone(); return } // 模型不再需要工具 → 结束（必须 markDone，否则 60 秒后假超时）
                // 助手这一轮的 tool_calls 必须原样进历史，否则下一轮接口会 400
                val tc = JSONArray()
                for (c in calls) tc.put(JSONObject().put("id", c.optString("id")).put("type", "function")
                    .put("function", JSONObject().put("name", c.optString("name")).put("arguments", c.optString("args"))))
                val am = JSONObject().put("role", "assistant")
                    .put("content", textBuf.toString()).put("tool_calls", tc)
                if (rsnBuf.isNotEmpty()) am.put("reasoning_content", rsnBuf.toString())
                msgs.put(am)
                for (c in calls) {
                    val name = c.optString("name")
                    h.step("第" + (round + 1) + "轮 · 调 " + name + ToolLoop.shortArgs(c.optString("args")))
                    val out = ToolLoop.exec(name, c.optString("args"), context, projRoot)
                    // 2026-12-21 s65：工具行可能跑很久（搜索），去掉提前 markDone 后看门狗还活着，
                    // 每个工具执行完都刷新一次，别把正常干活误判成卡死。
                    h.progress()
                    h.step("完成：" + name + "（" + out.length + " 字）", done = true)
                    if (name == "phone_tree") phoneNoChange = 0
                    else if (name.startsWith("phone_")) {
                        if (out.contains("[屏幕没有变化")) phoneNoChange++ else phoneNoChange = 0
                    }
                    msgs.put(JSONObject().put("role", "tool").put("tool_call_id", c.optString("id"))
                        .put("content", out.take(8000)))
                    // 2026-12-23 S119：视觉兜底 —— screenshot 工具截完把图作为 user 消息补进对话
                    if (out.startsWith("已截图：")) {
                        val sp = out.removePrefix("已截图：").trim()
                        if (sp.startsWith("/") && java.io.File(sp).exists()) {
                            if (BrainStore.modelSeesImage(model)) {
                                try { msgs.put(JSONObject().put("role", "user").put("content", gw.userContent("这是手机当前截图（结合无障碍树分析，自绘界面以图为准）：", listOf(sp), "image/jpeg"))) } catch (_: Throwable) {}
                            } else {
                                msgs.put(JSONObject().put("role", "user").put("content", "（截图已保存 " + sp + "，但当前模型 " + model + " 不支持看图；要视觉兜底请换成带视觉的模型，否则按无障碍树继续。）"))
                            }
                        }
                    }
                }
                if (phoneNoChange >= 3) {
                    h.step("连续多次屏幕没变化，停手", done = true)
                    h.markDone()
                    return
                }
            }
            // 到上限还没收敛：说清楚，而不是无限循环
            h.step("工具调用达到上限（" + ToolLoop.MAX_ROUNDS + " 轮）", done = true)
            h.markDone()
        } catch (t: Throwable) {
            h.fail("工具循环失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * 2026-12-04：网关这条路的工具循环。
     * 和 agentStream 同一套逻辑，只是底层换成 /v1（网关自带会话与记忆）。
     * 道友要的"参考寻道的方式"就是这一条：**历史给全 + 工具给模型自己调**，
     * 而不是我在前面用关键词表猜"这句话要不要搜"。
     */
    private fun agentGwStream(port: Int, tok: String, model: String, history: JSONArray, h: StreamHandle) {
        val projRoot = ProjectKit.root(context)
        val tools = try { ToolLoop.spec() } catch (t: Throwable) { JSONArray() }
        val msgs = JSONArray()
        if (h.sysPrompt.isNotBlank()) msgs.put(JSONObject().put("role", "system").put("content", h.sysPrompt))
        for (i in 0 until history.length()) msgs.put(history.getJSONObject(i))
        try {
            var phoneNoChange = 0
            for (round in 0 until ToolLoop.MAX_ROUNDS) {
                val textBuf = StringBuilder()
                val calls = ArrayList<JSONObject>()
                GatewayClient.streamWithTools(port, tok, model, msgs, h, tools, textBuf, calls, round)
                if (h.isCancelled()) return
                // 2026-12-05 根因（道友三个现象同一个病）：
                //   这里是「模型说完话、不再要工具」的正常收尾，以前直接 return ——
                //   **但从来没调 h.markDone()**。后果连锁：
                //     ① done 永远 false → 看门狗计时器不取消 → 60 秒后报「超时，网关卡了」
                //        （回复其实早就完整了，白等一整分钟才告诉你）
                //     ② 前端一直以为还在跑 → 持续轮询 + 打字机限速 →「1 秒吐几个字」
                //   direct 那条路的 stream() 末尾有 h.markDone()，所以只有走网关时才中招。
                if (calls.isEmpty()) { h.markDone(); return }
                val tc = JSONArray()
                for (c in calls) tc.put(JSONObject().put("id", c.optString("id")).put("type", "function")
                    .put("function", JSONObject().put("name", c.optString("name")).put("arguments", c.optString("args"))))
                msgs.put(JSONObject().put("role", "assistant").put("content", textBuf.toString()).put("tool_calls", tc))
                for (c in calls) {
                    val name = c.optString("name")
                    // 2026-12-05：前面流式阶段已经用 upsertStep 实时刷了「第 N 轮 · 工具名 + 参数」，
                    // 这里再 step 一条同样的会重复。改成：如果最后一行就是这个工具，就把它标成完成。
                    val out = ToolLoop.exec(name, c.optString("args"), context, projRoot)
                    h.upsertStep("完成 " + name + "（返回 " + out.length + " 字）", done = true)
                    if (name == "phone_tree") phoneNoChange = 0
                    else if (name.startsWith("phone_")) {
                        if (out.contains("[屏幕没有变化")) phoneNoChange++ else phoneNoChange = 0
                    }
                    msgs.put(JSONObject().put("role", "tool").put("tool_call_id", c.optString("id")).put("content", out.take(8000)))
                    if (out.startsWith("已截图：")) {
                        val sp = out.removePrefix("已截图：").trim()
                        if (sp.startsWith("/") && java.io.File(sp).exists()) {
                            if (BrainStore.modelSeesImage(model)) {
                                try { msgs.put(JSONObject().put("role", "user").put("content", gw.userContent("这是手机当前截图（结合无障碍树分析，自绘界面以图为准）：", listOf(sp), "image/jpeg"))) } catch (_: Throwable) {}
                            } else {
                                msgs.put(JSONObject().put("role", "user").put("content", "（截图已保存 " + sp + "，但当前模型 " + model + " 不支持看图；要视觉兜底请换成带视觉的模型，否则按无障碍树继续。）"))
                            }
                        }
                    }
                }
                if (phoneNoChange >= 3) {
                    h.step("连续多次屏幕没变化，停手", done = true)
                    h.markDone()
                    return
                }
            }
            h.step("工具调用达到上限（" + ToolLoop.MAX_ROUNDS + " 轮）", done = true)
            h.markDone()
        } catch (e: InterruptedException) {
            // 2026-12-22 S107：用户点停止 / 7 分钟硬超时 → 让网关 agent 真的停手
            try { gw.abortSession(h.sessionId) } catch (_: Throwable) {}
            if (!h.isCancelled()) h.fail("已停止（网关那边也发了中止）。")
        } catch (t: Throwable) {
            // 2026-12-05：网关被杀/重启时，工具循环中途会抛 EOFException（连接断了）。
            // 以前这一抛就把已经收到的正文全丢了，界面上只剩一行红字。
            // 现在：手上有正文就保住它，附一句中断说明。
            if (h.textOf().isNotBlank()) {
                h.fail("（中断：" + (t.message ?: t.javaClass.simpleName) + "，上面是已收到的部分）")
            } else {
                h.fail("工具循环失败：" + (t.message ?: t.javaClass.simpleName))
            }
        }
    }

    // gw：网关自检（界面据此说明"为什么没起来"）
    private fun gw(action: String, a: JSONObject, c: Context): String = when (action) {
        "diag" -> ok(gw.diagJson(c))
        "start" -> ok(JSONObject().put("ok", gw.start()))
        "clearCrash" -> { CrashCatcher.clear(c); Boot.clearCrash(c); ok(JSONObject().put("ok", true)) }
        else -> err("未知 gw 动作")
    }

    // ================= mem：长期记忆（2026-12-03） =================
    // 以前 App 里没有任何「记住」的通道，用户说过的话只活在当前会话文件里，
    // 开新会话就全没了。现在：读记忆 / 追加当天流水 / 记长期事实 / 记教训。
    private fun mem(action: String, a: JSONObject): String = when (action) {
        "context" -> ok(JSONObject().put("text", Knowledge.memoryContext(context, a.optString("q"))))
        "daily" -> ok(JSONObject().put("ok", Knowledge.appendDaily(context, a.optString("text"))))
        "lesson" -> ok(JSONObject().put("ok", Knowledge.addLesson(context, a.optString("text"))))
        "remember" -> ok(JSONObject().put("ok", Knowledge.rememberFact(context, a.optString("text"))))
        "files" -> {
            val o = JSONObject()
            for (n in listOf("MEMORY.md", "LESSONS.md")) {
                val f = Knowledge.memoryFile(context, n)
                o.put(n, if (f.exists()) f.length() else 0L)
            }
            ok(o)
        }
        "read" -> {
            val f = Knowledge.memoryFile(context, a.optString("name", "MEMORY.md"))
            ok(JSONObject().put("text", if (f.exists()) (try { f.readText().take(20000) } catch (e: Throwable) { "" }) else ""))
        }
        else -> err("未知 mem 动作")
    }

    private fun session(action: String, a: JSONObject): String = when (action) {
        "list" -> ok(JSONObject().put("items", gw.sessionMeta()))
        "load" -> ok(JSONObject().put("id", a.optString("id")).put("messages", gw.sessionMessagesWithImages(a.optString("id"))))
        "new" -> ok(JSONObject().put("id", gw.createSession()))
        "id" -> ok(JSONObject().put("id", a.optString("id").ifBlank { "main" }))
        // 2026-12-03：以前这里一律报「会话存档由网关持有」，导致会话右侧的 × 永远点不动。
        // 现在 delete 真能删（改名 .deleted 可恢复）；clear 等于新建一条空会话。
        "delete" -> if (gw.deleteSession(a.optString("id"))) ok(JSONObject().put("ok", true))
                    else err("这条会话删不掉（可能不存在，或它是主会话）")
        "clear" -> ok(JSONObject().put("id", gw.createSession()))
        "rename" -> err("改名还没做")
        else -> err("未知 session 动作")
    }

    // ================= diag =================

    private fun diag(action: String, a: JSONObject): String = when (action) {
        "summary" -> ok(gw.diagJson(context))
        // 2026-12-08：前端任意关键点都能落日志（写进 gateway.log，与「设置→日志」同文件）
        "note" -> {
            try { Diag.step(context, "[ui] " + a.optString("text")); ok(JSONObject().put("ok", true)) }
            catch (t: Throwable) { err("note失败: " + t.message) }
        }
        "crash" -> ok(JSONObject().put("text", CrashCatcher.read(context)))
        "exportLog" -> {
            val f = File(context.getExternalFilesDir(null), "gateway-" + System.currentTimeMillis() + ".log")
            try { f.writeText(Tail.read(gw.logFile(), 5000)); ok(JSONObject().put("path", f.absolutePath)) }
            catch (t: Throwable) { err("导出失败: " + t.message) }
        }
        "exportCrash" -> {
            val txt = CrashCatcher.read(context)
            if (txt.isBlank()) err("没有崩溃记录") else {
                val f = File(context.getExternalFilesDir(null), "crash-" + System.currentTimeMillis() + ".txt")
                try { f.writeText(txt); ok(JSONObject().put("path", f.absolutePath)) }
                catch (t: Throwable) { err("导出失败: " + t.message) }
            }
        }
        "appLog" -> {
            val dir = File(context.filesDir, "yongwuzhijing")
            val f = File(dir, Boot.todayFile())
            ok(JSONObject().put("text", Tail.read(f, 300)))
        }
        else -> err("未知 diag 动作")
    }

    // ================= ui =================

    private fun ui(action: String, a: JSONObject): String = when (action) {
        "iconList" -> ok(IconSwitcher.info().put("current", IconSwitcher.current(context))
            .put("keys", org.json.JSONArray().apply { IconSwitcher.list().forEach { put(it.second) } }))
        "iconSet" -> {
            val key = a.optString("key").let { if (it.isBlank()) a.optString("alias") else it }
            if (key.isBlank()) err("缺 key")
            else { IconSwitcher.set(context, key); ok(JSONObject().put("current", IconSwitcher.current(context))) }
        }
        "setWallpaper" -> {
            IconSwitcher.openWallpaperPicker(context)
            ok(JSONObject().put("opened", true))
        }
        "battery" -> {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            ok(JSONObject().put("ignoring", pm.isIgnoringBatteryOptimizations(context.packageName)))
        }
        "requestBattery" -> {
            try {
                val i = android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:" + context.packageName))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                ok(JSONObject().put("ok", true))
            } catch (t: Throwable) { err(t.message ?: "") }
        }
        "handState" -> ok(JSONObject().put("enabled", HandKit.enabled(context)).put("connected", HandService.instance != null).put("float", FloatOverlay.isRunning()))
        "openAccessibility" -> if (HandKit.openSettings(context)) ok(JSONObject().put("opened", true)) else err("打不开无障碍设置")
        "floatState" -> ok(JSONObject().put("can", android.provider.Settings.canDrawOverlays(context)).put("running", FloatOverlay.isRunning()))
        // 2026-12-22 S105：权限页（浅色列表 + 右侧开关）的状态与开关动作
        "permState" -> ok(JSONObject()
            .put("notif", notifOn())
            .put("overlay", android.provider.Settings.canDrawOverlays(context))
            .put("hand", HandKit.enabled(context))
            .put("battery", batteryIgnoring())
            .put("mic", context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            .put("contacts", context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED))
        "permToggle" -> permToggle(a.optString("name"))
        "permDone" -> {
            try {
                context.getSharedPreferences("perm", Context.MODE_PRIVATE).edit().putBoolean("wizard_asked", true).apply()
            } catch (_: Throwable) {}
            ok(JSONObject().put("done", true))
        }
        "openFloatPermission" -> {
            try {
                val i = android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + context.packageName))
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                ok(JSONObject().put("opened", true))
            } catch (t: Throwable) {
                err(t.message ?: "打不开悬浮窗设置")
            }
        }
        "info" -> ok(JSONObject()
            // 2026-11-30 修：原来 VERSION 是硬编码常量 "5.0.0"，改名升级后仍显示 5.0.0，
            // 等于假数据。现在读真实包版本（versionName + versionCode）。
            .put("version", appVersionName())
            .put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL)
            .put("mem", memInfo(context)))
        else -> err("未知 ui 动作")
    }

    private fun notifOn(): Boolean = try {
        val n = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        n.areNotificationsEnabled()
    } catch (_: Throwable) { true }

    private fun batteryIgnoring(): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    } catch (_: Throwable) { false }

    private fun openSysSettings(i: android.content.Intent) {
        try {
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        } catch (_: Throwable) {}
    }

    private fun openAppDetails() = openSysSettings(android.content.Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.parse("package:" + context.packageName)))

    private fun openNotifSettings() = openSysSettings(android.content.Intent(
        android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName))

    private fun openOverlaySettings() = openSysSettings(android.content.Intent(
        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        android.net.Uri.parse("package:" + context.packageName)))

    /**
     * 权限页每行的开关动作。系统不允许第三方 App 直接授予特权限（悬浮窗/无障碍/电池/通知）,
     * 能直接做的就直接做（无障碍关=disableSelf、运行时权限弹系统框、电池白名单弹系统确认框），
     * 其余一律跳到对应的那个系统开关页，用户在那里一拨即可。
     */
    private fun permToggle(name: String): String {
        when (name) {
            "notif" -> {
                if (notifOn()) openNotifSettings()
                else if (android.os.Build.VERSION.SDK_INT >= 33) {
                    val r = PermAsk.request
                    if (r != null) r.invoke("notif") else openNotifSettings()
                } else openNotifSettings()
            }
            "overlay" -> openOverlaySettings()
            "hand" -> {
                if (HandKit.enabled(context)) {
                    val svc = HandService.instance
                    if (svc != null) { try { svc.disableSelf() } catch (_: Throwable) { HandKit.openSettings(context) } }
                    else HandKit.openSettings(context)
                } else HandKit.openSettings(context)
            }
            "battery" -> {
                if (batteryIgnoring()) {
                    openSysSettings(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } else {
                    openSysSettings(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:" + context.packageName)))
                }
            }
            "mic" -> {
                val on = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (on) openAppDetails()
                else {
                    val r = PermAsk.request
                    if (r != null) r.invoke("mic") else openAppDetails()
                }
            }
            "contacts" -> {
                val on = context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (on) openAppDetails()
                else {
                    val r = PermAsk.request
                    if (r != null) r.invoke("contacts") else openAppDetails()
                }
            }
            else -> return err("未知权限: " + name)
        }
        return ok(JSONObject().put("tapped", name))
    }

    // ================= 技能 / 钱包 / 检索（持久化在 files/yongwuzhijing） =================

    private fun store(name: String): JSONObject = try {
        JSONObject(File(context.filesDir, "yongwuzhijing/" + name).readText())
    } catch (t: Throwable) { JSONObject() }

    private fun saveEnt(name: String, o: JSONObject) {
        File(context.filesDir, "yongwuzhijing/").mkdirs()
        File(context.filesDir, "yongwuzhijing/" + name).writeText(o.toString(2))
    }

    /**
     * 2026-12-03：技能面板以前是个空壳 —— 注册表从未写过内容，永远是空数组。
     * 现在明确列出「真的能调」的技能及其调用方式，toggle 仍保留（关掉会从清单消失）。
     */
    private fun skillsCatalog(): JSONArray {
        val off = try { store("skills.json").optJSONArray("items") } catch (e: Throwable) { null }
        fun enabled(id: String): Boolean {
            if (off == null) return true
            for (i in 0 until off.length()) {
                val o = off.optJSONObject(i) ?: continue
                if (o.optString("id") == id && !o.optBoolean("on", true)) return false
            }
            return true
        }
        val arr = JSONArray()
        fun add(id: String, name: String, desc: String, call: String) {
            if (!enabled(id)) return
            arr.put(JSONObject().put("id", id).put("name", name).put("desc", desc).put("call", call))
        }
        add("search", "联网搜索", "必应+百度，返回标题/链接/摘要", "tool.run(id=search, arg=关键词)")
        add("kb", "随身文档", "本机打包的 OpenClaw 文档检索", "tool.run(id=kb, arg=关键词)")
        add("memory", "长期记忆", "读/写 MEMORY.md 与 LESSONS.md", "tool.run(id=mem|remember|lesson)")
        add("image", "看图", "发图直接识别（多模态）", "直接在对话里附图")
        add("video", "看视频", "抽 5 帧理解画面", "直接附图/视频")
        add("launch", "拉起 App", "打开指定包名或搜索", "launch.open(pkg) / launch.search(q)")
        add("gateway", "网关面板", "启停/状态/日志/网络诊断", "面板操作（需用户点）")
        add("evolution", "改自己", "读写 GitHub 源码→CI 编译→发布", "需用户确认后推送")
        return arr
    }

    private fun skill(action: String, a: JSONObject): String {
        val o = store("skills.json")
        val arr = o.optJSONArray("items") ?: JSONArray().also { o.put("items", it) }
        when (action) {
            "list" -> return ok(JSONObject().put("items", arr))
            "toggle" -> {
                val id = a.optString("id")
                for (i in 0 until arr.length()) {
                    val s = arr.getJSONObject(i)
                    if (s.optString("id") == id) { s.put("on", a.optBoolean("on", true)); saveEnt("skills.json", o); return ok(JSONObject()) }
                }
                return err("技能不存在")
            }
            else -> return err("未知 skill 动作")
        }
    }

    private fun wallet(action: String, a: JSONObject): String {
        val o = store("wallet.json")
        val arr = o.optJSONArray("items") ?: JSONArray().also { o.put("items", it) }
        when (action) {
            "list" -> return ok(JSONObject().put("items", arr))
            "add" -> {
                val name = a.optString("name").trim()
                val key = a.optString("key").trim()
                if (name.isBlank() || key.isBlank()) return err("名称和密钥都要填")
                for (i in 0 until arr.length()) if (arr.getJSONObject(i).optString("name") == name) return err("已存在同名密钥")
                arr.put(JSONObject().put("name", name).put("key", key).put("ts", System.currentTimeMillis()))
                saveEnt("wallet.json", o); return ok(JSONObject())
            }
            "remove" -> {
                val name = a.optString("name")
                val kept = JSONArray()
                for (i in 0 until arr.length()) if (arr.getJSONObject(i).optString("name") != name) kept.put(arr.getJSONObject(i))
                o.put("items", kept); saveEnt("wallet.json", o); return ok(JSONObject())
            }
            else -> return err("未知 wallet 动作")
        }
    }

    private fun retrieve(action: String, a: JSONObject): String = when (action) {
        "info" -> ok(JSONObject()
            .put("dir", File(context.filesDir, "yongwuzhijing/kb").apply { mkdirs() }.absolutePath)
            .put("files", File(context.filesDir, "yongwuzhijing/kb").list()?.size ?: 0)
            .put("embed", "keyword（本地关键词召回）")
            .put("vec", Knowledge.vecInfo().put("docs", Knowledge.count(context))))
        else -> err("未知 retrieve 动作")
    }

    private fun kb(action: String, a: JSONObject): String = when (action) {
        "search" -> ok(JSONObject().put("items", Knowledge.search(context, a.optString("q"), a.optInt("top", 6))))
        "count" -> ok(JSONObject().put("n", Knowledge.count(context)).put("vec", Knowledge.vecInfo()))
        "read" -> {
            val path = a.optString("path")
            val txt = Knowledge.read(context, path)
            if (txt.isBlank()) err("没找到这篇文档") else ok(JSONObject().put("text", txt.takeLast(20000)))
        }
        else -> err("未知 kb 动作")
    }

    // ================= tool：App 侧真实能做的事（2026-12-03） =================
    //
    // 起因（道友）："工具方面呢？有没有完善优化，调动方面呢？权限方面呢？技能方面呢？"
    // 查下来：检索里搜不到技能/命令；技能面板是个空壳；模型说"我做不到"时没有一条
    // 真正能执行的通道。这里补：这些能力真实存在，且**通过对话就能调动**。
    //
    // 边界（不动安全线）：只列只读/写 App 自己目录的动作；重启网关、改配置这类
    // 破坏性动作仍然只让用户在面板上点，不给模型调。

    private fun tool(action: String, a: JSONObject): String = when (action) {
        "list" -> ok(JSONObject().put("items", toolList()))
        // 统一入口：模型/用户说"执行 X"，这里真跑一次，返回输出
        "run" -> {
            val id = a.optString("id")
            val arg = a.optString("arg")
            when (id) {
                "time" -> ok(JSONObject().put("text", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())))
                "sysinfo" -> ok(toolSysInfo())
                "storage" -> ok(toolStorage())
                "mem" -> ok(JSONObject().put("text", Knowledge.memoryContext(context, arg, 6000)))
                "kb" -> ok(JSONObject().put("items", Knowledge.search(context, arg, 6)))
                "search" -> ok(JSONObject().put("items", SearchKit.search(context, arg, 6)))
                "lesson" -> ok(JSONObject().put("ok", Knowledge.addLesson(context, arg)))
                "remember" -> ok(JSONObject().put("ok", Knowledge.rememberFact(context, arg)))
                "daily" -> ok(JSONObject().put("ok", Knowledge.appendDaily(context, arg)))
                "files" -> ok(JSONObject().put("items", toolFiles()))
                "skills" -> ok(JSONObject().put("items", skillsCatalog()))
                // 2026-12-03：写代码/编译链路 —— 模型能在这里真的建项目、改文件、自检
                "proj-list" -> ok(JSONObject().put("text", ProjectKit.list(ProjectKit.root(context), arg)))
                "proj-read" -> ok(JSONObject().put("text", ProjectKit.read(ProjectKit.root(context), arg)))
                "proj-check" -> ok(JSONObject().put("text", ProjectKit.check(context, ProjectKit.root(context), arg)))
                "open-app" -> launch("app", JSONObject().put("pkg", arg), context)
                "installed-apps" -> launch("installed", JSONObject().put("match", arg), context)
                // 工具侧也只能"申请"，执行权在用户手上
                "shell" -> ok(JSONObject().put("req", ShellKit.request(context, arg, "模型发起", "")).put("note", "已提交待批，需要你点同意后才会执行"))
                else -> err("没有这个工具：" + id)
            }
        }
        else -> err("未知 tool 动作")
    }

    /**
     * 2026-12-03：项目域 —— 开发编程的落地通道（面板也能直接调）。
     * 与 ToolLoop 用的是同一个沙箱（files/projects），一处改两边都变。
     */
    private fun proj(action: String, a: JSONObject): String {
        val root = ProjectKit.root(context)
        return when (action) {
            "list" -> ok(JSONObject().put("text", ProjectKit.list(root, a.optString("dir"))))
            "read" -> ok(JSONObject().put("text", ProjectKit.read(root, a.optString("path"))))
            "write" -> ok(JSONObject().put("text", ProjectKit.write(root, a.optString("path"), a.optString("content"))))
            "patch" -> ok(JSONObject().put("text", ProjectKit.patch(root, a.optString("path"), a.optString("find"), a.optString("replace"))))
            "delete" -> ok(JSONObject().put("text", ProjectKit.delete(root, a.optString("path"))))
            "check" -> ok(JSONObject().put("text", ProjectKit.check(context, root, a.optString("path"))))
            "root" -> ok(JSONObject().put("path", root.absolutePath))
            else -> err("未知 proj 动作")
        }
    }

    /**
     * shell 域（2026-12-03 道友定）：模型能申请执行命令，但**必须用户点同意**。
     * 这一层是 UI 的入口；模型侧只能走 request，拿不到 approve。
     */
    private fun shell(action: String, a: JSONObject): String = when (action) {
        "request" -> {
            val cmd = a.optString("cmd").trim()
            if (cmd.isBlank()) err("命令为空")
            else ok(JSONObject().put("req", ShellKit.request(context, cmd, a.optString("why"), a.optString("cwd"))))
        }
        "list" -> ok(JSONObject().put("items", ShellKit.list(context)))
        "approve" -> ok(ShellKit.approve(context, a.optString("id"), a.optInt("timeout", 60)))
        "deny" -> ok(ShellKit.deny(context, a.optString("id")))
        else -> err("未知 shell 动作")
    }

    /** 工具清单：给面板展示，也给模型当"我能做什么"的事实依据 */
    private fun toolList(): JSONArray {
        val arr = JSONArray()
        fun add(id: String, name: String, desc: String, needs: String) {
            arr.put(JSONObject().put("id", id).put("name", name).put("desc", desc).put("arg", needs))
        }
        add("time", "当前时间", "手机本地时间", "")
        add("sysinfo", "设备信息", "型号/系统/剩余空间", "")
        add("storage", "存储占用", "App 数据与缓存大小", "")
        add("mem", "查记忆", "读长期记忆与相关教训（可带关键词）", "关键词(可空)")
        add("kb", "查随身文档", "在打包的 OpenClaw 文档里检索", "关键词")
        add("search", "联网搜索", "必应/百度，返回标题+链接+摘要", "关键词")
        add("lesson", "记教训", "把这次的坑写进 LESSONS.md", "一段话")
        add("remember", "记事实", "写进长期记忆 MEMORY.md", "一段话")
        add("daily", "记流水", "追加到当天记录", "一段话")
        add("files", "工作区文件", "列出 workspace 下的文件", "")
        add("skills", "技能清单", "内置技能及其能否调用", "")
        add("proj-list", "项目文件", "列出 App 项目目录（模型可读写）", "子目录(可空)")
        add("proj-read", "读项目文件", "读一个源码文件", "相对路径")
        add("proj-check", "检查代码", "JS/JSON 语法自检", "相对路径")
        add("open-app", "打开 App", "按包名拉起手机上已装的应用", "包名")
        add("installed-apps", "已装应用", "列出本机应用（可模糊匹配）", "关键词(可空)")
        add("shell", "执行命令", "申请执行 shell（需你点同意后才跑）", "命令")
        return arr
    }

    private fun toolSysInfo(): JSONObject {
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        wm.defaultDisplay.getMetrics(dm)
        val st = android.os.StatFs(context.filesDir.absolutePath)
        val freeMb = st.availableBytes / 1024 / 1024
        val totalMb = st.totalBytes / 1024 / 1024
        return JSONObject()
            .put("model", android.os.Build.MODEL)
            .put("brand", android.os.Build.BRAND)
            .put("android", android.os.Build.VERSION.RELEASE + " (API " + android.os.Build.VERSION.SDK_INT + ")")
            .put("screen", dm.widthPixels.toString() + "x" + dm.heightPixels)
            .put("freeMb", freeMb).put("totalMb", totalMb)
    }

    private fun toolStorage(): JSONObject {
        fun size(f: File): Long {
            if (!f.exists()) return 0
            if (f.isFile) return f.length()
            var n = 0L
            f.listFiles()?.forEach { n += size(it) }
            return n
        }
        val files = size(File(context.filesDir.absolutePath))
        val cache = size(context.cacheDir)
        return JSONObject()
            .put("filesMb", files / 1024 / 1024)
            .put("cacheMb", cache / 1024 / 1024)
            .put("path", context.filesDir.absolutePath)
    }

    /** 工作区文件列表（只在 App 自己的 files/workspace 里，不出这个目录） */
    private fun toolFiles(): JSONArray {
        val arr = JSONArray()
        val root = File(File(context.filesDir, "workspace"), "memory")
        root.mkdirs()
        root.listFiles()?.sortedByDescending { it.name }?.take(50)?.forEach {
            arr.put(JSONObject().put("name", it.name).put("size", it.length())
                .put("mtime", it.lastModified()))
        }
        return arr
    }

    // ================= 小工具 =================

    private fun ok(o: JSONObject): String {
        // 2026-12-01 修假绿：以前无条件 put("ok", true)，把内层已经写好的
        // ok:false（probe/models 失败）覆盖成成功 → 前端永远看到“✓ 连通”，
        // 只是 ms/text 缺失显示成 undefinedms /（空回复）。
        // 现在：内层已经明确给过 ok 就尊重它。
        if (!o.has("ok")) o.put("ok", true)
        return o.toString()
    }

    /**
     * 从视频里均匀抽 n 帧，转成 JPEG 文件。
     *
     * MediaMetadataRetriever 是系统 API，不需要任何第三方库或 ffmpeg。
     * 注意两点：
     *  - 必须 try/catch：损坏文件会让 getFrameAtTime 抛异常，不能让它冒到界面上变成 ANR
     *  - 抽完必须 release()，否则句柄泄漏，抽第二个视频就失败
     */
    private fun extractVideoFrames(video: File, n: Int): List<File> {
        val r = android.media.MediaMetadataRetriever()
        val out = ArrayList<File>()
        try {
            r.setDataSource(video.absolutePath)
            val durMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return out
            // 最多取前 180 秒：短视频通常是重点，长视频后面的帧大概率是空白结尾
            val span = minOf(durMs, 180_000L)
            val dir = File(gw.root, "attachments").apply { mkdirs() }
            val pts = if (n <= 1) listOf(span / 2) else (0 until n).map { i -> span * i / (n - 1).toLong() }.distinct()
            for (i in pts.indices) {
                val bmp = try {
                    r.getFrameAtTime(pts[i] * 1000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } catch (t: Throwable) { null }
                if (bmp == null) continue
                val f = File(dir, "frame-" + System.currentTimeMillis() + "-" + i + ".jpg")
                try {
                    f.outputStream().use { os ->
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, os)
                    }
                    if (f.length() > 0) out.add(f) else f.delete()
                } catch (t: Throwable) {
                    f.delete()
                } finally {
                    bmp.recycle()
                }
            }
            return out
        } catch (t: Throwable) {
            Boot.trace(context, "视频抽帧失败: " + (t.message ?: t.javaClass.simpleName))
            return out
        } finally {
            try { r.release() } catch (_: Throwable) {}
        }
    }


    // ================= 桌宠语音（进程内 voice-core） =================
    //
    // 起因：独立 App 跨进程调网关，不开分屏就回复超时。内核已搬进主 App（voice-core），
    // 这里用 Native.invoke("voice", ...) 驱动。麦克风权限要运行时申请，start 时若未授权会返回 needMic，
    // 由宿主 Activity 去请求（见 MainActivity 的权限链）。
    private fun voice(action: String, a: JSONObject, ctx: android.content.Context): String {
        return when (action) {
            "start" -> {
                if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    VoiceMic.request?.invoke()
                    ok(JSONObject().put("needMic", true))
                } else {
                    ok(JSONObject().put("began", VoiceController.start(ctx)))
                }
            }
            "stop" -> { VoiceController.stop(); ok(JSONObject().put("stopped", true)) }
        // 2026-12-12（道友：要带感情的语音）：UI 也能选语音风格
        "style" -> {
            val em = a.optBoolean("emotionVoice", true)
            val sp = a.optInt("speaker", -1)
            VoiceController.setVoiceStyle(em, sp)
            ok(JSONObject().put("emotionVoice", em).put("speaker", sp))
        }
            "destroy" -> { VoiceController.destroy(); ok(JSONObject().put("destroyed", true)) }
            "interrupt" -> { VoiceController.interrupt(); ok(JSONObject().put("interrupted", true)) }
            "status" -> ok(VoiceController.infoJson())
            "info" -> ok(VoiceController.infoJson())
            else -> err("未知 voice 动作: " + action)
        }
    }

    private fun err(msg: String): String = JSONObject().put("ok", false).put("err", msg).toString()

    /** 真实包版本（versionName + versionCode），不再用硬编码常量冒充 */
    private fun appVersionName(): String = try {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        val vn = pi.versionName ?: "?"
        val vc = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        vn + " (" + vc + ")"
    } catch (t: Throwable) { VERSION }

    private fun memInfo(ctx: Context): String = try {
        val rt = Runtime.getRuntime()
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        val mi = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        "堆 " + (rt.totalMemory() - rt.freeMemory()) / 1048576 + "/" + rt.maxMemory() / 1048576 + "MB · 系统可用 " + mi.availMem / 1048576 + "MB"
    } catch (t: Throwable) { "未知" }
}

/** 读文件尾部若干行（避免整文件进内存） */
object Tail {
    fun read(f: File, n: Int): String = try {
        if (!f.exists()) "(无)" else run {
            val len = f.length()
            if (len <= 512 * 1024L) {
                val lines = f.readLines()
                lines.takeLast(n).joinToString("\n")
            } else {
                java.io.RandomAccessFile(f, "r").use { raf ->
                    val start = maxOf(0L, len - 256 * 1024L)
                    raf.seek(start)
                    val buf = ByteArray((len - start).toInt())
                    raf.readFully(buf)
                    String(buf, Charsets.UTF_8).split('\n').takeLast(n).joinToString("\n")
                }
            }
        }
    } catch (t: Throwable) { "(读取失败: " + t.message + ")" }
}

/** 读 InputStream 到字符串（在 IO 线程调用） */
object Io {
    fun readAll(input: InputStream, max: Int = 4 * 1024 * 1024): String {
        val out = ByteArrayOutputStream()
        val b = ByteArray(8192)
        var total = 0
        while (true) {
            val r = input.read(b)
            if (r < 0) break
            total += r
            if (total > max) break
            out.write(b, 0, r)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

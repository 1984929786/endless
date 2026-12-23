package com.xundao.yongwuzhijing

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** 极简 HTTP（同步，调用方负责放到线程池） */
object Http {
    data class Resp(val code: Int, val text: String, val ms: Long)

    fun json(url: String, method: String, headers: Map<String, String>, body: String?, timeoutMs: Int): Resp {
        val t0 = System.currentTimeMillis()
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = method
            conn.connectTimeout = minOf(timeoutMs, 15000)
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: ByteArray(0).inputStream())
            val text = Io.readAll(stream)
            Resp(code, text, System.currentTimeMillis() - t0)
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    /**
     * SSE 流式。逐行回调（在调用线程上）。
     * 回调里抛自异常即中止（配合 StreamHandle.cancel 的 disconnect）。
     */
    fun streamSse(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Int,
        onConn: ((HttpURLConnection) -> Unit)? = null,
        onLine: (String) -> Unit
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = timeoutMs
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val errText = try { Io.readAll(conn.errorStream ?: ByteArray(0).inputStream()) } catch (t: Throwable) { "" }
            try { conn.disconnect() } catch (_: Throwable) {}
            throw StreamHttpError(code, errText.take(300))
        }
        try {
            // 2026-12-21 s65：把连接交给句柄，cancel/看门狗才能真的断开正在 readLine 的流。
            try { onConn?.invoke(conn) } catch (_: Throwable) {}
            val reader = conn.inputStream.bufferedReader(Charsets.UTF_8)
            while (true) {
                val line = reader.readLine() ?: break
                onLine(line)
            }
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
        return conn
    }

    class StreamHttpError(val code: Int, val body: String) : Exception("HTTP $code: $body")
}

/**
 * 一次流式对话的运行状态（跨线程）。
 * 写方：Http 线程；读方：JS 轮询 streamRead。
 */
class StreamHandle(val id: String, val sessionId: String) {
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    /** 2026-12-02：过程行 —— 让用户在界面上看到「它在干什么」（搜索/思考/工具）
     *  而不是长时间空白然后整段蹦出。每条带时间戳，前端只按顺序显示。 */
    private val steps = ArrayList<JSONObject>()
    @Volatile var done = false; private set
    @Volatile var started = false; private set
    @Volatile var error = ""; private set
    /** 2026-12-03：本轮里是否有工具调用（前端据此显示"正在用工具"） */
    @Volatile var usedTool = false; private set
    @Synchronized fun markToolUsed() { usedTool = true }
    @Volatile var cancelled = false; private set
    @Volatile private var conn: HttpURLConnection? = null
    // 2026-12-21 s65：原来系统提示存在 DirectClient 进程级全局变量里，
    // 两条会话并发送送会互相覆盖身份/记忆。改成每个句柄自带一份。
    @Volatile var sysPrompt: String = ""
    /** 2026-12-22 S107：本轮是否走网关 agent（停的时候必须额外发 chat.abort） */
    @Volatile var gwRun: Boolean = false
    /** 网关链路中止回调：用户点停止 / 看门狗超时都要让网关 agent 真的停手 */
    @Volatile var onGatewayAbort: (() -> Unit)? = null

    // 2026-12-21 s65：原来 conn 从没被赋值 → cancel/超时 disconnect 永远落空。
    @Synchronized fun bind(c: HttpURLConnection) {
        conn = c
        if (cancelled) try { c.disconnect() } catch (_: Throwable) {}
    }

    private val wdLock = Any()
    private var wdTask: java.util.concurrent.ScheduledFuture<*>? = null
    private fun cancelWatchdog() {
        synchronized(wdLock) {
            try { wdTask?.cancel(false) } catch (_: Throwable) {}
            wdTask = null
        }
    }

    @Synchronized fun markStarted() { started = true; kick() }

    /** 记一步过程。done=true 表示这步已完成（前端开绿勾），err 表示这步失败。 */
    @Synchronized fun step(msg: String, done: Boolean = false, err: Boolean = false) {
        if (done && steps.isNotEmpty()) {
            // 优先把最后一条同名/相邻的未完成步骤收尾，避免出现两条一样的
            val last = steps[steps.size - 1]
            if (!last.optBoolean("done") && msg.startsWith("搜到")) {
                last.put("s", msg).put("done", true)
                return
            }
        }
        steps.add(JSONObject().put("s", msg).put("done", done).put("err", err).put("t", System.currentTimeMillis()))
        if (steps.size > 40) steps.removeAt(0) // 防脏数据把快照撑大
    }

    /**
     * 2026-12-05：把上一行未完成的步骤换成新文字，而不是再压一行。
     * 起因：道友说「界面完全没展示工作过程」。旧逻辑只在工具调用前后各点一下，
     * 而“模型正在想、正在写、正在等首字节”那些真正耗时的阶段全是一片空白。
     * 用 upsert：同一阶段反复刷新描述，步骤列表才不会涨成一堆废话。
     */
    @Synchronized fun upsertStep(msg: String, done: Boolean = false, err: Boolean = false) {
        if (steps.isNotEmpty()) {
            val last = steps[steps.size - 1]
            if (!last.optBoolean("done")) {
                last.put("s", msg).put("err", err).put("t", System.currentTimeMillis())
                if (done) last.put("done", true)
                return
            }
        }
        step(msg, done, err)
    }
    /** 把含指定文字的未完成步骤标成完成（收尾时清掉一直挂着的「推理中…」）。 */
    @Synchronized fun finishStepContaining(needle: String) {
        try {
            for (o in steps) {
                if (!o.optBoolean("done") && o.optString("s").contains(needle)) o.put("done", true)
            }
        } catch (_: Throwable) {}
    }
    @Synchronized fun appendText(s: String) { text.append(s) }
    @Synchronized fun appendReasoning(s: String) { reasoning.append(s) }
    @Synchronized fun progress() { kick() }
    @Synchronized fun textOf(): String = text.toString()

    /** 2026-12-21 s66c：Qwen3.5 等模型吐思考时常常没有 <think> 开头（模板/模型自己），只有 </think> 收尾。
     *  取最后一个 </think> 之后；再清掉残留标签。界面快照与落盘都走这份。 */
    @Synchronized fun cleanText(): String {
        var s = text.toString()
        // 2026-12-21：Qwen3.5 经 MNN 模板可能只吐 </think> 不吐 <think>；也可能只有开标签没闭合。
        // 以前只处理闭合标签，遇到未闭合或两个都缺就把思考段当正文显示 → 乱回复观感。
        val close = s.lastIndexOf("</think>")
        val open = s.lastIndexOf("<think>")
        if (close >= 0) {
            s = s.substring(close + 8)
        } else if (open >= 0) {
            // 只有开标签：后面的全是思考，正文在开标签之前
            s = s.substring(0, open)
        }
        s = s.replace("<think>", "").replace("</think>", "")
        return s.trimStart()
    }
    @Synchronized fun fail(msg: String) { if (!done) { error = msg; done = true }; cancelWatchdog() }
    // 2026-12-03：收工回调。模型说完话不代表落盘了 —— 以前回复只活在这个句柄里，
    // 网关一重启就没了。NativeBridge 在这里把正文写进会话文件。
    @Volatile var onFinish: ((String) -> Unit)? = null

    @Synchronized fun markDone() {
        if (!cancelled) done = true
        cancelWatchdog()
        try { onFinish?.invoke(cleanText()) } catch (_: Throwable) {}
    }

    fun isCancelled() = cancelled

    @Synchronized fun cancel() {
        cancelled = true; done = true
        cancelWatchdog()
        try { conn?.disconnect() } catch (_: Throwable) {}
        try { onGatewayAbort?.invoke() } catch (_: Throwable) {}
    }

    // 2026-12-03：原来的看门狗只有一个 60 秒预算，**首字节之前也算在内**。
    // 网关跑工具（查配置、跑命令、搜网）时几十秒不发任何东西，于是被误判"无响应"。
    // 现在分两档：
    //   · 还没收到任何正文 → 给 300 秒（真在干活就别打断它）
    //   · 已经开始吐字   → 回到 60 秒空闲（中途卡死仍旧要救）
    // 网关侧的 `: keep-alive` 注释帧也会走 progress()，所以正常情况下根本不会触发。
    private fun kick(idleMs: Long = if (text.isEmpty()) FIRST_BYTE_MS else IDLE_MS) {
        if (done || cancelled) return
        // 2026-12-21 s65：以前每行 SSE 都 new 一个 Timer 线程又 cancel → 长回答上千个线程对象。
        // 改成共用一个调度线程，只 cancel 旧的 task 再 schedule 新的。
        synchronized(wdLock) {
            try { wdTask?.cancel(false) } catch (_: Throwable) {}
            wdTask = WATCHDOG.schedule({
                if (!done && !cancelled) {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                    val waited = if (text.isEmpty()) "等了 " + (idleMs / 1000) + " 秒还没开始回话" else "已经 " + (idleMs / 1000) + " 秒没有新内容"
                    fail("超时（" + waited + "），已停止。可能是模型/网关那边卡住了，重发一次试试。")
                    try { onGatewayAbort?.invoke() } catch (_: Throwable) {}
                }
            }, idleMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    companion object {
        /** 首字节预算：网关要先想、要调工具，慢是正常的。 */
        const val FIRST_BYTE_MS = 300_000L
        /**
         * 2026-12-05：从 60 秒提到 110 秒（贴近上限，但不是堵住闸门）。
         * 道友实测 0025：长回答在写到一半时被“已经 60 秒没有新内容”切断。
         * 但看门狗只在真的 60 秒整零字节时才触发。
         * 60 秒是我当年随手拍的数，没依据。真卡死时 110 秒也救得回来，
         * 但慢生成（尤其模型在按工具参数、写长文本时 CPU 打满）不会那么容易被误杀。
         * 下次若 110 秒还不够，不要无限加大 —— 先查为何服务端真的断流。
         */
        const val IDLE_MS = 110_000L

        /** 所有句柄共用的看门狗调度线程（守护线程，随进程退出） */
        private val WATCHDOG: java.util.concurrent.ScheduledExecutorService =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "wd").apply { isDaemon = true }
            }
    }

    @Synchronized fun snapshot(): JSONObject = JSONObject()
        .put("id", id)
        .put("sessionId", sessionId)
        .put("text", cleanText())
        .put("reasoning", reasoning.toString())
        .put("steps", JSONArray().also { a -> steps.forEach { a.put(it) } })
        .put("done", done)
        .put("started", started)
        .put("error", error)
        .put("tool", usedTool)
}

/** 直连提供商（OpenAI 兼容 SSE），带现场推理 */
object DirectClient {


    fun stream(provider: JSONObject, model: String, history: JSONArray, h: StreamHandle,
               tools: JSONArray? = null, streamOut: StringBuilder? = null,
               callsOut: MutableList<JSONObject>? = null, round: Int = 0,
               reasoningOut: StringBuilder? = null) {
        val baseUrl = provider.optString("baseUrl").trimEnd('/')
        val key = provider.optString("key")
        val mid = model.ifBlank { provider.optJSONArray("models")?.optJSONObject(0)?.optString("id") ?: "" }
        if (baseUrl.isBlank() || mid.isBlank()) { h.fail("提供商地址或模型为空"); return }
        val body = JSONObject().put("model", mid).put("stream", true).put("messages", withSys(history, h.sysPrompt))
        // 2026-12-17 s61：DeepSeek 思考模型（V4.1-Flash-1214 = deepseek-flash）的思考模式要求
        // 带 tool_calls 的 assistant 消息回传 reasoning_content，否则下一轮 400：
        //   "The reasoning_content in the thinking mode must be passed back to the API"。
        // 传 reasoning_effort=none 可以免回传，但那样 V4 就不思考了。
        // 选择：保留思考，由调用方把 reasoningOut 回填进 assistant 消息。
        if (tools != null && tools.length() > 0) {
            body.put("tools", tools)
            body.put("tool_choice", "auto")
        }
        try {
            // 2026-12-05：以前从点击发送到看首字之间是**完全静默的**（最长 300 秒）。
            // 用户看到的就是“卡住了、没反应、不知道它在不在干”。先报一声。
            h.step("已发出，等模型回应…")
            h.markStarted()
            Http.streamSse(baseUrl + "/chat/completions", mapOf("Authorization" to "Bearer " + key),
                body.toString(), 600000, { h.bind(it) }) { line ->
                if (h.isCancelled()) throw InterruptedException("cancelled")
                if (!line.startsWith("data:")) return@streamSse
                val payload = line.removePrefix("data:").trim()
                // 2026-12-21 s65：这里不能 markDone。agentStream 是逐轮调本函数的，
                // 带 tool_calls 的轮也会收到 [DONE]；提前标 done → 看门狗停、前端停轮询，
                // 后面几轮工具调用和最终回答都看不见。收尾由 agentStream 决定。
                if (payload == "[DONE]") return@streamSse
                try {
                    val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                        ?: return@streamSse
                    val rsn = if (d.has("reasoning_content")) d.optString("reasoning_content") else d.optString("reasoning", "")
                    if (rsn.isNotEmpty()) {
                        h.appendReasoning(rsn)
                        reasoningOut?.append(rsn)
                        // 2026-12-05：推理内容以前只存在句柄里，界面根本不显示 ——
                        // 但模型“正在想什么”恰恰是用户最想看见的过程。
                        h.upsertStep("思考中：" + rsn.trim().takeLast(60).replace("\n", " "))
                    }
                    val c = d.optString("content", "")
                    if (c.isNotEmpty()) { h.appendText(c); streamOut?.append(c) }
                    // 2026-12-03：累积工具调用分片（OpenAI 流式格式：id/name 在首片，arguments 逐片拼接）
                    d.optJSONArray("tool_calls")?.let { tcs ->
                        for (i in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(i) ?: continue
                            val idx = tc.optInt("index", i)
                            while ((callsOut?.size ?: 0) <= idx) callsOut?.add(JSONObject().put("id", "").put("name", "").put("args", ""))
                            val slot = callsOut?.getOrNull(idx) ?: continue
                            val f = tc.optJSONObject("function") ?: JSONObject()
                            if (tc.optString("id").isNotBlank()) slot.put("id", tc.optString("id"))
                            if (f.optString("name").isNotBlank()) slot.put("name", slot.optString("name") + f.optString("name"))
                            if (f.optString("arguments").isNotBlank()) slot.put("args", slot.optString("args") + f.optString("arguments"))
                            h.markToolUsed()
                        }
                    }
                    h.progress()
                } catch (_: Throwable) {}
            }
        } catch (e: InterruptedException) {
            h.fail("已停止")
        } catch (e: Http.StreamHttpError) {
            h.fail("接口返回 " + e.code + "：" + e.body)
        } catch (t: Throwable) {
            // 2026-12-05 修：以前这里不分青红皀白就把异常当「失败」上报。
            // 但「流被对端正常关掉」在 HttpURLConnection 里也可能是 IOException —— 
            // 内容已经收全了却因为一个无关的 IO 异常被标成错误。
            // 规则：只要已经收到正文，就当作完事，不再报错。
            if (h.textOf().isNotBlank()) h.markDone()
            else h.fail(t.message ?: t.javaClass.simpleName)
        }
    }
}

/** 在历史最前面插入随身文档（"参考手册"），不改动用户内容 */
fun withSys(history: JSONArray, sys: String): JSONArray {
    if (sys.isBlank()) return history
    val out = JSONArray()
    out.put(JSONObject().put("role", "system").put("content", sys))
    for (i in 0 until history.length()) out.put(history.getJSONObject(i))
    return out
}

/** 走网关 OpenAI 兼容接口（原生会话/工具/记忆；文本流式，无推理中间态）。必须带 x-openclaw-api-key。 */
object GatewayClient {
    /**
     * 2026-12-04：网关这条路也要能调工具。
     * 以前只有 direct 有 ToolLoop，走网关时模型是个哑巴 —— 明明能搜能写文件，却只能回答"我做不到"。
     * 这里复用 direct 那套解析：带 tools 请求，收集 tool_calls，交给 ToolLoop.exec 执行。
     */
    fun streamWithTools(port: Int, token: String, model: String, msgs: JSONArray, h: StreamHandle,
                        tools: JSONArray, textOut: StringBuilder, callsOut: ArrayList<JSONObject>, round: Int) {
        val headers = HashMap<String, String>()
        headers["Content-Type"] = "application/json"
        headers["Authorization"] = "Bearer " + token
        headers["x-openclaw-api-key"] = token
        // 2026-12-05 根治「每发一句就新开一个会话」（铁证来自实机截图）：
        // 网关 /v1/chat/completions 是**无状态接口**，读源码 dist/gateway-cli-*.js
        //   resolveSessionKey(): 先看 x-openclaw-session-key；没有就 `${prefix}:${randomUUID()}`
        // → 旧代码只发了 model/stream/messages，**从没带会话键**，网关就每条消息造一个
        //   一次性会话（截图里 bb3228e7…、8ab7eddf… 就是它造的）。
        // 现在：把 App 自己的会话 id 作为 session-key 带上，网关就会写回**同一个**文件。
        if (h.sessionId.isNotBlank()) headers["x-openclaw-session-key"] = h.sessionId
        if (model.isNotBlank()) headers["x-openclaw-model"] = model
        val body = JSONObject()
            .put("model", "openclaw/default")
            .put("stream", true)
            .put("messages", msgs)
        if (tools.length() > 0) body.put("tools", tools).put("tool_choice", "auto")
        val acc = JSONObject()
        var started = false
        // 2026-12-05：道友说「模型工作过程没实时显示，只能空等到总结」。
        // 这条是默认路径（网关流式）—— 以前整段只压一行 step，几十秒里界面一动不动。
        // 现在：等首字节报秒数、首字节到了报一句、输出中报字数。都用 upsertStep 刷同一行。
        var gotAny = false
        var chars = 0
        var lastBeat = System.currentTimeMillis()
        val t0 = lastBeat
        h.upsertStep("已交给网关，等模型回应…")
        Http.streamSse("http://127.0.0.1:$port/v1/chat/completions", headers, body.toString(), 600000, { h.bind(it) }) { line ->
            if (h.isCancelled()) throw InterruptedException("cancelled")
            if (!line.startsWith("data:")) {
                h.progress()
                val nowMs = System.currentTimeMillis()
                if (!gotAny && nowMs - lastBeat > 5000) {
                    lastBeat = nowMs
                    h.upsertStep("模型思考中… 已等 " + ((nowMs - t0) / 1000) + "s")
                } else if (gotAny && nowMs - lastBeat > 6000) {
                    lastBeat = nowMs
                    h.upsertStep("正在输出… 已 " + chars + " 字")
                }
                return@streamSse
            }
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") return@streamSse
            try {
                val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    ?: return@streamSse
                val c = d.optString("content", "")
                if (c.isNotEmpty()) {
                    // 2026-12-05（道友实测：点新会话回「Error: internal error」）：
                    // 网关流式分支自己抛异常时，会把 "Error: internal error" 当作**正文**写进流里
                    // （dist/gateway-cli-*.js 的 catch：content: "Error: internal error"）。
                    // App 以前把它当普通文字渲染，用户只能看到一句没头没尾的报错。
                    // 真正的异常只在网关自己的 stderr（gateway.log）里。
                    // 这里识别出来 → 去拉日志尾部，把真实原因找出来一起展示。
                    if (c.contains("internal error")) {
                        val why = InternalDiag.diagnose(c)
                        val shown = if (why.isNotBlank()) why else c
                        textOut.append(shown)
                        h.appendText(shown)
                        chars += shown.length; gotAny = true
                        if (round == 0 && !started) { h.markStarted(); started = true }
                    } else {
                        if (!gotAny) h.upsertStep("收到回应，正在生成…", done = true)
                        textOut.append(c)
                        chars += c.length; gotAny = true
                        if (round == 0 && !started) { h.markStarted(); started = true }
                        h.appendText(c)
                    }
                }
                // 2026-12-05 道友要求「全过程细节，不只是思考中」。
                // 网关的 tool_calls 是分帧吐过来的（先是函数名，再一点点参数），
                // 以前只是累积到 acc 里，界面上完全看不到 —— 用户等到最后才知道它干了什么。
                // 现在：每收到一次增量就把「第几轮 · 要调什么工具 + 参数前几十字」刷上去。
                val tcs = d.optJSONArray("tool_calls")
                if (tcs != null && tcs.length() > 0) {
                    ToolLoop.mergeCalls(acc, tcs)
                    val tc0 = tcs.optJSONObject(0)
                    val fn = tc0?.optJSONObject("function")
                    val nm = fn?.optString("name", "").orEmpty()
                    val idx = tc0?.optInt("index", 0) ?: 0
                    val slot = acc.optJSONObject(idx.toString())
                    val accName = slot?.optString("name", "").orEmpty()
                    val accArgs = slot?.optString("args", "").orEmpty()
                    val showName = accName.ifBlank { nm }
                    if (showName.isNotBlank()) {
                        val tail = if (accArgs.length > 48) accArgs.takeLast(48) else accArgs
                        h.upsertStep("第" + (round + 1) + "轮 · " + showName + (if (tail.isNotBlank()) "  " + tail else "") )
                    }
                }
                // 推理内容（reasoning）在网关流里也有，一样实时上屏
                val rsn = if (d.has("reasoning_content")) d.optString("reasoning_content") else d.optString("reasoning", "")
                if (rsn.isNotEmpty()) {
                    h.appendReasoning(rsn)
                    h.upsertStep("思考：" + rsn.trim().takeLast(50).replace("\n", " "))
                }
                // 2026-12-05：以前只有“收到正文”才 markStarted。模型一上来就调工具、不吐字时，
                // 看门狗会一直按「首字节预算」等下去（300 秒），界面上看起来像卡死。
                // 收到任何帧就说明连接活着，该算开始。
                if (!started) { h.markStarted(); started = true }
                // 等首字节期间也要有心跳（模型思考时几十秒没内容）
                val nowMs = System.currentTimeMillis()
                if (!gotAny && nowMs - lastBeat > 5000 && (tcs == null || tcs.length() == 0) && rsn.isEmpty()) {
                    lastBeat = nowMs
                    h.upsertStep("模型思考中… 已等 " + ((nowMs - t0) / 1000) + "s")
                }
                h.progress()
            } catch (_: Throwable) {}
        }
        ToolLoop.collectCalls(acc, callsOut)
    }

    fun stream(port: Int, token: String, model: String, history: JSONArray, h: StreamHandle) {
        try {
            streamOnce(port, token, model, history, h)
        } catch (e: Http.StreamHttpError) {
            // 2026-12-01：网关 buildAllowedModelSet 把 agents.defaults.models 当白名单，
            // 不在名单的模型一律 400 “Model 'x/y' is not allowed for agent 'main'”。
            // App 以前把这句吞成空气泡。现在：识别这个错误 → 去掉 x-openclaw-model 重试一次
            // （不带头就走该 agent 的默认模型，一定通），并把实情告诉用户。
            val body = e.body
            if (e.code == 400 || e.code == 403) {
                val notAllowed = body.contains("is not allowed for agent", true)
                if (notAllowed && model.isNotBlank()) {
                    try {
                        streamOnce(port, token, "", history, h)
                        h.appendText("\n\n（所选模型 " + model + " 未在网管白名单里，已自动回退到默认模型。" +
                            "到「脑」重新点一次「启用」可把它写进白名单。）")
                        return
                    } catch (t: Throwable) { /* 降级也失败，报原文 */ }
                }
                h.fail("网关返回 " + e.code + "：" + friendly(body))
                return
            }
            throw e
        } catch (e: InterruptedException) {
            h.fail("已停止")
        } catch (t: Throwable) {
            h.fail(t.message ?: t.javaClass.simpleName)
        }
    }

    /** 把网关 JSON 错误转成人话 */
    private fun friendly(body: String): String = try {
        val j = JSONObject(body)
        val msg = j.optJSONObject("error")?.optString("message").orEmpty()
        if (msg.isNotBlank()) msg else body.take(200)
    } catch (t: Throwable) { body.take(200) }

    private fun streamOnce(port: Int, token: String, model: String, history: JSONArray, h: StreamHandle) {
        val headers = mutableMapOf(
            "Authorization" to "Bearer " + token,
            "x-openclaw-api-key" to token
        )
        if (model.isNotBlank()) headers["x-openclaw-model"] = model
        val body = JSONObject()
            .put("model", "openclaw/default")
            .put("stream", true)
            .put("messages", history)
        h.step("已交给网关，等模型回应…")
        h.markStarted()
        var gotAny = false
        var chars = 0
        var lastBeat = System.currentTimeMillis()
        val t0 = lastBeat
        Http.streamSse("http://127.0.0.1:$port/v1/chat/completions", headers, body.toString(), 600000, { h.bind(it) }) { line ->
            if (h.isCancelled()) throw InterruptedException("cancelled")
            // 2026-12-03：网关每 10 秒发一条 `: keep-alive` 注释帧。
            // 它不进正文，但**证明对面还活着** —— 必须刷新看门狗，
            // 否则跑工具的几十秒里一个 data: 都没有，60 秒整直接被判"无响应"。
            if (!line.startsWith("data:")) {
                h.progress()
                // 2026-12-05：道友说「模型工作过程没实时显示，只能空等到总结」。
                // 这里以前只叫 progress() 什么也不上屏 —— 其实是对面还活着的最强证据。
                // 每 6 秒把「还在跑」写进过程行，用户能看见时间在走，而不是死屏。
                val nowMs = System.currentTimeMillis()
                if (gotAny && nowMs - lastBeat > 6000) {
                    lastBeat = nowMs
                    h.upsertStep("正在输出… 已 " + chars + " 字")
                }
                return@streamSse
            }
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") { h.markDone(); return@streamSse }
            try {
                val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    ?: return@streamSse
                val c = d.optString("content", "")
                if (c.isNotEmpty()) {
                    if (!gotAny) {
                        // 首字节到了：第一行过程改成「已开始回答」，用户立刻知道通了
                        h.upsertStep("收到回应，正在生成…", done = true)
                    }
                    h.appendText(c); gotAny = true; chars += c.length
                }
                // 2026-12-05：等首字节期间同样要有心跳（模型在思考时几十秒没内容）。
                val nowMs = System.currentTimeMillis()
                if (!gotAny && nowMs - lastBeat > 4000) {
                    lastBeat = nowMs
                    h.upsertStep("模型思考中… 已等 " + ((nowMs - t0) / 1000) + "s")
                }
                h.progress()
            } catch (_: Throwable) {}
        }
        h.markDone()
        // 2026-12-01：流结束了但一个字都没收到 —— 绝不能留个空气泡。
        // 之前就这种情况用户完全看不出发生了什么。
        if (!gotAny && h.textOf().isBlank() && !h.isCancelled()) {
            h.fail("网关返回了空回复（没收到任何正文）。可能是模型返回了空内容，或会话上下文异常。")
        }
    }
}


/**
 * ================= ToolLoop：让模型真的能动手 =================
 *
 * 起因（道友 2026-12-03）："增加一些开发项目的技能和工具，权限可以放开点，
 * 要不然开发编程无法展开。" —— 光有 tool 域（人能点）不够，模型自己得能调。
 *
 * 设计（照 OpenAI 标准 function calling，各家兼容接口都认）：
 *   1. 每轮请求都带上工具清单（tools）
 *   2. 模型返回 tool_calls → 本地执行 → 把结果当 role=tool 消息塞回历史
 *   3. 再请求，直到模型不再要工具（最多 MAX_ROUNDS 轮，防死循环）
 *
 * 权限边界（明确写在这里，不靠记性）：
 *   - 允许：读写 App 自己的项目目录 files/projects/、文件增删改查、检索、编译自检
 *   - 允许：联网搜索（只读）
 *   - 不允许：调网关启停/改配置（那是用户面板的事）、访问系统目录、执行任意 shell
 *   - 不执行 shell 是故意的：App 进程里 Shell 无沙箱，给了模型等于把手机交出去。
 *     要做真正的命令执行，走 GitHub CI（源码推送 → 云端编译 → 拉回产物）。
 */
object ToolLoop {
    // 2026-12-23 S122：6 轮连「打开时钟建一个闹钟」这种都跑不完（开App/点新建/点时间/输数字/确定/返回确认）。
    // 开源手机 Agent（Open-AutoGLM / Mobile-Agent）上限都在 20 轮上下；道友定：直接给 50 轮。
    // 防无限循环靠：同签名重复即停 + 连续两次屏幕没变化警告 / 三次直接停手。
    const val MAX_ROUNDS = 50

    /** 本地模型允许调的工具名（用于解析时过滤：模型在正文里写 JSON 不会被当成工具调用） */
    private val LOCAL_TOOL_NAMES: Set<String> by lazy {
        val s = HashSet<String>()
        try {
            val arr = localSpec()
            for (i in 0 until arr.length()) {
                val nm = arr.optJSONObject(i)?.optString("name") ?: continue
                if (nm.isNotBlank()) s.add(nm)
            }
        } catch (_: Throwable) {}
        s
    }

    /**
     * 2026-12-04：流式 tool_calls 是"碎"的 —— id/name 在首片，arguments 逐片拼。
     * direct 和 gateway 两条路都要这段，抽出来一份，别再复制粘贴（复制一次就是一处分叉的 bug）。
     */
    fun mergeCalls(acc: JSONObject, tcs: JSONArray) {
        for (i in 0 until tcs.length()) {
            val tc = tcs.optJSONObject(i) ?: continue
            val idx = tc.optInt("index", i)
            val key = idx.toString()
            val slot = acc.optJSONObject(key) ?: JSONObject().put("id", "").put("name", "").put("args", "").also { acc.put(key, it) }
            val f = tc.optJSONObject("function") ?: JSONObject()
            if (tc.optString("id").isNotBlank()) slot.put("id", tc.optString("id"))
            if (f.optString("name").isNotBlank()) slot.put("name", f.optString("name"))
            if (f.optString("arguments").isNotBlank()) slot.put("args", slot.optString("args") + f.optString("arguments"))
        }
    }

    /** 把累积器转成有序列表 */
    fun collectCalls(acc: JSONObject, out: ArrayList<JSONObject>) {
        val keys = acc.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 0 }
        for (k in keys) {
            val o = acc.optJSONObject(k) ?: continue
            if (o.optString("name").isNotBlank()) out.add(o)
        }
    }

    /** 工具清单（JSON Schema），和 NativeBridge.tool 域的 id 一一对应 */
    fun spec(): JSONArray {
        val arr = JSONArray()
        fun add(name: String, desc: String, props: JSONObject, required: JSONArray) {
            arr.put(JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", name).put("description", desc)
                    .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", required))))
        }
        val pArg = JSONObject().put("type", "string").put("description", "关键词或参数内容")
        add("search_web", "联网搜索，返回标题+链接+摘要。需要最新事实时必须先调它。", JSONObject().put("q", pArg), JSONArray().put("q"))
        add("recall_memory", "读取长期记忆与相关经验教训。回答『以前说过什么/我偏好什么』前先调它。", JSONObject().put("q", pArg), JSONArray().put("q"))
        add("remember_fact", "把一条稳定的事实写进长期记忆（用户偏好、项目约定）。", JSONObject().put("text", pArg), JSONArray().put("text"))
        add("record_lesson", "把这次踩的坑写成教训，下次自动生效。", JSONObject().put("text", pArg), JSONArray().put("text"))
        add("search_docs", "在随身离线文档（OpenClaw 手册）里检索。", JSONObject().put("q", pArg), JSONArray().put("q"))
        add("skill_list", "列出已有技能（遇到某类任务的步骤沉淀）。", JSONObject(), JSONArray())
        add("skill_read", "读取一个技能的完整步骤。", JSONObject().put("name", pArg), JSONArray().put("name"))
        add("skill_write", "新建或更新一个技能，把做法沉淀下来下次自动可用。",
            JSONObject().put("name", pArg).put("desc", JSONObject().put("type", "string").put("description", "一句话说明"))
                .put("content", JSONObject().put("type", "string").put("description", "步骤内容")),
            JSONArray().put("name").put("content"))
        add("skill_delete", "删除一个不需要的技能。", JSONObject().put("name", pArg), JSONArray().put("name"))
        add("learn_knowledge", "学会一条新知识（用户教你的、查证过的结论），写进长期知识库供以后检索。",
            JSONObject().put("title", pArg).put("content", JSONObject().put("type", "string").put("description", "知识内容")),
            JSONArray().put("title").put("content"))
        add("recall_knowledge", "从学过的知识库里检索相关条目。", JSONObject().put("q", pArg), JSONArray().put("q"))
        add("device_info", "设备型号/系统/屏幕/存储空间。", JSONObject(), JSONArray())
        add("current_time", "手机本地当前时间。", JSONObject(), JSONArray())
        add("file_list", "列出项目目录里的文件。", JSONObject().put("dir", pArg), JSONArray())
        add("file_read", "读一个文件（相对项目根）。", JSONObject().put("path", pArg), JSONArray().put("path"))
        add("file_write", "写/改一个文件（相对项目根，自动建目录）。写完请自己读回校验。",
            JSONObject().put("path", pArg).put("content", JSONObject().put("type", "string").put("description", "完整文件内容")),
            JSONArray().put("path").put("content"))
        add("file_patch", "按精确文本替换改文件里的一处（比整篇重写安全）。",
            JSONObject().put("path", pArg).put("find", JSONObject().put("type", "string")).put("replace", JSONObject().put("type", "string")),
            JSONArray().put("path").put("find").put("replace"))
        add("file_delete", "删除项目目录里的文件（软删，改名为 .del-时间戳）。", JSONObject().put("path", pArg), JSONArray().put("path"))
        add("code_check", "对项目里的 JS/JSON 做语法自检，返回错误列表。改完代码必须调它。",
            JSONObject().put("path", pArg), JSONArray().put("path"))
        // 注意：这条不是"执行"，是"申请"。用户不点同意就永远不跑 —— 措辞上也要如实告诉模型
        add("run_shell", "申请执行一条 shell 命令。你不会立刻拿到结果：命令会排队等用户在界面上点同意（或拒绝）。",
            JSONObject().put("cmd", JSONObject().put("type", "string").put("description", "要执行的命令"))
                .put("why", JSONObject().put("type", "string").put("description", "为什么需要这条命令")),
            JSONArray().put("cmd").put("why"))
        // 2026-12-21 S89：手机控制（无障碍）。要操作手机上其它 App 时用这几条。
        add("phone_tree", "看手机当前屏幕：返回当前App/键盘/焦点 + 带 #序号 的元素列表（文字/资源id/中心坐标/可点可输入）。操作其它 App 前必须先调它；每次动作后界面可能变了，要再调一次。", JSONObject(), JSONArray())
        add("phone_tap", "点屏幕。优先用 phone_tap(index=上一条 phone_tree 的#序号)：会校验界面没变才点，序号失效会让你重新看屏幕；也可传 x,y 像素坐标。",
            JSONObject().put("index", JSONObject().put("type", "number").put("description", "phone_tree 里的 #序号"))
                .put("x", JSONObject().put("type", "number").put("description", "屏幕像素 x"))
                .put("y", JSONObject().put("type", "number").put("description", "屏幕像素 y")),
            JSONArray())
        add("phone_open", "按名字打开 App（如 qq / 微信 / 设置）。比在桌面找图标快。",
            JSONObject().put("name", JSONObject().put("type", "string").put("description", "App 名字")), JSONArray().put("name"))
        add("phone_screenshot", "截当前手机屏幕（图片）。无障碍树看不到的自绘界面（小游戏/画布/小程序）用它；截完自动作为图片发给你（需当前模型支持看图）。", JSONObject(), JSONArray())
        add("phone_swipe", "在屏幕上滑动（像素坐标）。",
            JSONObject().put("x1", JSONObject().put("type", "number")).put("y1", JSONObject().put("type", "number"))
                .put("x2", JSONObject().put("type", "number")).put("y2", JSONObject().put("type", "number")),
            JSONArray().put("x1").put("y1").put("x2").put("y2"))
        add("phone_type", "往输入框写文字。优先 phone_type(index=phone_tree 里标 [可输入] 的#序号)：直接按坐标写入该框（不靠焦点）；也可不给 index 往当前焦点输入框写。",
            JSONObject().put("index", JSONObject().put("type", "number").put("description", "可输入节点的 #序号"))
                .put("text", JSONObject().put("type", "string").put("description", "要写入的文字")),
            JSONArray().put("text"))
        add("phone_key", "按系统键：back（返回）/ home（桌面）/ recents（多任务）/ notifications（通知栏）。",
            JSONObject().put("name", pArg), JSONArray().put("name"))
        return arr
    }

    /**
     * 2026-12-17 s61：本地小模型的「工具清单」。
     * MiniCPM5 的 chat template 原生按 <function name="..."><param name="...">值</param></function>
     * 理解工具调用，但 native 侧的 apply_chat_template 没接 tools 参数（Tokenizer 只收 messages + context），
     * 所以把这份精简工具表直接当纯文本写进 system prompt。
     * 只给本地 1B 模型能真用的三个：查时间、联网搜、读记忆。
     * file_write / run_shell 这类写了它也会乱，不放。
     */
    fun localSpec(): JSONArray {
        val arr = JSONArray()
        fun add(name: String, desc: String, params: JSONObject) {
            arr.put(JSONObject().put("name", name).put("description", desc).put("params", params))
        }
        // 2026-12-21：本地模型与 API 模型能力对齐（道友要求：能联网/搜索/调工具/能读能写）。
        // 工具集与 spec() 一致（除需审批的 run_shell 也保留，走同一审批队列）。
        add("current_time", "当前日期、时间、星期（手机时间）", JSONObject())
        // 2026-12-21 S90：手机控制排前面（0.8B 对前面的工具更敏感）
        add("phone_tree", "看手机当前屏幕：App/键盘/焦点 + 带 #序号 的元素（文字/资源id/中心坐标/可点可输入）", JSONObject())
        add("phone_tap", "点元素：优先 index=#序号（界面变了会拒绝，要重新 tree）；或 x、y 坐标", JSONObject().put("index", "序号").put("x", "像素x").put("y", "像素y"))
        add("phone_open", "打开 App（名字：qq/微信/设置）", JSONObject().put("name", "App 名字"))
        add("phone_screenshot", "截当前屏幕存成图片并作为图片发给你看（自绘界面/小游戏/无障碍树看不清时用它）", JSONObject())
        add("phone_swipe", "滑动屏幕", JSONObject().put("x1", "起点x").put("y1", "起点y").put("x2", "终点x").put("y2", "终点y"))
        add("phone_type", "往输入框写文字：优先 index=#可输入节点的序号（不靠焦点）；或不给 index 写焦点输入框", JSONObject().put("index", "#序号").put("text", "文字"))
        add("phone_key", "系统键 back/home/recents/notifications", JSONObject().put("name", "键名"))
        add("search_web", "联网搜索实时信息：新闻、天气、股价、今天发生了什么", JSONObject().put("q", "搜索词"))
        add("recall_memory", "在长期记忆里找相关内容（以前说过的事、偏好）", JSONObject().put("q", "关键词"))
        add("remember_fact", "记住一条稳定事实（用户偏好、项目约定）", JSONObject().put("text", "要记住的内容"))
        add("record_lesson", "记下一条教训，下次自动生效", JSONObject().put("text", "教训内容"))
        add("search_docs", "在随身离线文档里检索", JSONObject().put("q", "关键词"))
        add("skill_list", "列出已有技能", JSONObject())
        add("skill_read", "读取一个技能的步骤", JSONObject().put("name", "技能名"))
        add("skill_write", "新建/更新技能（把做法沉淀下来）", JSONObject().put("name", "技能名").put("desc", "一句话说明").put("content", "步骤内容"))
        add("skill_delete", "删除一个技能", JSONObject().put("name", "技能名"))
        add("learn_knowledge", "学会一条新知识（写进长期知识库，下次自动想起来）", JSONObject().put("title", "标题").put("content", "知识内容"))
        add("recall_knowledge", "检索学过的知识", JSONObject().put("q", "关键词"))
        add("device_info", "设备型号、系统版本、剩余存储", JSONObject())
        add("file_list", "列出项目目录里的文件", JSONObject().put("dir", "目录（可空）"))
        add("file_read", "读取项目里的一个文件", JSONObject().put("path", "相对路径"))
        add("file_write", "写或覆盖项目里的一个文件（自动建目录）", JSONObject().put("path", "相对路径").put("content", "完整文件内容"))
        add("file_patch", "按精确文本替换修改文件里的一处", JSONObject().put("path", "相对路径").put("find", "原文").put("replace", "新文"))
        add("file_delete", "删除项目里的文件（软删）", JSONObject().put("path", "相对路径"))
        add("code_check", "对 JS/JSON 文件做语法自检", JSONObject().put("path", "相对路径"))
        add("run_shell", "申请执行 shell 命令（等用户在界面点同意后才会跑）", JSONObject().put("cmd", "要执行的命令").put("why", "为什么需要"))
        return arr
    }

    /** 把 localSpec() 渲染成给本地小模型看的纯文本工具说明 */
    fun localSpecText(): String {
        val arr = localSpec()
        val sb = StringBuilder()
        // 2026-12-21：改成 Qwen3.5 模板原生的 <tool_call><function=..><parameter=..> 格式，
        // 与它的训练模板一致，0.8B 成功率比自造的 <function name=""> 高。
        sb.append("\n【可用工具】需要实时信息、查记忆、读写项目文件时，必须先调用下面的工具，格式严格按下面来：\n")
            .append("<tool_call>\n<function=工具名>\n<parameter=参数名>\n参数值\n</parameter>\n</function>\n</tool_call>\n")
            .append("一次只给一个调用，拿到结果后再决定下一步；不需要工具时直接回答，不要写 <tool_call>。\n")
            .append("例：<tool_call>\n<function=search_web>\n<parameter=q>\n今天成都天气\n</parameter>\n</function>\n</tool_call>\n")
            .append("例：<tool_call>\n<function=file_read>\n<parameter=path>\n项目说明.md\n</parameter>\n</function>\n</tool_call>\n")
            .append("文件路径都写相对项目目录的（如 notes/a.md），不要绝对路径和 ..。\n")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            sb.append("· ").append(o.optString("name")).append("：").append(o.optString("description"))
            val ps = o.optJSONObject("params")
            if (ps != null && ps.length() > 0) {
                sb.append("  参数：")
                val ks = ps.keys()
                var first = true
                while (ks.hasNext()) {
                    val k = ks.next()
                    if (!first) sb.append("、")
                    first = false
                    sb.append(k).append("（").append(ps.optString(k)).append("）")
                }
            }
            sb.append("\n")
        }
        sb.append("不需要工具时直接回答，不要写 <function>。\n")
        return sb.toString()
    }

    /**
     * 2026-12-17 s61：从本地小模型的输出里宽容地解析出工具调用。
     * 模型常有的几种写法都要能认：
     *   1. <function name="x"><param name="q">值</param></function>（模板标准形式）
     *   2. <function=x><param name="q">值</param></function>
     *   3. 参数缺 name 属性：<param>值</param> → 取该工具的参数名位置
     * 返回值：ArrayList<JSONObject>，每项 {name, args(JSONObject→JSON 串)}。
     * 没找到 → 空列表。
     */
    fun parseLocalCalls(text: String): ArrayList<JSONObject> {
        val out = ArrayList<JSONObject>()
        if (text.isBlank()) return out
        // 1) 标准/变体：<function name="...">、<function=...>、以及 Qwen3.5 实际吐的 <function search_web>
        val fnRe = Regex("<function\\s*(?:name\\s*=\\s*[\"']?([\\w.-]+)[\"']?|=([\\w.-]+)|([\\w.-]+))\\s*>([\\s\\S]*?)</function>")
        for (m in fnRe.findAll(text)) {
            val name = (m.groupValues[1].ifBlank { m.groupValues[2].ifBlank { m.groupValues[3] } }).trim()
            if (name.isEmpty() || name !in LOCAL_TOOL_NAMES) continue
            val body = m.groupValues[4]
            out.add(JSONObject().put("name", name).put("args", parseParams(name, body)))
        }
        // 1b) 没有 </function> 收尾的（Qwen3.5-0.8B 实机就吐过 <function search_web>...<param ...>）：
        // 从开标签吃到文本末尾，别让半截调用漏到界面上。
        if (out.isEmpty()) {
            val openRe = Regex("<function\\s*(?:name\\s*=\\s*[\"']?([\\w.-]+)[\"']?|=([\\w.-]+)|([\\w.-]+))\\s*>([\\s\\S]*)$")
            val m = openRe.find(text)
            if (m != null) {
                val name = (m.groupValues[1].ifBlank { m.groupValues[2].ifBlank { m.groupValues[3] } }).trim()
                if (name.isNotEmpty() && name in LOCAL_TOOL_NAMES) out.add(JSONObject().put("name", name).put("args", parseParams(name, m.groupValues[4])))
            }
        }
        // 1c) Qwen 原生工具格式：<tool_call>{"name":"search_web","arguments":{"q":"..."}}</tool_call>
        // （模型如果自带工具训练，这个格式比 XML function 更常见；两个都认，能力不丢）
        if (out.isEmpty()) {
            val tcRe = Regex("<tool_call>\\s*([\\s\\S]*?)\\s*</tool_call>")
            for (m in tcRe.findAll(text)) {
                try {
                    val o = JSONObject(m.groupValues[1].trim())
                    val nm = o.optString("name").trim()
                    if (nm.isEmpty() || nm !in LOCAL_TOOL_NAMES) continue
                    val a = o.opt("arguments")
                    val argsJson = when (a) {
                        is JSONObject -> a.toString()
                        is String -> a.ifBlank { "{}" }
                        else -> "{}"
                    }
                    out.add(JSONObject().put("name", nm).put("args", argsJson))
                } catch (_: Throwable) {}
            }
        }
        // 2) 也认裸 JSON 形式：{"name":"search_web","arguments":{...}}
        //    注意 arguments 可能嵌套花括号，所以按括号配对截出完整对象，不能用 [^{}]* 正则。
        if (out.isEmpty()) {
            var i = 0
            while (i < text.length) {
                val st = text.indexOf('{', i)
                if (st < 0) break
                var depth = 0; var inStr = false; var esc = false; var en = -1
                var j = st
                while (j < text.length) {
                    val ch = text[j]
                    if (inStr) {
                        if (esc) esc = false else if (ch == '\\') esc = true else if (ch == '"') inStr = false
                    } else {
                        if (ch == '"') inStr = true
                        else if (ch == '{') depth++
                        else if (ch == '}') { depth--; if (depth == 0) { en = j; break } }
                    }
                    j++
                }
                if (en < 0) break
                try {
                    val o = JSONObject(text.substring(st, en + 1))
                    val nm = o.optString("name").trim()
                    if (nm.isNotEmpty() && nm in LOCAL_TOOL_NAMES) {
                        val a = o.opt("arguments") ?: o.opt("parameters")
                        // 普通 JSON（如 package.json 的 name）即使撞了工具名，没 arguments 也不认（零参工具除外）
                        if (a == null && nm != "current_time" && nm != "device_info") {
                            i = en + 1
                            continue
                        }
                        val argsJson = when (a) {
                            is JSONObject -> a.toString()
                            is String -> a.ifBlank { "{}" }
                            else -> "{}"
                        }
                        out.add(JSONObject().put("name", nm).put("args", argsJson))
                    }
                } catch (_: Throwable) {}
                i = en + 1
            }
        }
        return out
    }

    /** 把工具调用标签从展示文本里剥干净（本地小模型格式不标准时不能把原始标签漏给用户）。 */
    fun stripLocalToolTags(text: String): String {
        var s = text
        s = s.replace(Regex("<function\\b[^>]*>[\\s\\S]*?</function>"), "")
        s = s.replace(Regex("<tool_call>[\\s\\S]*?</tool_call>"), "")
        // 未闭合的调用：从第一个 <function / <tool_call 起全部砍掉
        val i = s.indexOf("<function")
        if (i >= 0) s = s.substring(0, i)
        val t = s.indexOf("<tool_call>")
        if (t >= 0) s = s.substring(0, t)
        val j = s.indexOf("</function>")
        if (j >= 0) s = s.substring(j + 11)
        return s.trim()
    }

    private fun parseParams(toolName: String, body: String): String {
        val o = JSONObject()
        // <param name="x"> 与部分模板的 <parameter name="x"> 都认
        // 兼容 <param name="q">、Qwen3.5 原生 <parameter=q>、以及无参数名的 <param>值</param>。
        val pRe = Regex("<param(?:eter)?\\s*(?:(?:=\\s*)?(?:name\\s*=\\s*)?[\"']?([\\w.-]+)[\"']?)?\\s*>([\\s\\S]*?)</param(?:eter)?>")
        var idx = 0
        for (m in pRe.findAll(body)) {
            var k = m.groupValues[1].trim()
            if (k.isEmpty()) {
                k = when (toolName) {
                    "search_web" -> "q"
                    "recall_memory" -> "q"
                    else -> "param$idx"
                }
            }
            val v = m.groupValues[2].trim().removePrefix("<![CDATA[").removeSuffix("]]>")
            o.put(k, v)
            idx++
        }
        if (o.length() == 0) {
            // 没给 param 标签：把 body 当参数值，按工具映射
            val t = body.trim()
            if (t.isNotEmpty()) {
                when (toolName) {
                    "search_web", "recall_memory" -> o.put("q", t)
                }
            }
        }
        return o.toString()
    }

    /** 归一化：不同提供商用 arguments 字符串，少数直接给 object */
    private fun argString(tc: JSONObject): String {
        val f = tc.optJSONObject("function") ?: JSONObject()
        val a = f.opt("arguments")
        return when (a) {
            is String -> a.ifBlank { "{}" }
            is JSONObject -> a.toString()
            else -> "{}"
        }
    }

    /**
     * 2026-12-05：把工具参数压成一行短摘要，给人看。
     * 「用工具：exec」这种根本不叫过程 —— 用户要的是「它在干什么」。
     */
    fun shortArgs(argsJson: String): String {
        if (argsJson.isBlank()) return ""
        val brief = try {
            val o = JSONObject(argsJson)
            val key = o.keys().asSequence().firstOrNull { o.optString(it).isNotBlank() } ?: return ""
            o.optString(key)
        } catch (_: Throwable) { argsJson }
        val one = brief.replace("\n", " ").replace("  ", " ").trim()
        if (one.isBlank()) return ""
        return "：" + one.take(48) + (if (one.length > 48) "…" else "")
    }

    /** 执行一次工具调用，返回结果文本（永远不抛，错误也变成文本给模型看） */
    fun exec(name: String, argsJson: String, ctx: Context, projRoot: File): String {
        return try {
            val a = if (argsJson.isBlank()) JSONObject() else JSONObject(argsJson)
            when (name) {
                "search_web" -> SearchKit.asContext(SearchKit.search(ctx, a.optString("q"), 6))
                "recall_memory" -> Knowledge.memoryContext(ctx, a.optString("q"), 6000).ifBlank { "（没有相关记忆）" }
                "remember_fact" -> if (Knowledge.rememberFact(ctx, a.optString("text"))) "已记住" else "没写进去（内容为空）"
                "record_lesson" -> if (Knowledge.addLesson(ctx, a.optString("text"))) "已记下教训" else "没写进去（内容为空）"
                "search_docs" -> {
                    val arr = Knowledge.search(ctx, a.optString("q"), 5)
                    if (arr.length() == 0) "没检索到相关文档" else arr.toString()
                }
                "skill_list" -> Knowledge.skillList(ctx)
                "skill_read" -> Knowledge.skillRead(ctx, a.optString("name"))
                "skill_write" -> Knowledge.skillWrite(ctx, a.optString("name"), a.optString("desc"), a.optString("content"))
                "skill_delete" -> Knowledge.skillDelete(ctx, a.optString("name"))
                "learn_knowledge" -> Knowledge.learnKnowledge(ctx, a.optString("title"), a.optString("content"))
                "recall_knowledge" -> {
                    val r = Knowledge.recallKnowledge(ctx, a.optString("q"), 2000)
                    if (r.isBlank()) "（没有学到相关知识）" else r
                }
                "device_info" -> android.os.Build.MODEL + " / Android " + android.os.Build.VERSION.RELEASE +
                    " / 剩余 " + (android.os.StatFs(ctx.filesDir.absolutePath).availableBytes / 1024 / 1024) + "MB"
                "current_time" -> java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())
                "file_list" -> ProjectKit.list(projRoot, a.optString("dir"))
                "file_read" -> ProjectKit.read(projRoot, a.optString("path"))
                "file_write" -> ProjectKit.write(projRoot, a.optString("path"), a.optString("content"))
                "file_patch" -> ProjectKit.patch(projRoot, a.optString("path"), a.optString("find"), a.optString("replace"))
                "file_delete" -> ProjectKit.delete(projRoot, a.optString("path"))
                "code_check" -> ProjectKit.check(ctx, projRoot, a.optString("path"))
                "phone_tree" -> HandKit.tree(ctx)
                "phone_tap" -> {
                    if (a.has("index") && !a.isNull("index")) PhoneAgent.actWithNote(ctx) { PhoneAgent.tapIndex(ctx, a.optInt("index", -1)) }
                    else PhoneAgent.actWithNote(ctx) { HandKit.tap(ctx, a.optDouble("x", -1.0), a.optDouble("y", -1.0)) }
                }
                "phone_open" -> PhoneAgent.actWithNote(ctx) { PhoneAgent.openApp(ctx, a.optString("name")) }
                "phone_screenshot" -> {
                    val r = PhoneAgent.screenshot(ctx)
                    if (r.startsWith("SHOT:")) "已截图：" + r.removePrefix("SHOT:") else r
                }
                "phone_swipe" -> PhoneAgent.actWithNote(ctx) { HandKit.swipe(ctx, a.optDouble("x1", -1.0), a.optDouble("y1", -1.0), a.optDouble("x2", -1.0), a.optDouble("y2", -1.0)) }
                "phone_type" -> {
                    if (a.has("index") && !a.isNull("index")) PhoneAgent.typeAtNode(ctx, a.optInt("index", -1), a.optString("text"))
                    else PhoneAgent.actWithNote(ctx) { HandKit.type(ctx, a.optString("text")) }
                }
                "phone_key" -> PhoneAgent.actWithNote(ctx) { HandKit.key(ctx, a.optString("name")) }
                "run_shell" -> {
                    val r = ShellKit.request(ctx, a.optString("cmd"), a.optString("why"), "")
                    "已提交待批（编号 " + r.optString("id") + "）。用户同意后才会执行，请不要假设它已经跑过。"
                }
                else -> "没有这个工具：" + name
            }
        } catch (t: Throwable) {
            "工具执行出错：" + (t.message ?: t.javaClass.simpleName)
        }
    }
}

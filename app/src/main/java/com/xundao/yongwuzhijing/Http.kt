package com.xundao.yongwuzhijing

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
    @Volatile var cancelled = false; private set
    @Volatile private var conn: HttpURLConnection? = null

    private var watchdog: java.util.Timer? = null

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
    @Synchronized fun appendText(s: String) { text.append(s) }
    @Synchronized fun appendReasoning(s: String) { reasoning.append(s) }
    @Synchronized fun progress() { kick() }
    @Synchronized fun textOf(): String = text.toString()
    @Synchronized fun fail(msg: String) { if (!done) { error = msg; done = true }; watchdog?.cancel() }
    @Synchronized fun markDone() { if (!cancelled) done = true; watchdog?.cancel() }

    fun isCancelled() = cancelled

    @Synchronized fun cancel() {
        cancelled = true; done = true
        watchdog?.cancel()
        try { conn?.disconnect() } catch (_: Throwable) {}
    }

    // 2026-12-03：原来的看门狗只有一个 60 秒预算，**首字节之前也算在内**。
    // 网关跑工具（查配置、跑命令、搜网）时几十秒不发任何东西，于是被误判"无响应"。
    // 现在分两档：
    //   · 还没收到任何正文 → 给 300 秒（真在干活就别打断它）
    //   · 已经开始吐字   → 回到 60 秒空闲（中途卡死仍旧要救）
    // 网关侧的 `: keep-alive` 注释帧也会走 progress()，所以正常情况下根本不会触发。
    private fun kick(idleMs: Long = if (text.isEmpty()) FIRST_BYTE_MS else IDLE_MS) {
        if (done || cancelled) return
        watchdog?.cancel()
        watchdog = java.util.Timer("wd", true)
        watchdog!!.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (!done && !cancelled) {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                    val waited = if (text.isEmpty()) "等了 " + (idleMs / 1000) + " 秒还没开始回话" else "已经 " + (idleMs / 1000) + " 秒没有新内容"
                    fail("超时（" + waited + "），已停止。可能是模型/网关那边卡住了，重发一次试试。")
                }
            }
        }, idleMs)
    }

    companion object {
        /** 首字节预算：网关要先想、要调工具，慢是正常的。 */
        const val FIRST_BYTE_MS = 300_000L
        /** 开始吐字之后的空闲预算：卡死要能救。 */
        const val IDLE_MS = 60_000L
    }

    @Synchronized fun snapshot(): JSONObject = JSONObject()
        .put("id", id)
        .put("sessionId", sessionId)
        .put("text", text.toString())
        .put("reasoning", reasoning.toString())
        .put("steps", JSONArray().also { a -> steps.forEach { a.put(it) } })
        .put("done", done)
        .put("started", started)
        .put("error", error)
}

/** 直连提供商（OpenAI 兼容 SSE），带现场推理 */
object DirectClient {
    var sysSuffix: String = ""


    fun stream(provider: JSONObject, model: String, history: JSONArray, h: StreamHandle) {
        val baseUrl = provider.optString("baseUrl").trimEnd('/')
        val key = provider.optString("key")
        val mid = model.ifBlank { provider.optJSONArray("models")?.optJSONObject(0)?.optString("id") ?: "" }
        if (baseUrl.isBlank() || mid.isBlank()) { h.fail("提供商地址或模型为空"); return }
        val body = JSONObject().put("model", mid).put("stream", true).put("messages", withSys(history))
        try {
            h.markStarted()
            Http.streamSse(baseUrl + "/chat/completions", mapOf("Authorization" to "Bearer " + key),
                body.toString(), 600000) { line ->
                if (h.isCancelled()) throw InterruptedException("cancelled")
                if (!line.startsWith("data:")) return@streamSse
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") { h.markDone(); return@streamSse }
                try {
                    val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                        ?: return@streamSse
                    val rsn = if (d.has("reasoning_content")) d.optString("reasoning_content") else d.optString("reasoning", "")
                    if (rsn.isNotEmpty()) h.appendReasoning(rsn)
                    val c = d.optString("content", "")
                    if (c.isNotEmpty()) h.appendText(c)
                    h.progress()
                } catch (_: Throwable) {}
            }
            h.markDone()
        } catch (e: InterruptedException) {
            h.fail("已停止")
        } catch (e: Http.StreamHttpError) {
            h.fail("接口返回 " + e.code + "：" + e.body)
        } catch (t: Throwable) {
            h.fail(t.message ?: t.javaClass.simpleName)
        }
    }
}

/** 在历史最前面插入随身文档（"参考手册"），不改动用户内容 */
fun withSys(history: JSONArray): JSONArray {
    if (DirectClient.sysSuffix.isBlank()) return history
    val out = JSONArray()
    out.put(JSONObject().put("role", "system").put("content", DirectClient.sysSuffix))
    for (i in 0 until history.length()) out.put(history.getJSONObject(i))
    return out
}

/** 走网关 OpenAI 兼容接口（原生会话/工具/记忆；文本流式，无推理中间态）。必须带 x-openclaw-api-key。 */
object GatewayClient {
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
        h.markStarted()
        var gotAny = false
        Http.streamSse("http://127.0.0.1:$port/v1/chat/completions", headers, body.toString(), 600000) { line ->
            if (h.isCancelled()) throw InterruptedException("cancelled")
            // 2026-12-03：网关每 10 秒发一条 `: keep-alive` 注释帧。
            // 它不进正文，但**证明对面还活着** —— 必须刷新看门狗，
            // 否则跑工具的几十秒里一个 data: 都没有，60 秒整直接被判"无响应"。
            if (!line.startsWith("data:")) { h.progress(); return@streamSse }
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") { h.markDone(); return@streamSse }
            try {
                val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    ?: return@streamSse
                val c = d.optString("content", "")
                if (c.isNotEmpty()) { h.appendText(c); gotAny = true }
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

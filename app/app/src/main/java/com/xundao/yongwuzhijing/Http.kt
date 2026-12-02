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
                // 2026-12-02：readLine 是阻塞的，cancel()/看门狗只 disconnect，线程可能长时间卡在 read 里。
                // 用 ready() 预判 + 20ms 睡眠轮询；超时/取消时中断线程，靠 interrupt 标志退出。
                if (!reader.ready()) {
                    if (Thread.interrupted()) throw InterruptedException("cancelled")
                    Thread.sleep(20)
                    continue
                }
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
    @Volatile var done = false; private set
    @Volatile var started = false; private set
    @Volatile var error = ""; private set
    @Volatile var cancelled = false; private set
    // 2026-12-02：断流时用来判真停。用户主动停 / 看门狗超时 = 预期内；
    // 都不成立却断了 = 网关把连接掐了（长任务期间它一个字节都不写）。
    @Volatile private var userStop = false
    @Volatile private var timedOut = false
    @Volatile private var conn: HttpURLConnection? = null
    // 正在跑断流的流循环线程（读数据那个）；看门狗超时/取消时中断它
    @Volatile var worker: Thread? = null

    fun connect(c: HttpURLConnection) { conn = c }

    /** 流循环入口注册自己，方便 cancel/超时时中断 */
    fun attachWorker() { worker = Thread.currentThread() }

    private var watchdog: java.util.Timer? = null

    @Synchronized fun markStarted() { started = true; kick() }
    @Synchronized fun appendText(s: String) { text.append(s) }
    @Synchronized fun appendReasoning(s: String) { reasoning.append(s) }
    @Synchronized fun progress() { kick() }
    @Synchronized fun textOf(): String = text.toString()
    @Synchronized fun fail(msg: String) { if (!done) { error = msg; done = true }; watchdog?.cancel() }
    @Synchronized fun markDone() { if (!cancelled) done = true; watchdog?.cancel() }

    fun isCancelled() = cancelled

    @Synchronized fun cancel() {
        userStop = true
        cancelled = true; done = true
        watchdog?.cancel()
        try { conn?.disconnect() } catch (_: Throwable) {}
        try { worker?.interrupt() } catch (_: Throwable) {}
    }

    private fun kick(idleMs: Long = 300000) {
        if (done || cancelled) return
        watchdog?.cancel()
        watchdog = java.util.Timer("wd", true)
        watchdog!!.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (!done && !cancelled) {
                    synchronized(this@StreamHandle) { timedOut = true }
                    try { conn?.disconnect() } catch (_: Throwable) {}
                    try { worker?.interrupt() } catch (_: Throwable) {}
                    fail("超过 " + (idleMs / 1000) + " 秒没有任何输出，已停止（可能卡在长步骤或网络）")
                }
            }
        }, idleMs)
    }

    /** 流断了但用户没停、也没超时 —— 说明是网关那头把连接关了 */
    fun droppedByPeer() = !userStop && !timedOut && !done

    @Synchronized fun snapshot(): JSONObject = JSONObject()
        .put("id", id)
        .put("sessionId", sessionId)
        .put("text", text.toString())
        .put("reasoning", reasoning.toString())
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
            h.attachWorker()
            h.markStarted()
            val conn = Http.streamSse(baseUrl + "/chat/completions", mapOf("Authorization" to "Bearer " + key),
                body.toString(), 600000) { line ->
                if (h.isCancelled()) throw InterruptedException("cancelled")
                // 2026-12-02：读到数据就告诉看门狗「连接还是活的」，否则它只管发请求那一刻
                h.progress()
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
        h.attachWorker()
        h.markStarted()
        var gotAny = false
        // 2026-12-02：断开/超时时 streamSse 抛异常，conn 是拿不到的，所以不依赖它断连；
        // 看门狗只负责标记超时并让流循环在下一次线程中断检查时退出（readLine 换成 ready+中断）。
        val conn = Http.streamSse("http://127.0.0.1:$port/v1/chat/completions", headers, body.toString(), 600000) { line ->
            if (h.isCancelled()) throw InterruptedException("cancelled")
            // 2026-12-02：每收到一行（含网关的保活/事件）就重置看门狗，避免长步骤被误杀
            if (!line.startsWith("data:")) return@streamSse
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") { h.markDone(); return@streamSse }
            try {
                val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                    ?: return@streamSse
                val c = d.optString("content", "")
                if (c.isNotEmpty()) { h.appendText(c); gotAny = true }
            } catch (_: Throwable) {}
            h.progress()
        }
        if (h.droppedByPeer()) {
            // 2026-12-02：网关在这一轮里一个字节都没写就给关了（长任务/工具调用时它的 /v1 实现不发任何保活）。
            // 不能谎报「空回复」，直说实情。
            h.fail("网关中途断开了连接，这一轮没收到任何内容。原因多半是这轮在跑长任务（例如在看 CI、读写大量文件）" +
                "超过了网关连接寿命，或网关自己重启了。看「日志」里这一轮的记录；也可以换直连模式重发。")
            return
        }
        h.markDone()
        // 2026-12-01：流结束了但一个字都没收到 —— 绝不能留个空气泡。
        // 之前就这种情况用户完全看不出发生了什么。
        if (!gotAny && h.textOf().isBlank() && !h.isCancelled()) {
            h.fail("网关返回了空回复（没收到任何正文）。可能是模型返回了空内容，或会话上下文异常。")
        }
    }
}

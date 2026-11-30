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
    @Volatile var done = false; private set
    @Volatile var started = false; private set
    @Volatile var error = ""; private set
    @Volatile var cancelled = false; private set
    @Volatile private var conn: HttpURLConnection? = null

    private var watchdog: java.util.Timer? = null

    @Synchronized fun markStarted() { started = true; kick() }
    @Synchronized fun appendText(s: String) { text.append(s) }
    @Synchronized fun appendReasoning(s: String) { reasoning.append(s) }
    @Synchronized fun progress() { kick() }
    @Synchronized fun fail(msg: String) { if (!done) { error = msg; done = true }; watchdog?.cancel() }
    @Synchronized fun markDone() { if (!cancelled) done = true; watchdog?.cancel() }

    fun isCancelled() = cancelled

    @Synchronized fun cancel() {
        cancelled = true; done = true
        watchdog?.cancel()
        try { conn?.disconnect() } catch (_: Throwable) {}
    }

    private fun kick(idleMs: Long = 60000) {
        if (done || cancelled) return
        watchdog?.cancel()
        watchdog = java.util.Timer("wd", true)
        watchdog!!.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (!done && !cancelled) {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                    fail("超过 " + (idleMs / 1000) + " 秒无响应，已停止")
                }
            }
        }, idleMs)
    }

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
        val headers = mutableMapOf(
            "Authorization" to "Bearer " + token,
            "x-openclaw-api-key" to token,
            "x-openclaw-model" to model
        )
        val body = JSONObject()
            .put("model", "openclaw/default")
            .put("stream", true)
            .put("messages", history)
        try {
            h.markStarted()
            Http.streamSse("http://127.0.0.1:$port/v1/chat/completions", headers, body.toString(), 600000) { line ->
                if (h.isCancelled()) throw InterruptedException("cancelled")
                if (!line.startsWith("data:")) return@streamSse
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") { h.markDone(); return@streamSse }
                try {
                    val d = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")
                        ?: return@streamSse
                    val c = d.optString("content", "")
                    if (c.isNotEmpty()) h.appendText(c)
                    h.progress()
                } catch (_: Throwable) {}
            }
            h.markDone()
        } catch (e: InterruptedException) {
            h.fail("已停止")
        } catch (e: Http.StreamHttpError) {
            h.fail("网关返回 " + e.code + "：" + e.body)
        } catch (t: Throwable) {
            h.fail(t.message ?: t.javaClass.simpleName)
        }
    }
}

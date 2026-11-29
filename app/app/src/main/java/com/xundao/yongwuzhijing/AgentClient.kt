package com.xundao.yongwuzhijing

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenClaw 网关 HTTP 客户端
 * 探活 + 对话调用
 */
object AgentClient {
    private const val TAG = "AgentClient"
    const val BASE = "http://127.0.0.1:18800"
    const val TOKEN = GatewayLauncher.TOKEN

    @Volatile var enabled: Boolean = true
    @Volatile private var lastProbeOk: Boolean = false
    @Volatile private var lastProbeError: String = ""
    @Volatile private var lastChatNote: String = ""

    fun lastProbeOk(): Boolean = lastProbeOk

    fun probe(): Boolean {
        lastProbeError = ""
        lastProbeOk = false
        return try {
            val conn = URL("$BASE/v1/health").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $TOKEN")
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            val code = conn.responseCode
            conn.disconnect()
            lastProbeOk = code in 200..299
            lastProbeOk
        } catch (t: Throwable) {
            lastProbeError = t.message ?: ""
            false
        }
    }

    fun healthLine(): String {
        return if (probe()) "正常" else "不通" + if (lastProbeError.isNotBlank()) " ($lastProbeError)" else ""
    }

    fun chat(messages: List<Triple<String, String, String>>, note: String): ChatResult {
        lastChatNote = note
        return try {
            val payload = JSONObject().apply {
                put("model", GatewayLauncher.DEFAULT_MODEL)
                put("stream", false)
                put("messages", JSONArray().apply {
                    for ((role, content, _) in messages) {
                        put(JSONObject().apply { put("role", role); put("content", content) })
                    }
                })
            }

            val conn = URL("$BASE/v1/chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $TOKEN")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.connectTimeout = 60000
            conn.readTimeout = 60000

            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }

            val code = conn.responseCode
            val resp = if (code in 200..299) {
                conn.inputStream.bufferedReader().readText()
            } else {
                conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
            }
            conn.disconnect()

            if (code in 200..299) {
                val json = JSONObject(resp)
                val content = json.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content", "")
                    ?: ""
                lastChatNote = "ok"
                ChatResult(true, content)
            } else {
                lastChatNote = "HTTP $code"
                ChatResult(false, "", "HTTP $code: ${resp.take(200)}")
            }
        } catch (t: Throwable) {
            lastChatNote = t.message ?: ""
            ChatResult(false, "", t.message ?: "未知错误")
        }
    }

    fun selfTest(): String {
        return if (probe()) "探活 OK" else "探活 FAIL: $lastProbeError"
    }

    fun loadToken(cfg: File): Boolean {
        return try {
            if (!cfg.exists()) return false
            val json = JSONObject(cfg.readText())
            val token = json.optString("token", "")
            // Token 已在 GatewayLauncher 中处理，这里只验证配置完整性
            json.has("providers") && json.has("models")
        } catch (_: Throwable) { false }
    }

    data class ChatResult(val ok: Boolean, val text: String, val error: String = "")
}

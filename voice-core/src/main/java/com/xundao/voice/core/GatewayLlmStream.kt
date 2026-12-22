package com.xundao.voice.core

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 通过主 App 的内嵌网关说话。协议细节按阶段 A2 的源码结论：
 *
 *  - 端点：POST {baseUrl}/v1/chat/completions
 *  - 鉴权：`authorization: bearer <token>`（小写头名，实测网关只认这个形式）
 *  - 请求体：{"model":"...","stream":true,"messages":[...]}
 *  - 响应：SSE，每行 `data: {json}`，增量在 choices[0].delta.content，结束是 `data: [DONE]`
 *  - 网关每 5 秒发一次保活（空 data 或注释行），要能跳过而不是当成结束
 *  - 网关**没有 cancel 接口**：我们断开连接，服务端生成会跑完（白烧几秒 token，已知成本）
 *
 * 地址和 token 从桥拿（GatewayBridgeClient），拿不到就走 onError 让宿主提示。
 */
class GatewayLlmStream(
    private val appContext: Context,
    /** 宿主桥客户端（由宿主注入，内核不知道宿主是谁）。 */
    private val bridge: GatewayBridgeClient,
    // 2026-12-06 实测：主 App 的 OpenAI 兼容接口只认 `openclaw` 或 `openclaw/default`，
    // 传空字符串会被 400 拒（错误原文：Invalid `model`. Use `openclaw` or `openclaw/<agentId>`.）。
    // 注意：这只是「入口名」，**真正用哪个模型靠 x-openclaw-model 头**（读主 App Http.kt 源码得出）。
    private val model: String = "",
    /**
     * 会话键前缀。
     * 2026-12-07 道友实测：多点几次后请求全部排队，前一轮未跑完后几轮全卡死
     * （日志连发 5 次「已发给主 App」只回 1 次，其余全超 45 秒）。
     * 主 App 网关对同一会话串行处理 → 语音场景宁可丢跨轮记忆也不能阻塞。
     * 修法：每轮用全唯一 key，请求互不排队。
     */
    private val sessionKey: String = "voice-pet",
    /** 空则每次现取。允许宿主注入（合入主 App 后可省掉桥）。 */
    private val fixedEndpoint: GatewayBridgeClient.Endpoint? = null,
    /** 2026-12-22 S108b：语音模式可注入专用系统提示（手机操作路由用），默认保持桌宠提示 */
    private val systemPrompt: String = VOICE_SYSTEM_PROMPT
) : LlmStream {

    private companion object {
        const val TAG = "GatewayLlm"
        // 语音场景系统提示已提到文件末尾的顶层常量 VOICE_SYSTEM_PROMPT（2026-12-12），
        // 原因：本地模型 LocalLlmStream 也要用同一份提示词，private companion 外部不可见。
        // 改提示词只改那一个地方。
        const val CONNECT_TIMEOUT = 8000
        // 2026-12-06 实测：DeepSeek 首字 60s+（主 App 界面「已等 69s」）。原来 60s 必超时，
    // 拉到 180s：让「模型慢」暴露成看得见的等待，而不是插件先放弃、误报成桥坏了。
    const val READ_TIMEOUT = 180000
    }

    @Volatile private var current: CancelHandle? = null

    private val seq = AtomicInteger(0)

    override fun send(
        text: String,
        onChunk: (String) -> Unit,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): CancelHandle {
        val cancelled = AtomicBoolean(false)
        val handle = CancelHandle {
            cancelled.set(true)
            try { current = null } catch (_: Throwable) {}
        }
        current = handle

        Thread({
            var conn: HttpURLConnection? = null
            try {
                val ep = fixedEndpoint ?: bridge.fetch(appContext)
                    ?: throw IllegalStateException("拿不到主 App 网关（未安装/未启动/签名不一致）")

                val url = URL("${ep.url.trimEnd('/')}/v1/chat/completions")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT
                    readTimeout = READ_TIMEOUT
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "text/event-stream")
                    // 2026-12-07：主 App 在后台时，若走 gzip 流式，数据会在解压缓冲里积压。
                    // 明确 identity + 不复用连接，减少内核/网关缓冲带来的延迟。
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Connection", "close")
                    setRequestProperty("Cache-Control", "no-cache")
                    // 源码结论：只认小写 authorization + bearer
                    setRequestProperty("authorization", "bearer ${ep.token}")
                    setRequestProperty("x-openclaw-api-key", ep.token)
                    // 真实模型名：主 App 就是靠这个头把请求转给 stepfun/step-3.7-flash 的。
                    // 不传 → 网关退默认模型（慢 + 时有时无），2026-12-06 实测对证。
                    if (model.isNotBlank()) setRequestProperty("x-openclaw-model", model)
                    // 固定会话键：同一通电话内用同一个 key，网关侧只会是一个会话（不会每句新建一堆），
                    // 记忆由我们自己在 promptWithHistory 里拼，不靠网关跨会话记。
                    // 串行化风险：新一句来时 onUtterance 已 llmHandle.cancel() 作废旧轮，不会堆队。
                    setRequestProperty("x-openclaw-session-key", sessionKey)
                }

                val body = JSONObject().apply {
                    // 2026-12-06 读主 App Http.kt 源码得出的真相：
                    //   body.model = "openclaw/default"
                    //   ✗ 真实模型 → x-openclaw-model 头（native 就是这样转给 provider 的）
                    //   ✗ 会话键   → x-openclaw-session-key 头
                    // 之前插件只传 "openclaw"、不带 x-openclaw-model，网关不知道要 StepFun，
                    // 只能走默认路径 → 又慢又时有时无。跟着主 App 的写法改。
                    put("model", "openclaw/default")
                    put("stream", true)
                    // 2026-12-22 S108c（道友要求）：语音通话也要能调工具！
                    // 不再传 tools:[] / tool_choice:none（那两个会禁掉网关 agent 的工具）。
                    put("messages", org.json.JSONArray().apply {
                        // 2026-12-07 读网关源码确认：role=system 的消息会被提取成 extraSystemPrompt 真正生效。
                        // 道友要求：①桌宠回复要一两句口语短话，不许几百字；②别长考、别用工具，直接说。
                        put(JSONObject().apply {
                            put("role", "system")
                            put("content", systemPrompt)
                        })
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", text)
                        })
                    })
                }.toString()

                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                if (code !in 200..299) {
                    val err = try {
                        conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    } catch (_: Throwable) { "" }
                    throw IllegalStateException("HTTP $code ${err.take(200)}")
                }

                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { rd ->
                    var line: String?
                    var sawDone = false
                    while (!cancelled.get()) {
                        line = rd.readLine() ?: break
                        val raw = line.trim()
                        if (raw.isEmpty()) continue              // 空行 = 事件分隔，跳过
                        if (raw.startsWith(":")) continue        // SSE 注释（保活用）
                        if (!raw.startsWith("data:")) continue   // event: / id: 等无关行
                        val payload = raw.removePrefix("data:").trim()
                        if (payload.isEmpty()) continue          // 保活心跳
                        if (payload == "[DONE]") { sawDone = true; break }
                        val chunk = extractDelta(payload)
                        if (!chunk.isNullOrEmpty()) {
                            // 2026-12-22 S108b：工具模式下网关会把工具进度写成 <<WZJ:tool|…>> 标记，
                            // TTS 不能把它们念出来 → 剥掉；正文分片照常交给 TTS。
                            val out = chunk.replace(Regex("<<WZJ:[^>]*>>"), "")
                            if (out.isNotEmpty()) onChunk(out)
                        }
                    }
                    if (cancelled.get()) return@Thread
                    if (!sawDone) Log.i(TAG, "流结束但没见到 [DONE]（可能是网关断流）")
                    onDone()
                }
            } catch (t: Throwable) {
                if (!cancelled.get()) {
                    Log.w(TAG, "请求失败：${t.javaClass.simpleName} ${t.message}")
                    onError(t)
                }
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
                if (current === handle) current = null
            }
        }, "voice-llm").start()

        return handle
    }

    /** 从一条 SSE data 里取增量文本。结构变了就返回 null，不让解析错误炸掉整条流。 */
    private fun extractDelta(json: String): String? {
        return try {
            val o = JSONObject(json)
            val choices = o.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val c0 = choices.optJSONObject(0) ?: return null
            val delta = c0.optJSONObject("delta")
            if (delta != null) {
                val content = delta.optString("content", "")
                if (content.isNotEmpty()) content else null
            } else {
                // 有些实现不流式时给 message.content
                val m = c0.optJSONObject("message")?.optString("content", "")
                if (m.isNullOrEmpty()) null else m
            }
        } catch (t: Throwable) {
            Log.w(TAG, "解析 chunk 失败：${t.message} / ${json.take(120)}")
            null
        }
    }
}

/** VAL_VOICE_PROMPT_TOPLEVEL
 * 语音场景系统提示（原 GatewayLlmStream.companion 私有常量，提成顶层供本地模型复用）。
 * 改提示词只改这里，网关与本地模型自动同步。
 * 2026-12-12 CI：不能写 internal —— gate-core 是独立 Gradle 模块，
 * internal 只在模块内可见，app 模块的 LocalModelStore 访问不到。
 */
const val VOICE_SYSTEM_PROMPT = "你现在是用户的语音桌宠，正在和他实时语音对话。" +
            "规则：每次只回一到两句很短的口语，像朋友聊天，不超过50个字；不要用列表、分点、标题；" +
            "直接说人话，不要「好的」「当然」这类开场白；避免括号和表情符号。" +
            "普通闲聊直接回答，不要调工具；需要查事实、搜索、时间、记忆、文件或操作手机时才调工具，能一次做完就不要拆多步。" +
            "直接说内容：不要在开头加任何标记、序号、括号说明或音效词。"

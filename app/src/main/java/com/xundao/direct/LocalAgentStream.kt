package com.xundao.direct

import android.content.Context
import com.xundao.voice.core.CancelHandle
import com.xundao.voice.core.LlmStream
import com.xundao.yongwuzhijing.Knowledge
import com.xundao.yongwuzhijing.ProjectKit
import com.xundao.yongwuzhijing.ToolLoop
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 2026-12-24 S131：本地模型在「语音通话」里的工具版（和文字聊天 agentLocal 同一套工具循环）。
 *
 * 文字聊天走 ToolLoop.localSpec + parseLocalCalls + exec；语音原来只接了 LocalLlmStream（没工具），
 * 所以语音比文字笨一截。这里在语音里也跑完整工具循环（手机控制/搜索/记忆/读写文件…），
 * 每轮只把最终正文交给 TTS；历史自己保存（最近 6 轮）。
 */
class LocalAgentStream(
    private val ctx: Context,
    private val modelId: String
) : LlmStream {
    private val cancelled = AtomicBoolean(false)
    private val history = ArrayList<Pair<String, String>>()

    override val keepsOwnHistory: Boolean get() = true

    override fun resetConversation() {
        synchronized(history) { history.clear() }
    }

    override fun send(
        text: String,
        onChunk: (String) -> Unit,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): CancelHandle {
        cancelled.set(false)
        val t = Thread {
            run job@{
                try {
                    val s = LocalModelStore.session(ctx, modelId)
                        ?: throw IllegalStateException("本地模型未就绪：请先在「添加模型 → 本机运行」里下载")
                    s.setMaxNewTokens(2048)
                    val tools = try { ToolLoop.localSpec() } catch (_: Throwable) { JSONArray() }
                    val sys = Knowledge.localSysPrompt(ctx, tools, text)
                    s.setSystemPrompt(sys)
                    val msgs = JSONArray()
                    msgs.put(JSONObject().put("role", "system").put("content", sys))
                    synchronized(history) {
                        for ((u, a) in history) {
                            msgs.put(JSONObject().put("role", "user").put("content", u))
                            msgs.put(JSONObject().put("role", "assistant").put("content", a))
                        }
                    }
                    val projRoot = ProjectKit.root(ctx)
                    var pending = text
                    val trace = StringBuilder()
                    var finalText = ""
                    var lastSig = ""
                    for (round in 0 until ToolLoop.MAX_ROUNDS) {
                        if (cancelled.get()) return@job
                        val out = StringBuilder()
                        s.generateWithHistory(pending, msgs.toString()) { chunk ->
                            if (cancelled.get()) true
                            else { if (!chunk.isNullOrEmpty()) out.append(chunk); false }
                        }
                        val raw = out.toString()
                        val calls = try { ToolLoop.parseLocalCalls(raw) } catch (_: Throwable) { ArrayList<JSONObject>() }
                        if (calls.isEmpty() || round >= ToolLoop.MAX_ROUNDS - 1) {
                            finalText = present(raw); break
                        }
                        val sig = calls.joinToString("|") { it.optString("name") + ":" + it.optString("args") }
                        if (sig == lastSig) { finalText = present(raw); break }
                        lastSig = sig
                        for (c in calls) {
                            if (cancelled.get()) return@job
                            val name = c.optString("name")
                            val args = c.optString("args")
                            val res = try { ToolLoop.exec(name, args, ctx, projRoot) } catch (e: Throwable) {
                                "工具出错：" + (e.message ?: e.javaClass.simpleName)
                            }
                            trace.append("上一轮你调用了 ").append(name).append(ToolLoop.shortArgs(args)).append("，结果：\n")
                            trace.append("<tool_response name=\"").append(name).append("\">")
                                .append(res.take(8000)).append("</tool_response>\n")
                        }
                        if (trace.length > 12000) trace.delete(0, trace.length - 12000)
                        pending = "用户问题：" + text + "\n\n" + trace.toString().trimEnd() +
                            "\n请根据上面的工具结果，直接回答用户问题。"
                    }
                    if (finalText.isNotBlank()) {
                        synchronized(history) {
                            history.add(text to finalText)
                            while (history.size > 60) history.removeAt(0)
                        }
                        onChunk(finalText)
                        onDone()
                    } else onDone()
                } catch (e: Throwable) {
                    if (!cancelled.get()) onError(e)
                }
            }
        }
        t.name = "local-voice-agent"
        t.isDaemon = true
        t.start()
        return CancelHandle { cancelled.set(true) }
    }

    private fun present(raw: String): String {
        var s = ToolLoop.stripLocalToolTags(raw)
        val close = s.lastIndexOf("</think>")
        val open = s.lastIndexOf("<think>")
        if (close >= 0) s = s.substring(close + 8)
        else if (open >= 0) s = s.substring(0, open)
        return s.replace("<think>", "").replace("</think>", "").trim()
    }
}

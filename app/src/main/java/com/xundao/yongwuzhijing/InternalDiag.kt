package com.xundao.yongwuzhijing

import android.content.Context
import java.io.File

/**
 * 2026-12-05（道友点新会话回「Error: internal error」）：
 *   网关流式分支自己抛异常时，会把 "Error: internal error" 当成**正文**写进流里，
 *   真正的异常只在网关自己的 stderr（gateway.log）。
 *   Http 里原来直接调 GatewayLauncher / Tail，编译期 Unresolved reference 炸了；
 *   这里把「日志位置 + 诊断」收成一个独立的小工具，Http 只依赖它。
 */
object InternalDiag {

    /** 日志文件位置（NativeBridge 的网关信息接口拿到后注入；没有就现算） */
    @Volatile var logFile: File? = null

    fun attach(ctx: Context) {
        if (logFile == null) {
            logFile = try { GatewayLauncher.get(ctx).logFile() } catch (_: Throwable) { null }
        }
    }

    /** 从网关日志尾部找出这次失败的真因。找不到就给一句能行动的话。 */
    fun diagnose(rawContent: String = ""): String {
        val f = logFile
        val tail = try { if (f != null && f.exists()) Tail.read(f, 400) else "" } catch (_: Throwable) { "" }
        val real = pick(tail)
        if (real.isBlank()) {
            return "\n\n（网关内部报错，但日志里没找到具体原因）\n" +
                "完整日志见「设置 → 日志」。"
        }
        return "\n\n网关内部出错，真实原因：\n" + real +
            "\n\n（完整日志见「设置 → 日志」）"
    }

    private fun pick(tail: String): String {
        if (tail.isBlank() || tail == "(无)") return ""
        val keys = listOf(
            "chat completion failed", "streaming response failed", "non-stream response failed",
            "request failed", "failed:", "Error:", "error:"
        )
        val lines = tail.split('\n')
        var hit = ""
        for (i in lines.indices.reversed()) {
            val ln = lines[i]
            if (keys.any { ln.contains(it) } && !ln.contains("internal error")) { hit = ln.trim(); break }
        }
        if (hit.isBlank()) hit = lines.lastOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (hit.isBlank()) return ""
        return if (hit.length > 600) hit.take(600) + "…" else hit
    }
}

package com.xundao.yongwuzhijing

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * WebView ↔ Kotlin 桥梁
 * 负责：启动页跳转、网关控制、API key 管理、会话存储、诊断
 */
class NativeBridge(private val context: Context) {

    companion object {
        private const val TAG = "NativeBridge"
    }

    @Volatile private var lastSource: String = "none"
    private val sessionsDir = File(context.filesDir, "sessions").apply { mkdirs() }

    // ========== 启动流程 ==========

    /** 启动页就绪后调用：跳转到主界面 */
    @JavascriptInterface
    fun enterMain(): String {
        try {
            val wv = (context as? MainActivity)?.web ?: return "no-webview"
            wv.post { wv.loadUrl("file:///android_asset/ui/index.html") }
            return "ok"
        } catch (t: Throwable) { return "err: ${t.message}" }
    }

    @JavascriptInterface
    fun appVersion(): String = "4.0.0"

    // ========== 网关控制 ==========

    @JavascriptInterface
    fun status(): String {
        val gw = GatewayLauncher.get(context)
        return if (gw.isRunning()) "agent" else "offline"
    }

    @JavascriptInterface
    fun mode(): String {
        val enabled = AgentClient.enabled
        return when {
            !enabled -> "off"
            AgentClient.probe() -> "agent"
            else -> "local"
        }
    }

    @JavascriptInterface
    fun gwInfo(): String {
        val gw = GatewayLauncher.get(context)
        val o = JSONObject()
        o.put("port", GatewayLauncher.PORT)
        o.put("proc", GatewayLauncher.procAlive())
        o.put("probe", AgentClient.probe())
        o.put("health", AgentClient.healthLine())
        o.put("home", File(context.filesDir, "openclaw/home").absolutePath)
        o.put("lastNote", AgentClient.lastChatNote)
        o.put("err", AgentClient.lastProbeError)
        o.put("steps", gw.diag())
        o.put("hasConfig", File(context.filesDir, "openclaw/home/openclaw.json").exists())
        o.put("extracted", File(context.filesDir, "openclaw/runtime/openclaw.mjs").exists())
        o.put("logTail", tail(File(context.filesDir, "openclaw/gateway.log"), 40))
        return o.toString()
    }

    @JavascriptInterface
    fun gwStart(): String {
        val t0 = System.currentTimeMillis()
        return try {
            val gw = GatewayLauncher.get(context)
            val ok = gw.start()
            val ms = System.currentTimeMillis() - t0
            if (ok) {
                AgentClient.loadToken(File(context.filesDir, "openclaw/home/openclaw.json"))
                "已启动 ${ms}ms | " + gw.diag()
            } else {
                "启动失败 ${ms}ms | " + gw.diag()
            }
        } catch (t: Throwable) { "异常: ${t.message}" }
    }

    @JavascriptInterface
    fun gwTest(): String {
        val t0 = System.currentTimeMillis()
        val r = AgentClient.chat(listOf(Triple("user", "只回答两个字：在线", "")), "ywzj-diag")
        val ms = System.currentTimeMillis() - t0
        if (r.ok) return "成功 ${ms}ms: " + r.text.take(60)

        val hint = try {
            val log = File(context.filesDir, "openclaw/gateway.log")
            val lines = tail(log, 120).split('\n')
            val key = lines.filter { l ->
                val s = l.lowercase()
                (s.contains("error") || s.contains("warn") || s.contains("fail") ||
                 s.contains("model") || s.contains("provider")) && !s.contains("model-pricing")
            }.takeLast(3).joinToString(" ↵ ").trim()
            if (key.isNotEmpty()) " | 日志: " + key.take(300) else ""
        } catch (e: Throwable) { "" }

        return "失败 ${ms}ms: " + r.error + " | " + AgentClient.lastChatNote + hint
    }

    // ========== API Key 管理 ==========

    @JavascriptInterface
    fun getApiKeyMasked(): String {
        val k = GatewayLauncher.apiKey()
        return if (k.isBlank()) "" else k.take(6) + "…" + k.takeLast(4)
    }

    @JavascriptInterface
    fun setApiKey(key: String): String {
        val k = key.trim()
        if (k.length < 10) return "key 太短"
        GatewayLauncher.setApiKey(k)
        GatewayLauncher.get(context).rewriteConfig()
        return "已保存，重启网关后生效"
    }

    // ========== 诊断 ==========

    @JavascriptInterface
    fun diag(): String = "src=$lastSource " + diagDetail()

    @JavascriptInterface
    fun netTest(): String = AgentClient.selfTest()

    @JavascriptInterface
    fun crashLog(): String = CrashCatcher.read(context)

    @JavascriptInterface
    fun exportLog(): String = GatewayLauncher.get(context).exportLog()

    @JavascriptInterface
    fun exportCrash(): String = try {
        val txt = "stage: " + CrashCatcher.lastStageText(context) + "\n\n" + CrashCatcher.read(context)
        if (txt.isBlank()) return "没有崩溃记录"
        val f = File(context.getExternalFilesDir(null), "crash-${System.currentTimeMillis()}.txt")
        f.writeText(txt)
        f.absolutePath
    } catch (t: Throwable) { "导出失败: ${t.message}" }

    @JavascriptInterface
    fun lastStage(): String = CrashCatcher.lastStageText(context)

    @JavascriptInterface
    fun memInfo(): String = try {
        val rt = Runtime.getRuntime()
        val sb = StringBuilder()
        sb.append("heap").append(' ')
            .append((rt.totalMemory() - rt.freeMemory()) / 1048576).append("MB/")
            .append(rt.maxMemory() / 1048576).append("MB")
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val mi = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        sb.append(" | 系统可用 ").append(mi.availMem / 1048576).append("MB")
        sb.append(" | 低内存=").append(mi.lowMemory)
        sb.toString()
    } catch (t: Throwable) { "未知" }

    @JavascriptInterface
    fun modelInfo(): String = try {
        JSONObject()
            .put("name", "StepFun API")
            .put("ready", AgentClient.probe())
            .put("model", GatewayLauncher.DEFAULT_MODEL)
            .toString()
    } catch (t: Throwable) { "{}" }

    // ========== 会话存储 ==========

    @JavascriptInterface
    fun saveSession(id: String, json: String): String = try {
        val f = File(sessionsDir, safeName(id) + ".json")
        f.writeText(json)
        "ok"
    } catch (t: Throwable) { "fail" }

    @JavascriptInterface
    fun listSessions(): String = try {
        val files = sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
        val sorted = files.sortedByDescending { it.lastModified() }.take(50)
        val arr = JSONArray()
        sorted.forEach { f -> try { arr.put(JSONObject(f.readText())) } catch (_: Throwable) {} }
        arr.toString()
    } catch (t: Throwable) { "[]" }

    @JavascriptInterface
    fun clearSessions(): String = try {
        sessionsDir.listFiles()?.forEach { it.delete() }
        "ok"
    } catch (t: Throwable) { "fail" }

    // ========== 内部工具 ==========

    private fun diagDetail(): String {
        val sb = StringBuilder()
        sb.append("enabled=").append(AgentClient.enabled)
        sb.append(" probe=").append(if (AgentClient.lastProbeOk()) "OK" else "FAIL")
        if (AgentClient.lastProbeError.isNotBlank()) sb.append(" err=").append(AgentClient.lastProbeError)
        sb.append(" last=").append(AgentClient.lastChatNote.ifBlank { "(未调用)" })
        if (!AgentClient.lastProbeOk()) sb.append(" net=").append(AgentClient.selfTest())
        return sb.toString()
    }

    private fun tail(f: File, n: Int): String = try {
        if (!f.exists()) return "(无日志)"
        f.readLines().takeLast(n).joinToString("\n")
    } catch (e: Throwable) { "(读日志失败: ${e.message})" }

    private fun safeName(s: String): String =
        s.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60).ifEmpty { "s" }
}

package com.xundao.yongwuzhijing

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极简日志：写文件 + Logcat。
 * 路径：files/yongwuzhijing/yyMMdd.log（按日滚动，超 1MB 截断）
 */
object Boot {
    private const val TAG = "YWZJ"
    private const val DIR = "yongwuzhijing"
    private val fmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }
    private val dayFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyMMdd", Locale.US)
    }

    fun todayFile(): String = dayFmt.get()!!.format(Date()) + ".log"

    /**
     * 2026-12-01 加：brain.json 与 openclaw.json 是两套数据。
     * 用户在「脑」里加过提供商、也选过模型，但 openclaw.json 里没写进 models.providers /
     * agents.defaults.model 时，网关会认为"没有模型"，App 发送时又跳回「脑」页。
     * 这里在启动时对齐一次：有 active 且配置缺默认模型 → 补写一次。
     */
    fun ensureBrainApplied(ctx: Context) {
        try {
            val bs = BrainStore.get(ctx)
            if (!bs.hasActive()) return
            val id = bs.activeId()
            val model = bs.activeModel()
            // 2026-12-13 s42：本地模型（mnn-local）是假 provider —— 它不走 HTTP，本地推理走 JNI。
            // 把它写进 openclaw.json 的 models.providers 会让网关判 api 非法、整份配置作废、进程直接退出
            // （实机：Invalid config ... models.providers.mnn-local.api）。所以这条不补。
            if (id == "mnn-local") return
            val cfgFile = File(ctx.filesDir, "openclaw/home/openclaw.json")
            val cfg = try { org.json.JSONObject(cfgFile.readText()) } catch (_: Throwable) { org.json.JSONObject() }
            val primary = cfg.optJSONObject("agents")?.optJSONObject("defaults")
                ?.optJSONObject("model")?.optString("primary", "") ?: ""
            val provOk = cfg.optJSONObject("models")?.optJSONObject("providers")?.has(id) == true
            if (primary == id + "/" + model && provOk) return
            val ok = bs.apply(id, model)
            trace(ctx, "启动自检：补写模型配置 " + id + "/" + model + " → " + ok)
        } catch (t: Throwable) {
            trace(ctx, "启动自检失败: " + t.message)
        }
    }

    /**
     * 2026-12-03：道友点破「构建失败你连原因都不告诉我」。
     * 同一个毛病在 App 里也犯着 —— 进程被杀/崩溃，用户只看到「网关未运行」，一片空白。
     * 现在：未捕获异常落 crash.txt（含栈顶 3 行），下次启动先把它读出来摆到界面上。
     */
    fun recordCrash(ctx: Context, t: Throwable) {
        try {
            val dir = File(ctx.filesDir, DIR).apply { mkdirs() }
            val sw = java.io.StringWriter()
            t.printStackTrace(java.io.PrintWriter(sw))
            val body = Date().toString() + "\n" + sw.toString().take(4000) + "\n----\n"
            File(dir, "crash.txt").appendText(body)
            trace(ctx, "未捕获异常: " + (t.message ?: t.javaClass.simpleName))
        } catch (_: Throwable) {}
    }

    fun lastCrash(ctx: Context): String = try {
        val f = File(File(ctx.filesDir, DIR), "crash.txt")
        if (!f.exists()) "" else f.readText().takeLast(1500)
    } catch (_: Throwable) { "" }

    fun clearCrash(ctx: Context) { try { File(File(ctx.filesDir, DIR), "crash.txt").delete() } catch (_: Throwable) {} }

    @Synchronized
    fun trace(ctx: Context, msg: String) {
        val ts = fmt.get()?.format(Date()) ?: "???"
        val line = "[$ts] $msg"
        Log.i(TAG, line)
        try {
            val dir = File(ctx.filesDir, DIR)
            dir.mkdirs()
            val f = File(dir, todayFile())
            if (f.length() > 1024 * 1024L) f.writeText("")
            f.appendText("$line\n")
        } catch (_: Throwable) { }
    }
}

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

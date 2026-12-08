package com.xundao.yongwuzhijing

import android.content.Context
import java.io.File

/**
 * 未捕获异常捕获 + 阶段标记。
 * 崩溃时写 stacktrace + 当前阶段，界面启动时能读出来给人看，不吞。
 */
object CrashCatcher {
    private const val CRASH_FILE = "crash.log"
    private const val STAGE_FILE = "stage.log"

    @Volatile private var lastStage: String = ""
    @Volatile private var appCtx: Context? = null

    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    fun install(ctx: Context) {
        appCtx = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val handler = Thread.UncaughtExceptionHandler { t, e ->
            try {
                val sb = StringBuilder()
                sb.append("TIME: ").append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())).append('\n')
                sb.append("STAGE: ").append(lastStage).append('\n')
                sb.append("FATAL: ").append(e.javaClass.name).append(": ").append(e.message).append('\n')
                for (ste in e.stackTrace) sb.append("  at ").append(ste.toString()).append('\n')
                var c: Throwable? = e.cause
                var depth = 0
                while (c != null && depth < 4) {
                    sb.append("Caused by: ").append(c.javaClass.name).append(": ").append(c.message).append('\n')
                    for (ste in c.stackTrace.take(12)) sb.append("  at ").append(ste.toString()).append('\n')
                    c = c.cause; depth++
                }
                File(ctx.filesDir, CRASH_FILE).appendText(sb.toString())
                // 2026-12-08：同时镜像到公共 Download，寻道（另一个 App）可读
                Diag.crash(ctx, e)
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    fun stage(text: String) {
        lastStage = text
        try { File(appCtx?.filesDir ?: return, STAGE_FILE).writeText(text) } catch (_: Throwable) {}
    }

    fun stage(text: String, t: Throwable) {
        stage(text + " → " + t.javaClass.simpleName + ": " + (t.message ?: ""))
    }

    fun read(ctx: Context): String = try {
        val f = File(ctx.filesDir, CRASH_FILE)
        if (f.exists()) f.readText().takeLast(12000) else ""
    } catch (_: Throwable) { "" }

    fun clear(ctx: Context) {
        try { File(ctx.filesDir, CRASH_FILE).delete() } catch (_: Throwable) {}
    }
}

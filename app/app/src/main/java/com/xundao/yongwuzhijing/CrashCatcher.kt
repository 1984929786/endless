package com.xundao.yongwuzhijing

import android.content.Context
import java.io.File

/**
 * 未捕获异常捕获 + 阶段标记
 */
object CrashCatcher {
    private const val CRASH_FILE = "crash.log"
    private const val STAGE_FILE = "stage.log"

    @Volatile private var lastStage: String = ""
    @Volatile private var appCtx: Context? = null

    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    fun install(ctx: Context) {
        appCtx = ctx.applicationContext
        val handler = Thread.UncaughtExceptionHandler { _, t ->
            try {
                val sb = StringBuilder()
                sb.append("FATAL: ").append(t.javaClass.simpleName).append(": ").append(t.message).append('\n')
                for (ste in t.stackTrace) {
                    sb.append("  at ").append(ste.toString()).append('\n')
                }
                File(ctx.filesDir, CRASH_FILE).appendText(sb.toString())
            } catch (_: Throwable) {}
            Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(Thread.currentThread(), t)
        }
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    fun stage(text: String) {
        lastStage = text
        try {
            File(appCtx?.filesDir ?: return, STAGE_FILE).writeText(text)
        } catch (_: Throwable) {}
    }

    fun lastStageText(ctx: Context): String = lastStage

    fun read(ctx: Context): String = try {
        File(ctx.filesDir, CRASH_FILE).readText()
    } catch (_: Throwable) { "" }
}

package com.xundao.yongwuzhijing

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 闪退取证（2026-12-08，纯 Java，不依赖 NDK）。
 *
 * 起因：道友反馈「太极球 → 虚拟人物实时通话」转换时整个 App 从桌面消失（进程被杀），
 * 但 CrashCatcher 写的是 filesDir，寻道（com.xundao.openclaw，另一个 App）读不到，
 * 且它只接 Java 未捕获异常、接不到 native/OOM。
 *
 * 做法：把「阶段心跳 + 内存快照 + 崩溃栈」全部镜像一份到 **公共 Download/ywzj-diag.log**，
 * 寻道可直接读。每条都记时间 + 当前 RSS/VmSize + 系统 MemAvailable，
 * 闪退前最后一条就是现场（能判是不是内存爆到接近上限被 LMK 杀）。
 */
object Diag {
    private const val NAME = "ywzj-diag.log"
    // 2026-12-21 s65：SimpleDateFormat 非线程安全，主线程/mem-guard/崩溃处理器会并发调 → 时间戳串位或抛异常。
    private val fmt = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US) }

    /**
     * 日志路径（2026-12-08 改）：**直接追加到网关日志 gateway.log**。
     * 原因：App targetSdk=34 无存储权限，Download 写不了；而「设置 → 日志」弹窗读的就是
     * 这份 gateway.log（InternalDiag / Tail）。diag 与 node 日志时间戳交错写在一起，
     * 道友点开「日志」就能一眼看到语音启动到哪一步、内存多少、卡在哪句——不用再取文件。
     */
    private fun logFile(ctx: Context): File = try {
        GatewayLauncher.get(ctx).logFile()
    } catch (_: Throwable) {
        File(ctx.filesDir, NAME)
    }

    /** 一行内存快照。 */
    fun memSnap(): String = try {
        val sb = StringBuilder()
        File("/proc/self/status").forEachLine { ln ->
            if (ln.startsWith("VmRSS") || ln.startsWith("VmSize") || ln.startsWith("VmSwap")) {
                sb.append(ln.trim()).append(' ')
            }
        }
        File("/proc/meminfo").forEachLine { ln ->
            if (ln.startsWith("MemAvailable")) sb.append(ln.trim())
        }
        sb.toString()
    } catch (_: Throwable) { "mem?" }

    /** 记录一个阶段点（时间 + 文案 + 内存）。 */
    fun step(ctx: Context, text: String) {
        try {
            val sb = StringBuilder()
            sb.append(fmt.get().format(Date())).append(' ')
            sb.append(text).append(" | ").append(memSnap()).append('\n')
            logFile(ctx).appendText(sb.toString())
            Boot.trace(ctx, "[diag] " + text)
        } catch (_: Throwable) {}
    }

    /** 镜像 Java 未捕获异常栈到 Download。 */
    fun crash(ctx: Context, e: Throwable) {
        try {
            val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
            val sb = StringBuilder()
            sb.append("\n=== JAVA CRASH ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                .append(" ===\n")
            sb.append(memSnap()).append('\n')
            sb.append(sw.toString()).append('\n')
            logFile(ctx).appendText(sb.toString())
        } catch (_: Throwable) {}
    }
}

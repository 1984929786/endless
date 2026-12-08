package com.xundao.yongwuzhijing

import android.content.Context
import android.os.Environment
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
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** 公共 Download 路径；不可写则退回 filesDir。 */
    private fun logFile(ctx: Context): File = try {
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val f = File(dl, NAME)
        if (!dl.exists()) dl.mkdirs()
        val target = if (f.exists() || f.createNewFile()) f else File(ctx.filesDir, NAME)
        // 2026-12-08：文件默认 0600，寻道(另一 App)读不了。改成世界可读，取证通道才通。
        try {
            target.setReadable(true, false)   // chmod a+r
            target.setWritable(true, false)
        } catch (_: Throwable) {}
        target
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
            sb.append(fmt.format(Date())).append(' ')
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

package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ================= ProjectKit：开发沙箱 =================
 *
 * 起因（道友 2026-12-03）："权限可以放开点，要不然开发编程无法展开。"
 * 于是给 App 一个真正的项目目录：files/projects/
 * 模型可以在这里建文件、改代码、自检语法 —— 这就是"能开发"的最小闭环。
 *
 * 安全边界（写在代码里，不靠记性）：
 *   1. 所有路径都先归一化，必须落在项目根目录之内；出现 ".." 或绝对路径一律拒绝。
 *   2. 删除 = 改名为 .del-时间戳（可恢复），不做物理删除。
 *   3. 只处理文本文件；大小上限 2MB，防止一次写爆内存。
 *   4. 不执行任何 shell / 不加载用户代码。要真编译，走 GitHub CI。
 */
object ProjectKit {

    const val MAX_BYTES = 2 * 1024 * 1024

    fun root(ctx: Context): File = File(ctx.filesDir, "projects").apply { mkdirs() }

    /** 归一化并校验路径，越界返回 null */
    private fun safe(root: File, rel: String): File? {
        val r = rel.trim().replace('\\', '/').trimStart('/')
        if (r.isEmpty()) return null
        if (r.contains("..")) return null
        val f = File(root, r)
        val rootPath = root.canonicalFile.path + File.separator
        val fp = try { f.canonicalFile.path } catch (e: Throwable) { return null }
        if (!fp.startsWith(rootPath) && fp != root.canonicalFile.path) return null
        return f
    }

    fun list(root: File, dir: String): String {
        val d = if (dir.isBlank()) root else safe(root, dir) ?: return "目录不合法"
        if (!d.exists()) return "目录不存在：" + d.name
        val sb = StringBuilder()
        fun walk(f: File, depth: Int) {
            if (depth > 3) return
            val kids = f.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name })) ?: return
            for (k in kids) {
                if (k.name.startsWith(".del-")) continue
                sb.append("  ".repeat(depth)).append(if (k.isDirectory) "[D] " else "    ")
                    .append(k.name).append(if (k.isFile) " (" + k.length() + "B)" else "").append('\n')
                if (k.isDirectory) walk(k, depth + 1)
                if (sb.length > 6000) return
            }
        }
        walk(d, 0)
        return if (sb.isEmpty()) "（空目录）" else sb.toString().trimEnd()
    }

    fun read(root: File, path: String): String {
        val f = safe(root, path) ?: return "路径不合法：" + path
        if (!f.exists()) return "文件不存在：" + path
        if (f.length() > MAX_BYTES) return "文件太大（" + (f.length() / 1024) + "KB），不读"
        return try { f.readText() } catch (t: Throwable) { "读取失败：" + t.message }
    }

    fun write(root: File, path: String, content: String): String {
        val f = safe(root, path) ?: return "路径不合法：" + path
        if (content.toByteArray().size > MAX_BYTES) return "内容太大，超过 2MB"
        return try {
            f.parentFile?.mkdirs()
            f.writeText(content)
            // 写完立刻读回校验 —— 防止"写了但没写进去"的假绿
            val back = if (f.length() <= MAX_BYTES) f.readText() else ""
            if (back.length != content.length) "写入后校验不一致（期望 " + content.length + " 字节，实际 " + back.length + "）"
            else "已写入 " + path + "（" + f.length() + "B）"
        } catch (t: Throwable) { "写入失败：" + t.message }
    }

    /** 精确文本替换一处。find 必须唯一，否则要求提供更多上下文（避免误伤） */
    fun patch(root: File, path: String, find: String, replace: String): String {
        val f = safe(root, path) ?: return "路径不合法：" + path
        if (!f.exists()) return "文件不存在：" + path
        if (find.isEmpty()) return "find 不能为空"
        val src = try { f.readText() } catch (t: Throwable) { return "读取失败：" + t.message }
        val first = src.indexOf(find)
        if (first < 0) return "没找到要替换的文本，请先 file_read 看清原文"
        if (src.indexOf(find, first + 1) >= 0) return "要替换的文本出现了不止一次，请给更长的上下文确保唯一"
        val out = src.substring(0, first) + replace + src.substring(first + find.length)
        return write(root, path, out)
    }

    fun delete(root: File, path: String): String {
        val f = safe(root, path) ?: return "路径不合法：" + path
        if (!f.exists()) return "文件不存在：" + path
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        val dst = File(f.parentFile, f.name + ".del-" + ts)
        return if (f.renameTo(dst)) "已移到回收名：" + dst.name + "（可恢复）" else "删除失败"
    }

    /**
     * 语法自检：JS 用 node（App 自带运行时）做 --check 等价物；JSON 直接解析。
     * 返回"通过"或具体错误行 —— 模型据此自己修。
     */
    fun check(ctx: Context, root: File, path: String): String {
        val f = safe(root, path) ?: return "路径不合法：" + path
        if (!f.exists()) return "文件不存在：" + path
        val txt = try { f.readText() } catch (t: Throwable) { return "读取失败：" + t.message }
        return when {
            path.endsWith(".json") -> try { JSONObject(txt); "JSON 合法" } catch (t: Throwable) {
                try { JSONArray(txt); "JSON 合法" } catch (t2: Throwable) { "JSON 错误：" + (t.message ?: "") }
            }
            path.endsWith(".js") -> checkJs(ctx, f)
            else -> "这个类型没有自检器（目前支持 .js / .json）"
        }
    }

    private fun checkJs(ctx: Context, f: File): String {
        return try {
            val rt = GatewayLauncher.get(ctx).nodeExe()
            if (rt.isBlank()) return "找不到内置 node，无法自检"
            val p = ProcessBuilder(rt, "--check", f.absolutePath)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            if (p.exitValue() == 0) "JS 语法通过" else "JS 语法错误：\n" + out.take(1500)
        } catch (t: Throwable) { "自检执行失败：" + t.message }
    }
}

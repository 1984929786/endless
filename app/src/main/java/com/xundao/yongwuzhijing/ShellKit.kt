package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ================= ShellKit：有人按了同意才跑的 shell =================
 *
 * 道友 2026-12-03 原话："shell 这个可以放，但执行时得经过我的同意，执行时问我，
 * 我批准就可以执行。"
 *
 * 所以设计成**两道门，缺一不可**：
 *   1. 模型发起 → 只生成一张"待批执行单"（pending.json），自己不跑。
 *   2. 用户点同意 → UI 调 shell.approve，这时才真正启动进程。
 *
 * 硬规矩（写在代码里，不靠记性）：
 *   - 没有审批 ID 一律拒绝；审批单一次性，用过即失效。
 *   - 审批单 5 分钟过期，防止"昨天那张"被偷偷执行。
 *   - 审批单里存的是**原封不动的命令**，执行的就是用户屏幕上看到的那条，不允许等价改写。
 *   - 权限声明留在 UI：面板要显示完整命令 + 超时时间，用户点之前看得一清二楚。
 *   - 超时（默认 60 秒，最多 300 秒）强制 kill，不许留孤儿进程。
 */
object ShellKit {

    private fun file(ctx: Context) = File(ctx.filesDir, "shell").apply { mkdirs() }.let { File(it, "pending.json") }
    private const val TTL_MS = 5 * 60 * 1000L

    /** 2026-12-03：如果 load/save 抛异常，"过期的登记"会越积越多。这里兜一层。 */
    private fun pruneOld(ctx: Context) {
        try {
            val f = file(ctx)
            if (f.exists() && f.length() > 200_000) f.delete()
        } catch (_: Throwable) {}
    }

    private fun load(ctx: Context): JSONObject = try {
        pruneOld(ctx)
        val f = file(ctx)
        if (f.exists()) JSONObject(f.readText()) else JSONObject()
    } catch (t: Throwable) { JSONObject() }

    private fun save(ctx: Context, o: JSONObject) {
        try { file(ctx).writeText(o.toString()) } catch (_: Throwable) {}
    }

    /** 模型/工具发起：只登记，不执行。返回审批单 */
    fun request(ctx: Context, cmd: String, why: String, cwd: String = ""): JSONObject {
        val now = System.currentTimeMillis()
        val o = load(ctx)
        // 先清掉过期的，避免列表越积越长
        val ids = o.keys().asSequence().toList()
        for (k in ids) {
            val it = o.optJSONObject(k) ?: continue
            if (now - it.optLong("at") > TTL_MS) o.remove(k)
        }
        val id = "sh" + now.toString(36) + (100..999).random()
        o.put(id, JSONObject()
            .put("id", id)
            .put("cmd", cmd)
            .put("why", why)
            .put("cwd", cwd)
            .put("at", now)
            .put("state", "pending"))
        save(ctx, o)
        return o.getJSONObject(id)
    }

    fun list(ctx: Context): JSONArray {
        val now = System.currentTimeMillis()
        val o = load(ctx)
        val arr = JSONArray()
        for (k in o.keys().asSequence().toList()) {
            val it = o.optJSONObject(k) ?: continue
            if (now - it.optLong("at") > TTL_MS) { o.remove(k); continue }
            arr.put(it)
        }
        save(ctx, o)
        return arr
    }

    /** 用户点了同意 —— 到这里才真的执行 */
    fun approve(ctx: Context, id: String, timeoutSec: Int): JSONObject {
        val o = load(ctx)
        val it = o.optJSONObject(id) ?: return JSONObject().put("ok", false).put("err", "找不到这条待批命令（可能已过期）")
        if (it.optString("state") != "pending") return JSONObject().put("ok", false).put("err", "这条已经处理过了，不能重放")
        if (System.currentTimeMillis() - it.optLong("at") > TTL_MS) {
            o.remove(id); save(ctx, o)
            return JSONObject().put("ok", false).put("err", "命令已过期（超过 5 分钟）")
        }
        val cmd = it.optString("cmd")
        // 一次性：先标记再执行，即使执行崩了也不能重放
        it.put("state", "running"); o.put(id, it); save(ctx, o)
        val out = exec(ctx, cmd, it.optString("cwd"), timeoutSec)
        it.put("state", if (out.optBoolean("ok")) "done" else "failed")
            .put("out", out.optString("out").take(4000))
            .put("code", out.optInt("code", -1))
        o.put(id, it); save(ctx, o)
        return out
    }

    fun deny(ctx: Context, id: String): JSONObject {
        val o = load(ctx)
        val it = o.optJSONObject(id) ?: return JSONObject().put("ok", false).put("err", "找不到")
        it.put("state", "denied"); o.put(id, it); save(ctx, o)
        return JSONObject().put("ok", true)
    }

    private fun pidOf(p: Process): Long = try {
        val m = Process::class.java.getMethod("pid")
        (m.invoke(p) as Int).toLong()
    } catch (t: Throwable) {
        try {
            val f = Process::class.java.getDeclaredField("pid"); f.isAccessible = true
            (f.get(p) as Int).toLong()
        } catch (_: Throwable) { -1L }
    }

    /** 从 /proc 找子孙进程，先杀子孙再杀自己（子进程可能拿着 stdout 管道不放）。 */
    private fun killTree(pid: Long) {
        try {
            val kids = ArrayList<Long>()
            File("/proc").listFiles()?.forEach { d ->
                val id = d.name.toLongOrNull() ?: return@forEach
                val stat = try { File(d, "stat").readText() } catch (_: Throwable) { "" }
                val rp = stat.lastIndexOf(')')
                if (rp > 0) {
                    val parts = stat.substring(rp + 2).split(' ')
                    if (parts.getOrNull(1)?.toLongOrNull() == pid) kids.add(id)
                }
            }
            for (k in kids) killTree(k)
        } catch (_: Throwable) {}
        try { Runtime.getRuntime().exec(arrayOf("kill", "-9", pid.toString())).waitFor() } catch (_: Throwable) {}
    }

    /**
     * 真正执行。用 sh -c 是为了支持管道/重定向；
     * Android 上应用进程里 spawn 自定义路径会 EACCES，但 /system/bin/sh 可以（F9 的老结论）。
     */
    private fun exec(ctx: Context, cmd: String, cwd: String, timeoutSec: Int): JSONObject {
        val to = timeoutSec.coerceIn(1, 300)
        return try {
            val pb = ProcessBuilder("/system/bin/sh", "-c", cmd)
            val dir = if (cwd.isBlank()) ProjectKit.root(ctx) else File(cwd)
            if (dir.exists() && dir.isDirectory) pb.directory(dir)
            pb.environment()["HOME"] = ctx.filesDir.absolutePath
            pb.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
            pb.redirectErrorStream(true)
            val p = pb.start()
            val sb = StringBuilder()
            val pid = pidOf(p)
            // 超时看门狗：超了就杀，绝不留孤儿
            // 2026-12-21 s65：只 destroyForcibly(sh) 杀不掉管道里的子进程→读线程永远等不到 EOF。
            // 改为递归杀整个子孙进程树。
            val killer = Thread {
                try { Thread.sleep(to * 1000L); if (pid > 0) killTree(pid) else p.destroyForcibly() } catch (_: Throwable) {}
            }
            killer.isDaemon = true
            killer.start()
            p.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val buf = CharArray(2048)
                while (true) {
                    val n = r.read(buf)
                    if (n <= 0) break
                    if (sb.length < 200000) sb.append(buf, 0, n)
                }
            }
            val code = p.waitFor()
            try { killer.interrupt() } catch (_: Throwable) {}
            JSONObject().put("ok", code == 0).put("code", code)
                .put("out", sb.toString()).put("timeoutSec", to)
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("err", "执行失败：" + (t.message ?: t.javaClass.simpleName))
        }
    }
}

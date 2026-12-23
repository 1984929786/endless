package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 2026-12-23 S111：本地模型（0.8B）不会操控手机 —— 实测没调工具/乱说「已发送」/调了两次 phone_type 就开始胡说。
 * 与其继续指望 0.8B 学会多步 UI 自动化，不如学 Freefall：能确定性做完的常见任务，**本地脚本直接做**，
 * 不进模型。先支持最常用的：「打开XX给YY发送信息：ZZ」（QQ/微信等聊天 App 通用）。
 * 全程用无障碍树按文字找控件：搜索框 → 输入联系人 → 点联系人 → 输入消息 → 点发送。
 */
object PhoneTask {
    data class MsgTask(val app: String, val who: String, val msg: String)

    private val RE_APP = Regex("^(?:打开|启动|开)\\s*([A-Za-z0-9\\u4e00-\\u9fa5_.]+?)\\s*给\\s*([^：:，,]{1,20}?)\\s*(?:发送|发)\\s*(?:信息|消息|短信)?\\s*[：:，,]?\\s*(.+)$")
    private val RE_NOAPP = Regex("^给\\s*([^：:，,]{1,20}?)\\s*(?:发送|发)\\s*(?:信息|消息|短信)?\\s*[：:，,]?\\s*(.+)$")

    fun match(text: String): MsgTask? {
        val t = text.trim().replace(Regex("^[请帮我]+\\s*"), "")
        RE_APP.matchEntire(t)?.let { m ->
            val msg = m.groupValues[3].trim().trim('“', '”', '"', '\'')
            if (msg.isNotEmpty()) return MsgTask(InstantKit.cleanAppName(m.groupValues[1]), m.groupValues[2].trim(), msg)
        }
        RE_NOAPP.matchEntire(t)?.let { m ->
            val msg = m.groupValues[2].trim().trim('“', '”', '"', '\'')
            if (msg.isNotEmpty()) return MsgTask("", m.groupValues[1].trim(), msg)
        }
        return null
    }

    private fun label(o: JSONObject): String = (o.optString("text") + " " + o.optString("desc")).trim()

    private fun cx(o: JSONObject): Int {
        val b = o.optJSONArray("bounds") ?: return 0
        if (b.length() != 4) return 0
        return (b.optInt(0) + b.optInt(2)) / 2
    }

    private fun cy(o: JSONObject): Int {
        val b = o.optJSONArray("bounds") ?: return 0
        if (b.length() != 4) return 0
        return (b.optInt(1) + b.optInt(3)) / 2
    }

    private fun screenH(ctx: Context): Int = try { ctx.resources.displayMetrics.heightPixels } catch (_: Throwable) { 2000 }

    private fun tree(s: HandService): JSONArray = try { s.tree() } catch (_: Throwable) { JSONArray() }

    private fun waitNode(s: HandService, timeoutMs: Long, cancelled: () -> Boolean, pred: (JSONObject) -> Boolean): JSONObject? {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cancelled()) return null
            val arr = tree(s)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (pred(o)) return o
            }
            Thread.sleep(280)
        }
        return null
    }

    /**
     * 执行「打开XX给YY发送信息：ZZ」。阻塞执行（调用方在后台线程）。
     * @param step 每步进度回调（可为空）
     * @param cancelled 取消检查（插话/停止）
     */
    fun run(ctx: Context, task: MsgTask, cancelled: () -> Boolean = { false }, step: (String) -> Unit = {}): String {
        val s = HandService.instance ?: return "手机控制没开：到 设置→无障碍→已下载的服务 打开「永无止境」"
        try {
            if (task.app.isNotBlank()) {
                val r = InstantKit.openApp(ctx, task.app)
                if (r == null) return "没找到应用：${task.app}"
                step("已打开 ${task.app}")
                Thread.sleep(1300)
            }
            if (cancelled()) return "已停止"

            // 1) 搜索入口：屏幕上带「搜索」字样的节点（有的在顶部，有的叫 搜索框）
            val search = waitNode(s, 1800, cancelled) { o ->
                val l = label(o)
                l.contains("搜索") && !o.optBoolean("editable")
            }
            if (search != null) {
                val x = cx(search); val y = cy(search)
                if (x > 0 && y > 0) { HandKit.tap(ctx, x.toDouble(), y.toDouble()); step("点搜索框"); Thread.sleep(700) }
            }
            if (cancelled()) return "已停止"

            // 2) 搜索框（可输入）→ 输入联系人
            val ed = waitNode(s, 2600, cancelled) { o -> o.optBoolean("editable") }
            if (ed == null) return "卡住：屏幕上找不到可输入的搜索框"
            HandKit.tap(ctx, cx(ed).toDouble(), cy(ed).toDouble())
            Thread.sleep(280)
            HandKit.type(ctx, task.who)
            step("输入联系人 ${task.who}")
            Thread.sleep(1000)
            if (cancelled()) return "已停止"

            // 3) 搜索结果：非输入框、文字含联系人名的节点（优先精确匹配）
            var res: JSONObject? = null
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 3200 && res == null) {
                if (cancelled()) return "已停止"
                val arr = tree(s)
                var exact: JSONObject? = null
                var partial: JSONObject? = null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optBoolean("editable")) continue
                    val l = label(o)
                    if (l.isBlank()) continue
                    if (l == task.who) { exact = o; break }
                    if (l.contains(task.who)) partial = o
                }
                res = exact ?: partial
                if (res == null) Thread.sleep(300)
            }
            if (res == null) return "卡住：搜索结果里没找到「${task.who}」"
            HandKit.tap(ctx, cx(res!!).toDouble(), cy(res!!).toDouble())
            step("点联系人 ${task.who}")
            Thread.sleep(1300)
            if (cancelled()) return "已停止"

            // 4) 聊天页输入框：可输入且在下半屏（取最靠下那个，避开可能的搜索框）
            var input: JSONObject? = null
            val h = screenH(ctx)
            val t1 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t1 < 3200 && input == null) {
                if (cancelled()) return "已停止"
                val arr = tree(s)
                var best: JSONObject? = null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (!o.optBoolean("editable")) continue
                    if (cy(o) < h / 2) continue
                    if (best == null || cy(o) > cy(best!!)) best = o
                }
                input = best
                if (input == null) Thread.sleep(300)
            }
            if (input == null) return "卡住：进聊天页后找不到输入框"
            HandKit.tap(ctx, cx(input!!).toDouble(), cy(input!!).toDouble())
            Thread.sleep(280)
            HandKit.type(ctx, task.msg)
            step("输入消息")
            Thread.sleep(600)
            if (cancelled()) return "已停止"

            // 5) 发送按钮：文字/描述为「发送」的节点
            var send: JSONObject? = null
            val t2 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t2 < 2200 && send == null) {
                if (cancelled()) return "已停止"
                val arr = tree(s)
                var exact: JSONObject? = null
                var partial: JSONObject? = null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optBoolean("editable")) continue
                    val l = label(o)
                    if (l == "发送") { exact = o; break }
                    if (l.contains("发送") && partial == null) partial = o
                }
                send = exact ?: partial
                if (send == null) Thread.sleep(280)
            }
            if (send == null) return "卡住：找不到「发送」按钮"
            HandKit.tap(ctx, cx(send!!).toDouble(), cy(send!!).toDouble())
            step("点发送")
            Thread.sleep(500)
            return "已发送给 ${task.who}：${task.msg}"
        } catch (t: Throwable) {
            return "操作失败：" + (t.message ?: t.javaClass.simpleName)
        }
    }
}

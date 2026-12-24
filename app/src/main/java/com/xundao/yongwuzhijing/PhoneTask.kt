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

    // 2026-12-24 S128：语音 ASR 会带逗号/顿号（「打开QQ，给春浪发消息，超级想你」），
    // 旧正则要求 App 名后紧接着「给」→ 语音输入全部匹配不上，掉进网关/模型瞎答。
    // 现在松散处分隔标点，并把口语里的「说/讲/内容是」从消息正文剥掉。
    private val RE_APP = Regex("^(?:打开|启动|开)\\s*([A-Za-z0-9\\u4e00-\\u9fa5_.]+?)\\s*[，,、]?\\s*给\\s*([^：:，,]{1,20}?)\\s*[，,、]?\\s*(?:发送|发)\\s*(?:信息|消息|短信)?\\s*(?:说|讲|内容是|内容为)?\\s*[：:，,]?\\s*(.+)$")
    private val RE_NOAPP = Regex("^给\\s*([^：:，,]{1,20}?)\\s*[，,、]?\\s*(?:发送|发)\\s*(?:信息|消息|短信)?\\s*(?:说|讲|内容是|内容为)?\\s*[：:，,]?\\s*(.+)$")
    private val RE_INAPP = Regex("^(?:在|用)\\s*([A-Za-z0-9\\u4e00-\\u9fa5_.]+?)\\s*(?:上|里|里面)?\\s*[，,、]?\\s*给\\s*([^：:，,]{1,20}?)\\s*[，,、]?\\s*(?:发送|发)\\s*(?:信息|消息|短信)?\\s*(?:说|讲|内容是|内容为)?\\s*[：:，,]?\\s*(.+)$")

    fun match(text: String): MsgTask? {
        val t = text.trim().replace(Regex("^[请帮我]+\\s*"), "")
        for (re in listOf(RE_APP, RE_INAPP)) re.matchEntire(t)?.let { m ->
            val msg = cleanMsg(m.groupValues[3])
            if (msg.isNotEmpty()) return MsgTask(InstantKit.cleanAppName(m.groupValues[1]), m.groupValues[2].trim(), msg)
        }
        RE_NOAPP.matchEntire(t)?.let { m ->
            val msg = cleanMsg(m.groupValues[2])
            if (msg.isNotEmpty()) return MsgTask("", m.groupValues[1].trim(), msg)
        }
        return null
    }

    /** 2026-12-24 S130：「发信息问他在干嘛」→ 消息正文「在干嘛」。 */
    private fun cleanMsg(raw: String): String {
        var s = raw.trim().trim('“', '”', '"', '\'', '。', '！', '!', '？', '?', '.')
        val c = s.replace(Regex("^(?:问问?|告诉)(?:他|她|ta|对方|TA|我)(?:说)?\\s*[：:，,]?\\s*"), "")
            .replace(Regex("^(?:跟|对)(?:他|她|ta|对方|TA|我)(?:说)\\s*[：:，,]?\\s*"), "")
            .trim()
        if (c.isNotEmpty()) s = c
        return s.trim('“', '”', '"', '\'', '。', '！', '!', '？', '?', '.').trim()
    }

    private fun label(o: JSONObject): String = (o.optString("text") + " " + o.optString("desc") + " " + o.optString("st")).trim()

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
        val h = screenH(ctx)
        val who = ContactMatch.resolve(ctx, task.who)
        try {
            if (task.app.isNotBlank()) {
                val r = InstantKit.openApp(ctx, task.app)
                if (r == null) return "没找到应用：${task.app}"
                step("已打开 ${task.app}")
                Thread.sleep(1300)
            }
            if (cancelled()) return "已停止"

            // 0) 2026-12-23 S116（实机：QQ 原本停在和「星语」的聊天页，它直接在对话框里打字发出去了）：
            //    App 只是恢复现场，不一定在主页。先看是不是聊天页（下半屏有输入框）→ 按返回直到看到主页的「搜索」入口。
            var mainOk = false
            var backTries = 0
            while (backTries < 4) {
                if (cancelled()) return "已停止"
                val arr = tree(s)
                var hasChatInput = false
                var hasSearchEntry = false
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val l = (o.optString("text") + " " + o.optString("desc")).trim()
                    val rid = o.optString("id").lowercase()
                    if (o.optBoolean("editable") && cy(o) > h / 2) hasChatInput = true
                    if (!o.optBoolean("editable") && (l.contains("搜索") || rid.contains("search"))) hasSearchEntry = true
                }
                if (!hasChatInput && hasSearchEntry) { mainOk = true; break }
                HandKit.key(ctx, "back")
                step("先回主页")
                backTries++
                Thread.sleep(850)
            }
            if (!mainOk) return "卡住：QQ 打开后不在主页（停在其它页面，退不回去）"
            if (cancelled()) return "已停止"

            // 1) 搜索入口：屏幕上带「搜索」字样的节点（有的在顶部，有的叫 搜索框）
            val search = waitNode(s, 1800, cancelled) { o ->
                val l = (o.optString("text") + " " + o.optString("desc")).trim()
                val rid = o.optString("id").lowercase()
                (l.contains("搜索") || rid.contains("search")) && !o.optBoolean("editable")
            }
            if (search != null) {
                val x = cx(search); val y = cy(search)
                if (x > 0 && y > 0) { HandKit.tap(ctx, x.toDouble(), y.toDouble()); Thread.sleep(700) }
            }
            if (cancelled()) return "已停止"

            // 2) 搜索框（可输入，必须在页面上半部——不能把聊天页底部的输入框当搜索框）
            val ed = waitNode(s, 2600, cancelled) { o -> o.optBoolean("editable") && cy(o) < h / 2 }
            if (ed == null) return "卡住：找不到顶部搜索输入框（可能没进搜索页）"
            step("进搜索页")
            // 2026-12-23 S126：搜索框也走节点级 typeAt（S123 漏了这里，S125 实机就挂在这）：
            // 不用先点它（点了也可能不聚焦），直接按坐标找到这个可输入节点 ACTION_SET_TEXT。
            val sex = cx(ed)
            val sey = cy(ed)
            var whoRes = HandKit.typeAt(ctx, sex.toDouble(), sey.toDouble(), who)
            if (!whoRes.startsWith("已写入")) {
                for (dy in listOf(0, -25, 25)) {
                    HandKit.tap(ctx, sex.toDouble(), (sey + dy).toDouble())
                    Thread.sleep(400)
                    var focused = false
                    val tf = System.currentTimeMillis()
                    while (System.currentTimeMillis() - tf < 800 && !focused) {
                        focused = try { HandService.instance?.hasInputFocus() == true } catch (_: Throwable) { false }
                        if (!focused) Thread.sleep(150)
                    }
                    whoRes = HandKit.type(ctx, who)
                    if (whoRes.startsWith("已写入")) break
                }
            }
            if (!whoRes.startsWith("已写入")) return "卡住：输入联系人失败（$whoRes）"
            var whoTyped = false
            val t0w = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0w < 1500 && !whoTyped) {
                val arrW = tree(s)
                for (i in 0 until arrW.length()) {
                    val o = arrW.optJSONObject(i) ?: continue
                    if (o.optBoolean("editable") && label(o).contains(who)) { whoTyped = true; break }
                }
                if (!whoTyped) Thread.sleep(200)
            }
            if (!whoTyped) return "卡住：搜索框里没看到「${who}」"
            step("输入联系人 ${who}")
            Thread.sleep(600)
            if (cancelled()) return "已停止"

            // 3) 搜索结果：非输入框、文字含联系人名的节点。
            // 2026-12-23 S114（实机截图：搜索页停着没进去）：QQ 搜索页里「搜索综合结果」下的联想词
            // 「春浪」label 正好精确等于人名 → 以前按 exact 优先反而点了联想词，只在原地重搜。
            // 现在打分：带「联系人」+6、可点 +2、搜索词 -5；先等联系人行出现（最多 3.2s），
            // 点完没进聊天页就换下一个候选（最多 3 次）。
            fun keyOf(o: JSONObject): String {
                val b = o.optJSONArray("bounds")
                return if (b == null) cx(o).toString() + "," + cy(o) else
                    b.optInt(0).toString() + "," + b.optInt(1).toString() + "," + b.optInt(2).toString() + "," + b.optInt(3).toString()
            }
            fun contactScore(o: JSONObject): Int {
                if (o.optBoolean("editable")) return -1
                val l = label(o)
                if (l.isBlank() || !l.contains(who)) return -1
                val tx = o.optString("text").trim()
                var s = 1
                if (tx == who) s += 2
                if (l.contains("联系人")) s += 6
                if (o.optBoolean("clickable")) s += 2
                if (l.contains("搜索")) s -= 5
                val b = o.optJSONArray("bounds")
                if (b != null && b.length() == 4) {
                    val hh = b.optInt(3) - b.optInt(1)
                    if (hh > 480) s -= 3
                }
                return s
            }
            fun candidates(): List<JSONObject> {
                val arr = tree(s)
                val list = ArrayList<JSONObject>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (contactScore(o) >= 0) list.add(o)
                }
                list.sortByDescending { contactScore(it) }
                return list
            }
            var cands: List<JSONObject> = emptyList()
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 3200) {
                if (cancelled()) return "已停止"
                cands = candidates()
                if (cands.isNotEmpty() && contactScore(cands[0]) >= 8) break
                Thread.sleep(300)
            }
            if (cands.isEmpty()) return "卡住：搜索结果里没找到「${who}」"

            // 4) 点候选，直到进聊天页（下半屏出现可输入框）；进去后取最靠下的那个
            val tried = HashSet<String>()
            var input: JSONObject? = null
            var tries = 0
            while (tries < 3 && input == null) {
                if (cancelled()) return "已停止"
                val list = candidates().filter { !tried.contains(keyOf(it)) }
                if (list.isEmpty()) break
                val c = list[0]
                tried.add(keyOf(c))
                tries++
                HandKit.tap(ctx, cx(c).toDouble(), cy(c).toDouble())
                val t1 = System.currentTimeMillis()
                while (System.currentTimeMillis() - t1 < 3500 && input == null) {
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
            }
            if (input == null) return "卡住：点了「${who}」但没进到聊天页（找不到输入框）"
            // 4b) 2026-12-23 S116：发之前先认顶栏标题，不是这个人就绝不输入/发送
            var title = ""
            var titleOk = false
            val arrT = tree(s)
            for (i in 0 until arrT.length()) {
                val o = arrT.optJSONObject(i) ?: continue
                if (cy(o) > h * 18 / 100) continue
                val tx = o.optString("text").trim()
                if (tx.isNotBlank()) {
                    if (title.isBlank()) title = tx.take(20)
                    if (tx == who || tx.contains(who)) { titleOk = true; break }
                }
            }
            if (!titleOk) return "卡住：进的不是和「${who}」的聊天页（顶栏是「$title」），没敢发"
            step("进入和 ${who} 的聊天")
            val ix = cx(input!!)
            val iy = cy(input!!)
            // 2026-12-23 S123（实机：点了输入框但没焦点，报「没有焦点输入框」）：
            // 先不靠焦点，按坐标找到可输入节点直接 ACTION_SET_TEXT；不行再点几处 + 等焦点再写。
            var typeRes = HandKit.typeAt(ctx, ix.toDouble(), iy.toDouble(), task.msg)
            if (!typeRes.startsWith("已写入")) {
                for (dy in listOf(0, -25, 25)) {
                    HandKit.tap(ctx, ix.toDouble(), (iy + dy).toDouble())
                    Thread.sleep(450)
                    var focused = false
                    val tf = System.currentTimeMillis()
                    while (System.currentTimeMillis() - tf < 900 && !focused) {
                        focused = try { HandService.instance?.hasInputFocus() == true } catch (_: Throwable) { false }
                        if (!focused) Thread.sleep(150)
                    }
                    typeRes = HandKit.type(ctx, task.msg)
                    if (typeRes.startsWith("已写入")) break
                }
            }
            if (!typeRes.startsWith("已写入")) return "卡住：输入消息失败（$typeRes）"
            step("输入消息")
            Thread.sleep(600)
            // 确认输入框里真的有这段文字（ACTION_SET_TEXT 可能静默无效）
            var hasText = false
            val t0v = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0v < 1600 && !hasText) {
                if (cancelled()) return "已停止"
                val arrV = tree(s)
                for (i in 0 until arrV.length()) {
                    val o = arrV.optJSONObject(i) ?: continue
                    if (o.optBoolean("editable") && label(o).contains(task.msg)) { hasText = true; break }
                }
                if (!hasText) Thread.sleep(200)
            }
            if (!hasText) return "卡住：输入框里没看到「${task.msg}」，没按发送"
            if (cancelled()) return "已停止"

            // 5) 发送按钮：文字/描述为「发送」，必须在输入框附近偏右
            // 2026-12-23 S114：键盘候选栏里也常出现「发送」二字（截图里就有），不能再只按文字选。
            fun sendScore(o: JSONObject): Int {
                if (o.optBoolean("editable")) return -1
                val l = label(o)
                val rid = o.optString("id").lowercase()
                val byId = rid.contains("send") || rid.contains("submit")
                if (!l.contains("发送") && !byId) return -1
                val inp = input ?: return -1
                var s = 1
                if (l.trim() == "发送") s += 2
                if (byId) s += 4
                if (o.optBoolean("clickable")) s += 2
                if (kotlin.math.abs(cy(o) - cy(inp)) < 180) s += 3
                if (cx(o) > cx(inp)) s += 2 else s -= 3
                if (cy(o) > cy(inp) + 260) s -= 3
                return s
            }
            var send: JSONObject? = null
            var sendBest = -1
            val t2 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t2 < 2200 && send == null) {
                if (cancelled()) return "已停止"
                val arr = tree(s)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val sc = sendScore(o)
                    if (sc > sendBest) { sendBest = sc; send = o }
                }
                if (send == null) Thread.sleep(280)
            }
            if (send == null) return "卡住：找不到「发送」按钮"
            HandKit.tap(ctx, cx(send!!).toDouble(), cy(send!!).toDouble())
            step("点发送")
            // 2026-12-23 S121：发完必须亲眼看到消息气泡（非输入框里出现这段文字），没看到就说失败
            var sent = false
            val t3 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t3 < 3200 && !sent) {
                if (cancelled()) return "已停止"
                Thread.sleep(300)
                val arrS = tree(s)
                var bubble = false
                for (i in 0 until arrS.length()) {
                    val o = arrS.optJSONObject(i) ?: continue
                    if (o.optBoolean("editable")) continue
                    if (label(o).contains(task.msg)) { bubble = true; break }
                }
                if (bubble) sent = true
            }
            if (!sent) return "卡住：点了发送但聊天里没看到「${task.msg}」（可能没发出去）"
            ContactMatch.learn(ctx, who)
            return "已发送给 ${who}：${task.msg}"
        } catch (t: Throwable) {
            return "操作失败：" + (t.message ?: t.javaClass.simpleName)
        }
    }
}

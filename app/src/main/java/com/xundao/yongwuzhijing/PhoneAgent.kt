package com.xundao.yongwuzhijing

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 2026-12-23 S117：学 GitHub 开源手机 Agent（mobilerun / Freefall / Open-AutoGLM / Mobile-Agent-v3）的通用层。
 *
 * 不是「任务 → 脚本」，而是三个稳定原语：
 *  1) 观察：带 #序号 的结构化快照 + 界面指纹（fp）+ 当前 App / 键盘 / 焦点文本
 *  2) 动作：按序号点（tapIndex，会检查快照是否过期）
 *  3) 反馈：动作后比对指纹，告诉模型「屏幕变没变」（ActionReflector 的最简版）
 * 专用脚本（InstantKit / PhoneTask）只是这套原语上的快路径；新任务靠模型用原语循环完成。
 */
object PhoneAgent {

    class Snap(
        val tree: JSONArray,
        val items: List<JSONObject>,   // 展示给模型的元素，顺序 = 序号
        val text: String,              // 格式化后的屏幕描述
        val pkg: String,
        val keyboard: Boolean,
        val focus: String,
        val fp: String
    )

    @Volatile
    private var last: Snap? = null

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

    private fun labelOf(o: JSONObject): String {
        val t = o.optString("text").trim()
        val d = o.optString("desc").trim()
        val own = listOf(t, d).filter { it.isNotEmpty() }.joinToString(" / ")
        if (own.isNotEmpty()) return own
        return o.optString("st").trim()
    }

    private fun sigOf(o: JSONObject): String {
        val b = o.optJSONArray("bounds")
        val bb = if (b != null && b.length() == 4)
            b.optInt(0).toString() + "," + b.optInt(1) + "," + b.optInt(2) + "," + b.optInt(3) else ""
        return o.optString("cls") + "|" + o.optString("text") + "|" + o.optString("desc") + "|" + o.optString("id") + "|" + bb
    }

    /** 与序号无关的界面指纹：所有节点的 类|文字|描述|资源id|bounds 排序后拼接再 sha1。 */
    fun fingerprint(arr: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            sb.append(sigOf(o)).append(if (o.optBoolean("editable")) "|e" else "").append('\n')
        }
        val list = sb.toString().split('\n').filter { it.isNotEmpty() }.sorted()
        val joined = list.joinToString("\n")
        return try {
            val md = MessageDigest.getInstance("SHA-1")
            md.digest(joined.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        } catch (_: Throwable) {
            joined.hashCode().toString(16)
        }
    }

    /** 观察当前屏幕：抓树 + App/键盘/焦点 + 指纹 + 展示列表。 */
    fun observe(ctx: Context, s: HandService): Snap {
        val arr = try { s.tree() } catch (_: Throwable) { JSONArray() }
        val items = ArrayList<JSONObject>()
        val labeledClicks = ArrayList<JSONObject>()
        val unlabeledClicks = ArrayList<JSONObject>()
        val texts = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lbl = labelOf(o)
            if (o.optBoolean("editable")) items.add(o)
            else if (o.optBoolean("clickable") && lbl.isNotEmpty()) labeledClicks.add(o)
            else if (o.optBoolean("clickable")) unlabeledClicks.add(o)
            else if (lbl.isNotEmpty()) texts.add(o)
        }
        // 可点/可输入的排最前（模型最需要），上限同 HandKit.tree
        for (i in 0 until minOf(labeledClicks.size, 120)) items.add(labeledClicks[i])
        for (i in 0 until minOf(unlabeledClicks.size, 20)) items.add(unlabeledClicks[i])
        for (i in 0 until minOf(texts.size, 30)) items.add(texts[i])

        val sb = StringBuilder()
        val pkg = try { s.currentPackage() } catch (_: Throwable) { "" }
        val kb = try { s.keyboardVisible() } catch (_: Throwable) { false }
        val focus = try { s.focusedInputText() } catch (_: Throwable) { "" }
        sb.append("当前App: ").append(pkg.ifBlank { "未知" })
        sb.append("  键盘: ").append(if (kb) "显示" else "隐藏")
        if (focus.isNotBlank()) sb.append("  焦点输入框: \"").append(focus).append("\"")
        sb.append('\n')
        sb.append("屏幕元素（用 index=序号 点；坐标仅作参考）:\n")
        for (i in items.indices) {
            val o = items[i]
            val b = o.optJSONArray("bounds")
            val w = if (b != null && b.length() == 4) b.optInt(2) - b.optInt(0) else 0
            val h = if (b != null && b.length() == 4) b.optInt(3) - b.optInt(1) else 0
            sb.append('#').append(i).append(' ')
            if (o.optBoolean("editable")) sb.append("[可输入] ")
            if (o.optBoolean("clickable")) sb.append("[可点] ")
            sb.append(o.optString("cls")).append(' ')
            val lbl = labelOf(o)
            if (lbl.isNotEmpty()) sb.append('"').append(lbl.take(60)).append('"')
            val vid = o.optString("id")
            if (vid.isNotBlank()) sb.append(" id=").append(vid.substringAfterLast('/').take(30))
            sb.append(" 中心=").append(cx(o)).append(',').append(cy(o))
            if (w > 0 && h > 0) sb.append(" 大小=").append(w).append('x').append(h)
            sb.append('\n')
        }
        val totalClicks = items.size
        if (arr.length() > totalClicks + 0) sb.append("（共 ").append(arr.length()).append(" 个节点，只列了最可能要点的 ").append(totalClicks).append(" 个）\n")

        return Snap(arr, items, sb.toString().trimEnd(), pkg, kb, focus, fingerprint(arr)).also { last = it }
    }

    /** 给 phone_tree / PhoneTask 用：观察并返回格式化文本（同时刷新 last） */
    fun treeText(ctx: Context, s: HandService): String = observe(ctx, s).text

    /** 按上一个快照的序号点。界面变了（序号失效）就拒绝并让模型重新看屏幕。 */
    fun tapIndex(ctx: Context, index: Int): String {
        val s = HandService.instance ?: return "手机控制没开：请到 设置→无障碍→已下载的服务 打开「永无止境」。"
        val snap = last ?: return "还没看过屏幕：先 phone_tree 看当前屏幕，再按 #序号 点。"
        if (index !in snap.items.indices) return "序号 #$index 不存在（当前只有 0..${snap.items.size - 1}）。"
        val target = snap.items[index]
        val sig = sigOf(target)
        val cur = observe(ctx, s)
        val match = cur.items.firstOrNull { sigOf(it) == sig }
        if (match == null) return "界面已变化，序号 #$index 已失效 —— 先 phone_tree 重新看屏幕。"
        return HandKit.tap(ctx, cx(match).toDouble(), cy(match).toDouble())
    }

    /** 动作前指纹 */
    fun fpNow(ctx: Context): String {
        val s = HandService.instance ?: return ""
        return try { fingerprint(s.tree()) } catch (_: Throwable) { "" }
    }

    /** 动作后：最多等 maxMs，看界面有没有变（每 250ms 采一次指纹） */
    fun changedSince(ctx: Context, before: String, maxMs: Long = 1200): Boolean {
        if (before.isEmpty()) return true
        val s = HandService.instance ?: return false
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < maxMs) {
            Thread.sleep(250)
            val now = try { fingerprint(s.tree()) } catch (_: Throwable) { "" }
            if (now.isNotEmpty() && now != before) return true
        }
        return false
    }

    /** 节点文字集合（给「语义 diff」用） */
    private fun labelSet(arr: JSONArray): Set<String> {
        val out = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val l = labelOf(o).replace(Regex("\\s+"), " ").trim()
            if (l.length >= 2) out.add(l.take(40))
        }
        return out
    }

    /** 界面变了之后，告诉模型到底变了什么（新出现的文字/消失的文字），比只说变了更有用 */
    private fun diffNote(before: JSONArray, after: JSONArray): String {
        val a = labelSet(before)
        val b = labelSet(after)
        val added = b.filter { !a.contains(it) }.take(4)
        val gone = a.filter { !b.contains(it) }.take(3)
        val sb = StringBuilder()
        sb.append("[屏幕已变化]")
        if (added.isNotEmpty()) sb.append(" 新出现：").append(added.joinToString("、") { "「" + it + "」" })
        if (gone.isNotEmpty()) sb.append(" 消失：").append(gone.joinToString("、") { "「" + it + "」" })
        if (added.isEmpty() && gone.isEmpty()) sb.append("（文字没变，布局/状态变了）")
        return sb.toString()
    }

    /**
     * 执行一个动作并在结果后附一句「屏幕有没有变化，哪里变了」（ActionReflector 的最简版）。
     * 模型据此自己判断：没变 → 别重复点 / 换位置 / 按返回；变了 → 看新屏幕再决定。
     */
    fun actWithNote(ctx: Context, block: () -> String): String {
        val s = HandService.instance
        val beforeFp = fpNow(ctx)
        val beforeArr = try { s?.tree() } catch (_: Throwable) { null }
        val r = try { block() } catch (t: Throwable) { "操作失败：" + (t.message ?: t.javaClass.simpleName) }
        val changed = changedSince(ctx, beforeFp)
        if (!changed) return r + "\n[屏幕没有变化：不要重复同一动作，换个方法或先 phone_tree 看现在屏幕]"
        if (beforeArr != null && s != null) {
            val afterArr = try { s.tree() } catch (_: Throwable) { null }
            if (afterArr != null) return r + "\n" + diffNote(beforeArr, afterArr)
        }
        return r + "\n[屏幕已变化]"
    }

    /** 按 #序号 找到可输入框直接写文字（S123，不靠焦点；界面变了就拒绝） */
    fun typeAtNode(ctx: Context, index: Int, text: String): String {
        val s = HandService.instance ?: return "手机控制没开：请到 设置→无障碍→已下载的服务 打开「永无止境」。"
        val snap = last ?: return "还没看过屏幕：先 phone_tree 看当前屏幕。"
        if (index !in snap.items.indices) return "序号 #$index 不存在（当前只有 0..${snap.items.size - 1}）。"
        val target = snap.items[index]
        if (!target.optBoolean("editable")) return "#" + index + " 不是可输入框（看 phone_tree 里标 [可输入] 的节点）"
        return actWithNote(ctx) { HandKit.typeAt(ctx, cx(target).toDouble(), cy(target).toDouble(), text) }
    }

    /** 打开 App（复用 InstantKit 的匹配） */
    fun openApp(ctx: Context, name: String): String =
        InstantKit.openApp(ctx, name) ?: "没找到应用：$name（先在桌面/应用列表里确认名字）"

    /**
     * 2026-12-23 S119：视觉兜底 —— 无障碍树看不见的自绘界面（小游戏/画布/小程序）截图。
     * 用 AccessibilityService.takeScreenshot（API 30+），存 JPEG 到 cacheDir，返回 "SHOT:/绝对路径"。
     * 只有带视觉的 API/网关模型能看；本地 MNN 暂未接图像输入。
     */
    fun screenshot(ctx: Context): String {
        val s = HandService.instance ?: return "手机控制没开：请到 设置→无障碍→已下载的服务 打开「永无止境」。"
        if (Build.VERSION.SDK_INT < 30) return "这台设备安卓 11 以下，无障碍截屏不可用。"
        val latch = CountDownLatch(1)
        var path = ""
        var err = ""
        try {
            s.takeScreenshot(Display.DEFAULT_DISPLAY, Executors.newSingleThreadExecutor(),
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        try {
                            val hb = r.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                            val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            if (bmp != null) {
                                val f = File(ctx.cacheDir, "phone-shot-" + System.currentTimeMillis() + ".jpg")
                                FileOutputStream(f).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 80, out) }
                                bmp.recycle()
                                path = f.absolutePath
                            } else err = "截图解码失败"
                            try { hb.close() } catch (_: Throwable) {}
                        } catch (t: Throwable) { err = t.message ?: t.javaClass.simpleName }
                        latch.countDown()
                    }
                    override fun onFailure(errorCode: Int) {
                        err = "截屏失败 code=" + errorCode
                        latch.countDown()
                    }
                })
            latch.await(3, TimeUnit.SECONDS)
        } catch (t: Throwable) { err = t.message ?: t.javaClass.simpleName }
        if (path.isEmpty()) return "截图失败：" + (if (err.isNotEmpty()) err else "超时")
        return "SHOT:" + path
    }
}

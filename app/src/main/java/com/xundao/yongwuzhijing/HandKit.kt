package com.xundao.yongwuzhijing

import android.content.Context
import android.content.Intent
import android.provider.Settings
import org.json.JSONObject

/**
 * 2026-12-21 S89：模型调 phone_* 工具时落到这里。
* 2026-12-22 S107b：去掉「风险按钮先问用户」的硬拦（道友：不要乱加限制，任务要快、点停止就停）。
 */
object HandKit {

    private const val OFF = "手机控制没开：请用户到 设置 → 无障碍 → 已下载的服务 → 打开「永无止境」，开好后再说一次。"

    private fun ensureOverlay(s: HandService) {
        try { FloatOverlay.startIfNeeded(s) } catch (_: Throwable) {}
    }

    fun enabled(ctx: Context): Boolean {
        if (HandService.instance != null) return true
        return try {
            val s = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            s.contains(ctx.packageName + "/" + HandService::class.java.name) ||
                s.contains(ctx.packageName + "/." + HandService::class.java.simpleName)
        } catch (_: Throwable) {
            false
        }
    }

    fun openSettings(ctx: Context): Boolean {
        return try {
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun tree(ctx: Context): String {
        val s = HandService.instance ?: return OFF
        ensureOverlay(s)
        val arr = try {
            s.tree()
        } catch (t: Throwable) {
            return "读屏失败：" + (t.message ?: t.javaClass.simpleName)
        }
        try { FloatOverlay.act("tree") } catch (_: Throwable) {}
        if (arr.length() == 0) return "当前屏幕没有可读的节点（可能是不支持无障碍的页面或锁屏）。"
        // 2026-12-22 S109：进 QQ 聊天页节点会很多，旧版只列前 80 个（按层级顺序），
        // 底部的「发送」按钮经常被截掉 → 模型只能不停滑/点却找不到发送。
        // 现在把「可点/可输入」节点排到最前（上限 120），普通文字节点放后面（上限 30）。
        val sb = StringBuilder()
        fun fmt(o: JSONObject, idx: Int): String {
            val b = o.optJSONArray("bounds")
            val cx = if (b != null && b.length() == 4) (b.optInt(0) + b.optInt(2)) / 2 else 0
            val cy = if (b != null && b.length() == 4) (b.optInt(1) + b.optInt(3)) / 2 else 0
            val t = o.optString("text")
            val d = o.optString("desc")
            val row = StringBuilder()
            row.append("[").append(idx).append("] ")
            if (t.isNotBlank()) {
                row.append(t)
                if (d.isNotBlank()) row.append(" / ").append(d)
            } else row.append(d)
            // 2026-12-23 S115：无文字的图标按钮把资源 id 尾部（btn_send/iv_setting）显示出来
            val vid = o.optString("id")
            if (t.isBlank() && d.isBlank() && vid.isNotBlank()) row.append(vid.substringAfterLast('/'))
            if (vid.isNotBlank() && (t.isNotBlank() || d.isNotBlank())) row.append(" #").append(vid.substringAfterLast('/').take(24))
            row.append(" (").append(o.optString("cls")).append(")")
            row.append(" 中心=").append(cx).append(",").append(cy)
            if (o.optBoolean("clickable")) row.append(" 可点")
            if (o.optBoolean("editable")) row.append(" 可输入")
            row.append("\n")
            return row.toString()
        }
        val inter = ArrayList<JSONObject>()
        val interNoLabel = ArrayList<JSONObject>()
        val texts = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val labeled = o.optString("text").isNotBlank() || o.optString("desc").isNotBlank()
            if (o.optBoolean("editable")) inter.add(o)
            else if (o.optBoolean("clickable") && labeled) inter.add(o)
            else if (o.optBoolean("clickable")) interNoLabel.add(o)
            else texts.add(o)
        }
        var idx = 0
        val capI = minOf(inter.size, 120)
        for (i in 0 until capI) sb.append(fmt(inter[i], idx++))
        if (inter.size > capI) sb.append("……可点/可输入节点还有 ").append(inter.size - capI).append(" 个未列出\n")
        val capN = minOf(interNoLabel.size, 20)
        for (i in 0 until capN) sb.append(fmt(interNoLabel[i], idx++))
        if (interNoLabel.size > capN) sb.append("……无文字可点节点还有 ").append(interNoLabel.size - capN).append(" 个未列出\n")
        val capT = minOf(texts.size, 30)
        for (i in 0 until capT) sb.append(fmt(texts[i], idx++))
        if (texts.size > capT) sb.append("……文字节点还有 ").append(texts.size - capT).append(" 个未列出\n")
        return sb.toString().trimEnd()
    }

    fun tap(ctx: Context, x: Double, y: Double): String {
        val s = HandService.instance ?: return OFF
        ensureOverlay(s)
        if (x <= 0 || y <= 0) return "坐标不对：要用 phone_tree 里「中心=x,y」的像素坐标。"
        val label = try {
            s.nodeTextAt(x.toFloat(), y.toFloat())
        } catch (_: Throwable) {
            ""
        }
        val ok = try {
            s.tap(x.toFloat(), y.toFloat())
        } catch (_: Throwable) {
            false
        }
        if (ok) { try { FloatOverlay.act("tap", x.toFloat(), y.toFloat()) } catch (_: Throwable) {} }
        return if (ok) {
            "已点 (" + x.toInt() + "," + y.toInt() + ")" + (if (label.isNotEmpty()) "：" + label.take(30) else "")
        } else {
            "点击失败（手势被拒绝，可能坐标在屏幕外）"
        }
    }

    fun swipe(ctx: Context, x1: Double, y1: Double, x2: Double, y2: Double): String {
        val s = HandService.instance ?: return OFF
        ensureOverlay(s)
        if (x1 <= 0 || y1 <= 0 || x2 <= 0 || y2 <= 0) return "坐标不对：要屏幕像素坐标。"
        val ok = try {
            s.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), 300L)
        } catch (_: Throwable) {
            false
        }
        if (ok) { try { FloatOverlay.act("swipe", x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat()) } catch (_: Throwable) {} }
        return if (ok) "已滑动" else "滑动失败"
    }

    fun type(ctx: Context, text: String): String {
        val s = HandService.instance ?: return OFF
        ensureOverlay(s)
        if (text.isBlank()) return "文字为空"
        val r = try {
            s.typeText(text)
        } catch (t: Throwable) {
            "FAILED"
        }
        try {
            if (r == "OK" || r == "OK_PASTE") FloatOverlay.act("type", text = text)
        } catch (_: Throwable) {}
        return when (r) {
            "OK", "OK_PASTE" -> "已写入"
            "NO_FOCUS" -> "没有焦点输入框：先用 phone_tap 点一下要输入的框"
            "PASSWORD" -> "这是密码输入框：不能替你输入密码，请用户自己输"
            else -> "写入失败（这个输入框可能不接受写入；试试先点一下它）"
        }
    }

    fun key(ctx: Context, name: String): String {
        val s = HandService.instance ?: return OFF
        ensureOverlay(s)
        val ok = try {
            s.key(name)
        } catch (_: Throwable) {
            false
        }
        if (ok) { try { FloatOverlay.act("key", text = name) } catch (_: Throwable) {} }
        return if (ok) "已按 " + name else "系统键不认识：只支持 back/home/recents/notifications"
    }
}

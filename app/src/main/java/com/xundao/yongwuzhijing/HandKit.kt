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
        try { FloatOverlay.act("tree") } catch (_: Throwable) {}
        // 2026-12-23 S117：快照格式/序号/指纹统一放 PhoneAgent，phone_tree 与内部脚本看到同一份屏幕。
        val arr = try { s.tree() } catch (t: Throwable) {
            return "读屏失败：" + (t.message ?: t.javaClass.simpleName)
        }
        if (arr.length() == 0) return "当前屏幕没有可读的节点（可能是不支持无障碍的页面或锁屏）。"
        return try { PhoneAgent.observe(ctx, s).text } catch (t: Throwable) {
            "读屏失败：" + (t.message ?: t.javaClass.simpleName)
        }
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
        // 2026-12-23 S124（道友：点的位置不准 → 点了没效果）：学 mobilerun/Operit 的「元素动作」——
        // 该点落在可点节点上就直接对节点 performAction(ACTION_CLICK)（不靠坐标碰运气，也不会点偏），
        // 没有可点节点（自绘/WebView 区域）才退回手势 tap。
        val nodeClicked = try { s.clickNodeAt(x.toFloat(), y.toFloat()) } catch (_: Throwable) { false }
        val ok = try {
            if (nodeClicked) true else s.tap(x.toFloat(), y.toFloat())
        } catch (_: Throwable) {
            false
        }
        val doneOk = ok || nodeClicked
        if (ok) { try { FloatOverlay.act("tap", x.toFloat(), y.toFloat()) } catch (_: Throwable) {} }
        return if (doneOk) {
            "已点 (" + x.toInt() + "," + y.toInt() + ")" + (if (nodeClicked) "[节点动作]" else "") + (if (label.isNotEmpty()) "：" + label.take(30) else "")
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

    /** S123：按坐标找到可输入节点直接写文字（不靠焦点） */
    fun typeAt(ctx: Context, x: Double, y: Double, text: String): String {
        val s = HandService.instance ?: return OFF
        ensureOverlay(s)
        if (text.isBlank()) return "文字为空"
        val r = try { s.typeAt(x.toFloat(), y.toFloat(), text) } catch (t: Throwable) { "FAILED" }
        try {
            if (r == "OK" || r == "OK_PASTE") FloatOverlay.act("type", text = text)
        } catch (_: Throwable) {}
        return when (r) {
            "OK", "OK_PASTE" -> "已写入"
            "NOT_FOUND" -> "这个位置没有可输入框（坐标不准？先 phone_tree 取 [可输入] 节点的中心）"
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

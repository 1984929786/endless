package com.xundao.yongwuzhijing

import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 2026-12-21 S89：模型调 phone_* 工具时落到这里。
 * 安全闸借 Freefall 的「名字底线」规则：点的目标节点文本里出现发送/删除/支付/确认/密码等词 → 不点，先让模型问用户。
 */
object HandKit {

    private val RISKY = Regex("(发送|提交|删除|移除|支付|付款|购买|下单|确认|发布|清空|重置|注销|退出登录|密码|验证码|send|submit|delete|remove|pay|buy|purchase|order|confirm|publish|post|unsubscribe|reset|wipe|logout|password)", RegexOption.IGNORE_CASE)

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
        val sb = StringBuilder()
        val n = minOf(arr.length(), 80)
        for (i in 0 until n) {
            val o = arr.optJSONObject(i) ?: continue
            val b = o.optJSONArray("bounds")
            var cx = 0
            var cy = 0
            if (b != null && b.length() == 4) {
                cx = (b.optInt(0) + b.optInt(2)) / 2
                cy = (b.optInt(1) + b.optInt(3)) / 2
            }
            val t = o.optString("text")
            val d = o.optString("desc")
            sb.append("[").append(i).append("] ")
            if (t.isNotBlank()) {
                sb.append(t)
                if (d.isNotBlank()) sb.append(" / ").append(d)
            } else {
                sb.append(d)
            }
            sb.append(" (").append(o.optString("cls")).append(")")
            sb.append(" 中心=").append(cx).append(",").append(cy)
            if (o.optBoolean("clickable")) sb.append(" 可点")
            if (o.optBoolean("editable")) sb.append(" 可输入")
            sb.append("\n")
        }
        if (arr.length() > n) sb.append("……共 ").append(arr.length()).append(" 个节点，只列前 ").append(n).append(" 个\n")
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
        if (label.isNotEmpty() && RISKY.containsMatchIn(label)) {
            try { FloatOverlay.act("deny", text = label) } catch (_: Throwable) {}
            return "没点：「" + label.take(30) + "」看起来是发送/删除/支付/确认类按钮。按规矩要先问用户，用户同意后再点同一位置。请现在把这句话问用户。"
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

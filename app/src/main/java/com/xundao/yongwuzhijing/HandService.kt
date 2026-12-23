package com.xundao.yongwuzhijing

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 2026-12-21 S89：手机控制（无障碍）。
 * 只做四件事：读当前屏幕的无障碍树、点按、滑动、往焦点输入框写字、按系统键。
 * 端口/服务都在本进程内调用（不另开网络端口），权限 = 用户手动开的无障碍服务。
 */
class HandService : AccessibilityService() {

    companion object {
        @Volatile var instance: HandService? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        PhoneBridge.start()
        FloatOverlay.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        PhoneBridge.stop()
        FloatOverlay.stop()
        return super.onUnbind(intent)
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path()
        path.moveTo(x, y)
        val stroke = GestureDescription.StrokeDescription(path, 0, 60)
        val g = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(g, null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val path = Path()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        val dur = ms.coerceIn(50L, 3000L)
        val stroke = GestureDescription.StrokeDescription(path, 0, dur)
        val g = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(g, null, null)
    }

    /**
     * 2026-12-23 S124（道友：点的位置不准 → 点了没效果）：
     * 学 Operit/mobilerun 的「元素动作」——直接对 (x,y) 处最小可点节点 performAction(ACTION_CLICK)，
     * 而不是靠手势坐标碰运气。找不到可点节点返回 false，由调用方退回手势 tap。
     */
    fun clickNodeAt(x: Float, y: Float): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            var best: AccessibilityNodeInfo? = null
            var bestArea = Long.MAX_VALUE
            fun scan(n: AccessibilityNodeInfo) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (n.isClickable && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                    val area = r.width().toLong().coerceAtLeast(1) * r.height().toLong().coerceAtLeast(1)
                    if (area <= bestArea) { best = n; bestArea = area }
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    scan(c)
                }
            }
            scan(root)
            val node = best ?: return false
            // S126：可输入框不靠节点 ACTION_CLICK（QQ 等要真触摸才弹键盘/聚焦）→ 返回 false 让手势 tap 处理
            if (node.isEditable) return false
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Throwable) { false }
    }

    /**
     * 2026-12-23 S123（实机：点了输入框但没焦点，typeText 报 NO_FOCUS）：
     * 不靠焦点，直接找 (x,y) 处的可输入节点，ACTION_SET_TEXT 写到它身上。
     * 坐标不精准/焦点没到位都能写进去。
     */
    fun typeAt(x: Float, y: Float, text: String): String {
        val root = rootInActiveWindow ?: return "NO_FOCUS"
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        fun scan(n: AccessibilityNodeInfo) {
            val r = Rect()
            n.getBoundsInScreen(r)
            if (n.isEditable && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                val area = r.width().toLong().coerceAtLeast(1) * r.height().toLong().coerceAtLeast(1)
                if (area <= bestArea) { best = n; bestArea = area }
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                scan(c)
            }
        }
        scan(root)
        val node = best ?: return "NOT_FOUND"
        if (node.isPassword) return "PASSWORD"
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return try {
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "OK"
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("ywzj", text))
            if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) "OK_PASTE" else "FAILED"
        } catch (_: Throwable) { "FAILED" }
    }

    fun hasInputFocus(): Boolean = try { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != null } catch (_: Throwable) { false }

    /** 往当前焦点输入框写文字。返回 OK / OK_PASTE / NO_FOCUS / PASSWORD / FAILED。 */
    fun typeText(text: String): String {
        val focus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focus == null) return "NO_FOCUS"
        if (focus.isPassword) return "PASSWORD"
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        val ok = focus.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) return "OK"
        try {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("ywzj", text))
            val pasted = focus.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            if (pasted) return "OK_PASTE"
        } catch (_: Throwable) {
        }
        return "FAILED"
    }

    fun key(name: String): Boolean {
        val action = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        return performGlobalAction(action)
    }

    /** 当前前台 App 包名（2026-12-23 S117：给快照头/校验目标 App 用） */
    fun currentPackage(): String = try { rootInActiveWindow?.packageName?.toString() ?: "" } catch (_: Throwable) { "" }

    /** 输入法键盘是否显示（无障碍窗口里有 TYPE_INPUT_METHOD） */
    fun keyboardVisible(): Boolean {
        return try {
            val ws = windows ?: return false
            var found = false
            for (w in ws) if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) { found = true; break }
            found
        } catch (_: Throwable) { false }
    }

    fun focusedInputText(): String = try {
        val f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        (f?.text?.toString() ?: "").replace("\n", " ").take(60)
    } catch (_: Throwable) { "" }

    /** 当前窗口的无障碍树（最多 300 个节点）。 */
    fun tree(): JSONArray {
        val out = JSONArray()
        val root = rootInActiveWindow ?: return out
        walk(root, out, 0)
        return out
    }

    private fun walk(n: AccessibilityNodeInfo, out: JSONArray, depth: Int): String {
        // 2026-12-22 S109：QQ 聊天页节点数很多，300 上限会先被消息列表吃满，底部输入框/发送按钮根本进不了树。
        if (out.length() >= 1500 || depth > 24) return ""
        val r = Rect()
        n.getBoundsInScreen(r)
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        // 2026-12-23 S114：可点的行容器往往自己没有文字（文字在子节点里）——
        // 加个 st 字段放整棵子树拼起来的文字，选择「联系人行 / 发送按钮」时才能按行判断。
        var slot = -1
        var o: JSONObject? = null
        if (t.isNotBlank() || d.isNotBlank() || n.isClickable || n.isEditable) {
            o = JSONObject()
            o.put("text", t.take(120))
            o.put("desc", d.take(120))
            o.put("cls", n.className?.toString()?.substringAfterLast('.') ?: "")
            o.put("bounds", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
            o.put("clickable", n.isClickable)
            o.put("editable", n.isEditable)
            // 2026-12-23 S115（道友：三横杠=列表、齿轮=设置这类图标没文字）：
            // 图标按钮靠 viewIdResourceName 认出语义（btn_send / iv_setting / search_btn…）。
            try { o.put("id", (n.viewIdResourceName ?: "").take(100)) } catch (_: Throwable) {}
            slot = out.length()
            out.put(o)
        }
        val sb = StringBuilder()
        if (t.isNotBlank()) sb.append(t).append(' ')
        if (d.isNotBlank()) sb.append(d).append(' ')
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val sub = walk(c, out, depth + 1)
            if (sub.isNotEmpty() && sb.length < 160) sb.append(sub).append(' ')
        }
        val subText = sb.toString().replace(Regex("\\s+"), " ").trim()
        if (slot >= 0) {
            val oo = o
            if (oo != null) {
                try { oo.put("st", subText.take(120)) } catch (_: Throwable) {}
            }
        }
        return subText.take(160)
    }

    /** 点 (x,y) 处最内层节点的文本/描述，给安全闸判断「这是不是发送/删除按钮」用。 */
    fun nodeTextAt(x: Float, y: Float): String {
        val root = rootInActiveWindow ?: return ""
        var best = ""
        var bestArea = Long.MAX_VALUE
        fun scan(n: AccessibilityNodeInfo) {
            val r = Rect()
            n.getBoundsInScreen(r)
            if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                val area = r.width().toLong().coerceAtLeast(1) * r.height().toLong().coerceAtLeast(1)
                val t = ((n.text?.toString() ?: "") + " " + (n.contentDescription?.toString() ?: "")).trim()
                if (t.isNotEmpty() && area <= bestArea) {
                    best = t
                    bestArea = area
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    scan(c)
                }
            }
        }
        scan(root)
        return best
    }
}

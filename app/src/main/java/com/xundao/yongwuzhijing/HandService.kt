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
        // 2026-12-21 S96：本 App 在前台 → 浮层球隐藏（App 里用原来那颗球，全屏永远只有一颗）
        try {
            val p = rootInActiveWindow?.packageName?.toString()
            if (p != null) FloatOverlay.setOwnForeground(p == packageName)
        } catch (_: Throwable) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // S96：跟踪前台包名：本 App 在前台→隐藏浮层球（用 App 内原来那颗）；切到别的 App→显示浮层球
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            try {
                FloatOverlay.setOwnForeground(pkg == packageName)
            } catch (_: Throwable) {
            }
        }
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

    /** 当前窗口的无障碍树（最多 300 个节点）。 */
    fun tree(): JSONArray {
        val out = JSONArray()
        val root = rootInActiveWindow ?: return out
        walk(root, out, 0)
        return out
    }

    private fun walk(n: AccessibilityNodeInfo, out: JSONArray, depth: Int) {
        if (out.length() >= 300 || depth > 14) return
        val r = Rect()
        n.getBoundsInScreen(r)
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        if (t.isNotBlank() || d.isNotBlank() || n.isClickable || n.isEditable) {
            val o = JSONObject()
            o.put("text", t.take(120))
            o.put("desc", d.take(120))
            o.put("cls", n.className?.toString()?.substringAfterLast('.') ?: "")
            o.put("bounds", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
            o.put("clickable", n.isClickable)
            o.put("editable", n.isEditable)
            out.put(o)
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, out, depth + 1)
        }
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

package com.xundao.yongwuzhijing

import android.content.Context
import android.content.Intent

/**
 * 2026-12-22 S108：学 Freefall 的「免模型快路径」。
 *
 * Freefall 快的核心不是模型快，而是**大部分简单命令根本不进模型**：
 * 用一张小语法表在本地匹配（open/scroll/press/type/click/again），
 * 匹配成功立刻执行（0 网络、0 推理）；只要句子「像任务」（多个动作/连词/标点/无把握）
 * 就返回 null 交回模型。重复动作还有 15 秒窗口直接复放。
 *
 * 这里搬成中文/英文常用说法。没匹配上 = 返回 null，走原来的模型链路，不影响复杂任务。
 */
object InstantKit {
    // 只要出现这些词/标点，就是「任务」而不是单动作 → 交回模型（同 Freefall 的 TASKY 护栏）
    private val TASKY = Regex("(然后|并且|接着|之后|再点|再给|给|发给|发送|搜索|查一下|帮我搜|把|让|和|与|以及|里面|里的|[，,;；。])")
    private val APP_TASKY = Regex("(然后|并且|接着|给|发|搜|查|找|把|让|[，,;；。])")
    private val POLITE = Regex("^(?:请|请你|帮我|请帮我|麻烦你?|帮忙|给我)\\s*")
    private val TAIL = Regex("[.!！。?？]+$")

    private var lastScrollAt = 0L
    private var lastScrollDir = 0
    private val REPEAT_WINDOW_MS = 15_000L

    /** 命中则立刻执行并返回给用户看的回复文本；没命中返回 null。 */
    fun run(ctx: Context, raw: String): String? {
        if (raw.isBlank() || raw.length > 200 || raw.contains('\n')) return null
        var t = raw.trim()
        t = POLITE.replace(t, "").trim()
        t = TAIL.replace(t, "").trim()
        if (t.isEmpty()) return null
        val low = t.lowercase()

        // 1) 重复上一次滚动（Freefall 的 again/repeat，15 秒窗口）
        if (low == "再来一次" || low == "重来一次" || low == "继续" || low == "again" || low == "more") {
            val now = System.currentTimeMillis()
            if (lastScrollDir != 0 && now - lastScrollAt in 0..REPEAT_WINDOW_MS) {
                return doScroll(ctx, lastScrollDir)
            }
            return null
        }

        // 2) 打开 App：打开QQ / 打开 微信 / 启动设置
        Regex("^(?:打开|启动|开启|开)\\s*(.+)$").matchEntire(t)?.let { m ->
            val name = cleanAppName(m.groupValues[1])
            if (name.isEmpty() || name.length > 16 || APP_TASKY.containsMatchIn(name)) return null
            return openApp(ctx, name)
        }

        // 2b) 光说一个 App 名（"qq" / "微信" / "设置"）→ 精确匹配到就打开
        // 2026-12-23 S112：道友实测先说「打开qqAPP…」失败后只补了句「qq」，
        // 0.8B 模型直接开始编 device_info。单 token 精确命中安装列表就该当场开。
        if (t.length <= 12 && !TASKY.containsMatchIn(t)) {
            val name = cleanAppName(t)
            if (name.isNotEmpty()) {
                val hit = openApp(ctx, name, exactOnly = true)
                if (hit != null) return hit
            }
        }

        // 3) 系统键
        if (low in setOf("返回", "后退", "回退", "back")) return HandKit.key(ctx, "back")
        if (low in setOf("主页", "桌面", "回到桌面", "home")) return HandKit.key(ctx, "home")
        if (low in setOf("多任务", "最近任务", "后台", "recents")) return HandKit.key(ctx, "recents")
        if (low in setOf("通知栏", "下拉通知", "拉下通知栏", "notifications")) return HandKit.key(ctx, "notifications")

        // 4) 看屏幕
        if (Regex("^(?:看|看看|看下|看一下|查看|读)(?:一下)?(?:手机)?(?:当前|现在|目前)?的?屏幕(?:内容)?$").matches(t) || low == "tree") {
            return HandKit.tree(ctx)
        }

        // 5) 上下滑 / 翻页
        if (Regex("^(?:下滑|向下滑|往下滑|下翻|往下翻|下一页|scroll\\s*down)$", RegexOption.IGNORE_CASE).matches(t)) return doScroll(ctx, 1)
        if (Regex("^(?:上滑|向上滑|往上滑|上翻|往上翻|上一页|scroll\\s*up)$", RegexOption.IGNORE_CASE).matches(t)) return doScroll(ctx, -1)

        // 6) 点坐标：点 500 1200 / 点击(500,1200) / tap 500 1200
        Regex("^(?:点击|点一下|点|tap)\\s*\\(?\\s*(\\d{1,4})\\s*[，,\\s]\\s*(\\d{1,4})\\s*\\)?$", RegexOption.IGNORE_CASE)
            .matchEntire(t)?.let { m ->
                return HandKit.tap(ctx, m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
            }

        // 7) 输入文字：输入 你好 / 打字 你好 / type hello
        Regex("^(?:输入|打字|type)\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(t)?.let { m ->
            val body = m.groupValues[1].trim()
            if (body.isEmpty() || body.length > 300 || TASKY.containsMatchIn(body)) return null
            return HandKit.type(ctx, body)
        }

        return null
    }

    private fun doScroll(ctx: Context, dir: Int): String? {
        if (HandService.instance == null) return null
        val dm = ctx.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val x = w / 2f
        val y1 = (h * if (dir > 0) 0.72f else 0.32f)
        val y2 = (h * if (dir > 0) 0.32f else 0.72f)
        lastScrollAt = System.currentTimeMillis()
        lastScrollDir = dir
        return HandKit.swipe(ctx, x.toDouble(), y1.toDouble(), x.toDouble(), y2.toDouble())
    }

    /** 去掉「APP / 应用 / 客户端」这类尾巴："qqAPP" → "qq"。S112：PhoneTask 之前直接把 qqAPP 丢给 openApp → 没找到应用。 */
    fun cleanAppName(raw: String): String {
        val t = raw.trim().replace(Regex("\\s*(app|application|应用|客户端|软件)\\s*$", RegexOption.IGNORE_CASE), "").trim()
        return t.ifEmpty { raw.trim() }
    }

    fun openApp(ctx: Context, name: String, exactOnly: Boolean = false): String? {
        return try {
            val pm = ctx.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            var exact: String? = null
            var partial: String? = null
            var partialCount = 0
            for (ri in pm.queryIntentActivities(intent, 0)) {
                val label = ri.loadLabel(pm).toString()
                val pkg = ri.activityInfo.packageName
                if (label.equals(name, true) || pkg.equals(name, true)) { exact = pkg; break }
                if (!exactOnly && (label.contains(name, true) || pkg.contains(name, true))) {
                    if (partial != pkg) { partial = pkg; partialCount++ }
                }
            }
            val pkg = exact ?: if (!exactOnly && partialCount == 1) partial else null
            if (pkg == null) return null
            val li = pm.getLaunchIntentForPackage(pkg) ?: return null
            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(li)
            "已打开 " + name + "（" + pkg + "）"
        } catch (_: Throwable) {
            null
        }
    }
}

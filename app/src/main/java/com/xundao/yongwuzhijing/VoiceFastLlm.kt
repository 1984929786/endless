package com.xundao.yongwuzhijing

import android.content.Context
import com.xundao.voice.core.CancelHandle
import com.xundao.voice.core.LlmStream

/**
 * 2026-12-22 S108b：语音通话态的 Freefall 式路由（免费快路径 + 手机任务路由）。
 *
 * 原来语音通话的 GatewayLlmStream 写死 `tools: []` + 提示词「不要调用任何工具」，
 * 所以桌宠通话时完全碰不了手机。现在分三层：
 *   1. 「停止/别动」→ 直接 abort 网关 voice-phone 会话，回一句「好，停了」
 *   2. 简单单动作（打开QQ / 返回 / 下滑 / 看屏幕 / 点 x y / 输入 xx / 再来一次）
 *      → InstantKit 本地执行，0 网络 0 推理，立刻回一句口语结果
 *   3. 复杂手机任务（打开QQ给星语发送你好之类）→ 走带工具的网关 agent（voice-phone 会话），
 *      提示词教它用 exec sh tools/phone.sh 操作
 *   4. 其它闲聊 → 原来的 inner（保持原样）
 */
class VoiceFastLlm(
    private val app: Context,
    private val inner: LlmStream,
    private val phoneFactory: () -> LlmStream?,
    /** 2026-12-24 S131：本地模型工具版（和文字聊天同一套工具循环）；仅本地模型活跃时传入 */
    private val localAgentFactory: (() -> LlmStream)? = null
) : LlmStream {

    companion object {
        const val PHONE_SESSION = "voice-phone"
        private val STOP_WORDS = setOf("停止", "停下", "别动", "别动了", "不要动了", "取消", "停", "stop")
        private val PHONE_TASK = Regex(
            "(打开|启动|点击|点一下|滑动|滑一下|上滑|下滑|输入|打字|看屏幕|看下屏幕|看当前屏幕|操作手机|发送|发给|删除|返回|主页|桌面|通知栏|QQ|微信|支付宝|淘宝|抖音|相机|设置里|给我)"
        )
        // 2026-12-24 S131：本地模型活跃时，这些「要工具」的话也走完整工具循环（和文字聊天对齐）
        private val TOOLISH = Regex(
            "(搜索|查一下|查查|帮我查|天气|新闻|几点|时间|几号|星期几|翻译|记住|记一下|提醒我|闹钟|文件|写一个|读一下|读读|音量|亮度|帮我|开个|关个)"
        )
    }

    @Volatile private var phoneRef: LlmStream? = null
    private val phoneLock = Any()
    @Volatile private var localAgentRef: LlmStream? = null

    private fun localAgent(): LlmStream? {
        val f = localAgentFactory ?: return null
        localAgentRef?.let { return it }
        synchronized(phoneLock) {
            localAgentRef?.let { return it }
            val a = try { f() } catch (_: Throwable) { null }
            localAgentRef = a
            return a
        }
    }

    // ---- 2026-12-24 S129：语音手机任务的上下文 / 纠错 ----
    // 手机任务不走 inner，模型那边没有这段记忆；ASR 又常把联系人名听错
    // （布衣 → 布布一）。所以这里自己记住上一轮任务，用户纠错时直接重跑。
    @Volatile private var lastTask: PhoneTask.MsgTask? = null
    @Volatile private var lastTaskAt = 0L
    @Volatile private var lastSay = ""
    @Volatile private var lastResult = ""
    @Volatile private var pendingWhoFix = false
    private val NAME_CH = "[A-Za-z0-9\\u4e00-\\u9fa5]"

    private fun phone(): LlmStream? {
        phoneRef?.let { return it }
        synchronized(phoneLock) {
            phoneRef?.let { return it }
            val p = try { phoneFactory() } catch (_: Throwable) { null }
            phoneRef = p
            return p
        }
    }

    override val keepsOwnHistory: Boolean get() = inner.keepsOwnHistory

    override fun send(
        text: String,
        onChunk: (String) -> Unit,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): CancelHandle {
        // 语音引擎送来的是带「前面对话」前缀的 promptWithHistory；先抽出本轮用户原话。
        val raw = rawUserText(text)
        val t = raw.trim()

        // 1) 语音「停止」：让网关手机 agent 立刻停手
        if (t.lowercase() in STOP_WORDS) {
            try { GatewayLauncher.get(app).abortSession(PHONE_SESSION) } catch (_: Throwable) {}
            onChunk("好，停了。")
            onDone()
            return CancelHandle { }
        }

        // 1b) 纠错重跑：ASR 把人名听错，用户说「是布衣不是布布宜」/「我说的是布衣」/
        //     甚至只补一句「布衣」→ 用纠正后的名字重跑上一轮手机任务。
        val lt = lastTask
        if (lt != null && System.currentTimeMillis() - lastTaskAt < 180_000) {
            val looksFix = pendingWhoFix || t.contains("不是") || t.contains("错了") || t.contains("才对")
            if (looksFix) {
                val fixed = correctedName(t)
                if (fixed != null && fixed != lt.who) {
                    ContactMatch.learn(app, fixed)
                    return runTask(lt.copy(who = fixed), "好，是${fixed}。", onChunk, onDone, onError)
                }
            }
            if (pendingWhoFix && looksLikeJustName(t)) {
                val nm = cleanName(t)
                if (nm != lt.who) {
                    ContactMatch.learn(app, nm)
                    return runTask(lt.copy(who = nm), "好，改成${nm}。", onChunk, onDone, onError)
                }
            }
        }

        // 2) 常见聊天任务：本地确定性执行（打开X给Y发送信息：Z）
        val pt = try { PhoneTask.match(t) } catch (_: Throwable) { null }
        if (pt != null) {
            return runTask(pt, "", onChunk, onDone, onError)
        }

        // 2b) Freefall 式免模型快路径（单动作）
        val fast = try { InstantKit.run(app, t) } catch (_: Throwable) { null }
        if (fast != null) {
            onChunk(spoken(fast))
            onDone()
            return CancelHandle { }
        }

        // 3) 复杂任务：本地模型活跃 → 跑和文字聊天同一套工具循环（手机/搜索/记忆/文件）；
        //    否则走网关 agent（exec phone.sh）或 inner（API 的 inner 自带工具）。
        if (PHONE_TASK.containsMatchIn(t) || TOOLISH.containsMatchIn(t)) {
            val la = localAgent()
            if (la != null) {
                val h = la.send(t, onChunk, onDone) { e ->
                    val why = (e.message ?: "").replace(Regex("\\s+"), " ").trim().take(30)
                    try { onChunk(if (why.isEmpty()) "操作出错了。" else "操作出错了：$why") } catch (_: Throwable) {}
                    try { onDone() } catch (_: Throwable) {}
                }
                return h
            }
        }
        if (PHONE_TASK.containsMatchIn(t)) {
            val p = phone()
            if (p != null) {
                // 出错时要让用户听见，否则 VoiceEngineListen 只记日志、一声不吭 → 像「没反应」
                val h = p.send(t, onChunk, onDone) { e ->
                    val why = (e.message ?: "").replace(Regex("\\s+"), " ").trim().take(30)
                    try { onChunk(if (why.isEmpty()) "手机操作出错了。" else "手机操作出错了：$why") } catch (_: Throwable) {}
                    try { onDone() } catch (_: Throwable) {}
                }
                return CancelHandle {
                    try { h.cancel() } catch (_: Throwable) {}
                    try { GatewayLauncher.get(app).abortSession(PHONE_SESSION) } catch (_: Throwable) {}
                }
            }
        }

        // 4) 闲聊走原链路；本地模型 keepsOwnHistory=true 又没有手机任务的历史 →
        //    把刚才那轮手机操作压成一句上下文带上，否则它「不记得」。
        var outText = text
        val lt2 = lastTask
        if (inner.keepsOwnHistory && lt2 != null && System.currentTimeMillis() - lastTaskAt < 180_000) {
            val note = "（刚才手机操作：用户说「" + lastSay.take(40) + "」，结果「" + spoken(lastResult).take(40) + "」。请记住这件事，接着聊。）\n"
            outText = note + outText
        }
        return inner.send(outText, onChunk, onDone, onError)
    }

    /** 在后台线程跑 PhoneTask，并记住这一轮（供下一句纠错 / 闲聊带上下文）。 */
    private fun runTask(
        pt: PhoneTask.MsgTask,
        prefix: String,
        onChunk: (String) -> Unit,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): CancelHandle {
        lastTask = pt
        lastTaskAt = System.currentTimeMillis()
        lastSay = "${pt.app}给${pt.who}发信息：${pt.msg}".trim()
        lastResult = ""
        pendingWhoFix = false
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        Thread({
            try {
                val res = PhoneTask.run(app, pt, { stopped.get() })
                lastResult = res
                if (res.contains("没找到「") || res.contains("没找到联系人")) pendingWhoFix = true
                if (res.startsWith("已发送给")) ContactMatch.learn(app, pt.who)
                if (!stopped.get()) { onChunk(prefix + spoken(res)); onDone() }
            } catch (e: Throwable) {
                if (!stopped.get()) onError(e)
            }
        }, "voice-phone-task").start()
        return CancelHandle { stopped.set(true) }
    }

    /** 从纠正句里抽新名字：「是布衣不是布布宜」/「不是布布宜是布衣」/「我说的是布衣」。 */
    private fun correctedName(t: String): String? {
        val s = t.trim().trim('。', '！', '!', '？', '?', '，', ',')
        val pats = listOf(
            Regex("[不没]是${NAME_CH}{1,10}?[，,、\\s]*[是叫]\\s*(${NAME_CH}{1,10})"),
            Regex("^是?\\s*(${NAME_CH}{1,10})\\s*[，,]?\\s*不是"),
            Regex("(?:我说的是|说的是|名字是|名叫|他叫|她叫|叫)\\s*(${NAME_CH}{1,10})")
        )
        for (p in pats) {
            val m = p.find(s) ?: continue
            val v = m.groupValues[1].trim()
            if (v.isEmpty() || v in setOf("不是", "什么", "我", "你", "他", "她", "它", "这", "那", "故意", "这样", "那个")) continue
            return v
        }
        return null
    }

    private fun cleanName(t: String): String =
        t.trim().trim('“', '”', '"', '。', '！', '!', '，', ',', '？', '?').removePrefix("是").trim()

    private fun looksLikeJustName(t: String): Boolean {
        if (t.contains('，') || t.contains(',') || t.contains('。')) return false
        if (PHONE_TASK.containsMatchIn(t)) return false
        val s = cleanName(t)
        return s.isNotEmpty() && s.length <= 10
    }

    override fun resetConversation() {
        try { inner.resetConversation() } catch (_: Throwable) {}
        try { localAgentRef?.resetConversation() } catch (_: Throwable) {}
        lastTask = null
        lastTaskAt = 0L
        pendingWhoFix = false
    }

    private fun rawUserText(t: String): String {
        val marker = "（以上是之前的对话，请自然地接着聊）"
        val i = t.indexOf(marker)
        return if (i >= 0) t.substring(i + marker.length).trim() else t.trim()
    }

    private fun spoken(r: String): String {
        if (r.contains("\n")) {
            val n = r.lines().count { it.isNotBlank() }
            return "屏幕上看过了，有 $n 项内容。"
        }
        val s = r.replace(Regex("（[^）]*）"), "").trim()
        return s.take(60)
    }
}

/** 语音里操作手机时给网关 agent 的提示词 */
const val VOICE_PHONE_PROMPT = "你正在语音通话中帮用户操作手机。用户说要做的事，" +
    "用 exec 运行工作区里的 sh tools/phone.sh：tree 看当前屏幕（带中心坐标）、tap X Y 点、swipe 滑、type 文字、key back/home/recents。 " +
    "先 tree 再点；能一条命令串起来就串（例：sh tools/phone.sh tap X Y && sleep 0.4 && sh tools/phone.sh tree）。 " +
    "完成后用一两句口语短话告诉用户结果，不超过50字，不要念过程细节和标记。"

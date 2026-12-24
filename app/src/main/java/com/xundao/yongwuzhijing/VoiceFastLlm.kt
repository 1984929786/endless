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
    private val phoneFactory: () -> LlmStream?
) : LlmStream {

    companion object {
        const val PHONE_SESSION = "voice-phone"
        private val STOP_WORDS = setOf("停止", "停下", "别动", "别动了", "不要动了", "取消", "停", "stop")
        private val PHONE_TASK = Regex(
            "(打开|启动|点击|点一下|滑动|滑一下|上滑|下滑|输入|打字|看屏幕|看下屏幕|看当前屏幕|操作手机|发送|发给|删除|返回|主页|桌面|通知栏|QQ|微信|支付宝|淘宝|抖音|相机|设置里|给我)"
        )
    }

    @Volatile private var phoneRef: LlmStream? = null
    private val phoneLock = Any()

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

        // 2) 常见聊天任务：本地确定性执行（打开X给Y发送信息：Z）
        val pt = try { PhoneTask.match(t) } catch (_: Throwable) { null }
        if (pt != null) {
            val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
            Thread({
                try {
                    val res = PhoneTask.run(app, pt, { stopped.get() })
                    if (!stopped.get()) { onChunk(spoken(res)); onDone() }
                } catch (e: Throwable) {
                    if (!stopped.get()) onError(e)
                }
            }, "voice-phone-task").start()
            return CancelHandle { stopped.set(true) }
        }

        // 2b) Freefall 式免模型快路径（单动作）
        val fast = try { InstantKit.run(app, t) } catch (_: Throwable) { null }
        if (fast != null) {
            onChunk(spoken(fast))
            onDone()
            return CancelHandle { }
        }

        // 3) 复杂手机任务 → 带工具的网关 agent（只给本轮原话，不把闲聊历史塞进去）
        if (PHONE_TASK.containsMatchIn(t)) {
            val p = phone()
            if (p != null) {
                // 出错时要让用户听见，否则 VoiceEngineListen 只记日志、一声不吭 → 像「没反应」
                val h = p.send(t, onChunk, onDone) {
                    try { onChunk("手机操作出错了。") } catch (_: Throwable) {}
                    try { onDone() } catch (_: Throwable) {}
                }
                return CancelHandle {
                    try { h.cancel() } catch (_: Throwable) {}
                    try { GatewayLauncher.get(app).abortSession(PHONE_SESSION) } catch (_: Throwable) {}
                }
            }
        }

        // 4) 闲聊走原链路
        return inner.send(text, onChunk, onDone, onError)
    }

    override fun resetConversation() {
        try { inner.resetConversation() } catch (_: Throwable) {}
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

package com.xundao.voice.core

/**
 * 与 LLM 的接缝。内核不认任何具体网关，只认这个接口。
 *
 * - 插件 App 里实现：走 127.0.0.1:18800 的 OpenAI 兼容流式接口（SSE 或 WS，见阶段 A2 结论）。
 * - 合入永无止境后实现：直接调 GatewayClient.streamWithTools（进程内，省一跳）。
 *
 * 换实现不改内核 —— 这是「切模型/换通道对内核透明」的落地点。
 */
interface LlmStream {
    /**
     * 发一句用户文本，返回一段流式回复。
     * @param text 用户说的话（ASR 结果）
     * @param onChunk 每收到一段增量调用一次（顺序保证）
     * @param onDone 正常结束
     * @param onError 出错（含被取消）
     * @return 取消句柄 —— 用于打断
     */
    fun send(
        text: String,
        onChunk: (String) -> Unit,
        onDone: () -> Unit,
        onError: (Throwable) -> Unit
    ): CancelHandle

    /**
     * 2026-12-17 s56：清空跨轮对话上下文。
     * 语音通话开始时调一次，避免上一次通话的遗留历史混进新对话。
     * 默认空实现——网关链路每轮本来就带全量 messages，不需要它。
     */
    fun resetConversation() {}

    /**
     * 2026-12-17 s56：该实现是否自己保存跨轮历史。
     * true → 内核不再把 recentTurns 拼成纯文本前缀（否则两套历史叠一起，
     * 本地模型会把“对方：…你：…”当成正文续写，称呼/记忆全乱）。
     */
    val keepsOwnHistory: Boolean get() = false
}

/** 打断句柄：调用后应停止产出 chunk、关掉底层连接、并尽力向服务端发取消（若支持）。 */
fun interface CancelHandle {
    fun cancel()
}

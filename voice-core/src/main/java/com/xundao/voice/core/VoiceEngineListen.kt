package com.xundao.voice.core

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 阶段 C/D 引擎：麦克风 → VAD → 流式识别 → LLM → TTS。
 *
 * C 阶段完成的是「说一句 → 答一句」。D 阶段在这之上加两件事：
 *
 * 1. **回声消除**：采集走 VOICE_COMMUNICATION 通路 + 系统 AcousticEchoCanceler。
 *    AEC 生效时麦克风在播放期照常工作，能识别到你说的话（以前的「丢样本」让插话彻底无效）。
 *    系统 AEC 不可用时自动退回「丢样本」模式，行为同 C 阶段。
 *
 * 2. **真打断**：播放期 VAD 检测到连续人声（barge-in）→ 立刻 tts.stop() + 状态复位。
 *    判据是「连续 3 块都有人声」而不是单块，避免扬声器余响误触发。
 *
 * 线程模型：
 *  - 麦克风线程：AudioCapture 自带的，回调里跑 VAD + ASR（毫秒级）。
 *  - 工作线程：LLM 与 TTS 播放，避免阻塞音频线程。
 */
class VoiceEngineListen(
    private val ctx: Context,
    private val config: VoiceConfig,
    private val llm: LlmStream
) : VoiceEngine {

    private companion object { const val TAG = "VoiceEngineListen" }

    private var listener: (VoiceState) -> Unit = {}

    @Volatile override var state: VoiceState = VoiceState.IDLE
        private set

    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "voice-work") }
    private val speaking = AtomicBoolean(false)

    /**
     * 自听兜底：AEC 没生效时，播放期间允许丢样本。
     * AEC 生效时这个标志不起作用（mic.muted 保持 false），以便听到用户插话。
     */
    private val dropWhileSpeaking = AtomicBoolean(true)
    @Volatile private var muteUntil = 0L
    /** TTS 是否真的在出声了（只有它为 true 才允许插话打断）。 */
    private val ttsAudible = AtomicBoolean(false)
    /** 当前这轮的 LLM 句柄，等待超时时要能取消。 */
    @Volatile private var llmHandle: CancelHandle? = null
    private val tailAfterSpeakMs = 400L
    @Volatile private var stopped = false
    // 2026-12-08：native 碰撞根因。道友「聊几句/退出时闪退无 Java 栈」= SIGSEGV。
    // 旧代码 onAudio 在采集回调线程里直接 asr.accept()，而 stop() 在 work 线程 asr.release()；
    // AudioCapture.stop() 的 join(1500) 若超时（采集线程卡住），回调仍在跑 →
    // 拿已释放的 native recognizer 指针 → use-after-free → 进程秒死。
    // 一把锁把「用 asr/vad」与「释放 asr/vad」全串行化。
    private val asrLock = Any()

    private var mic: AudioCapture? = null
    private var vad: SileroVad? = null
    private var asr: StreamingAsr? = null
    private val tts by lazy { TtsFactory.create(ctx, config.ttsModelDir) }
    private var ttsReady = false

    private var inUtterance = false
    // 2026-12-07 道友实测：「说完了还在识别中」。zipformer 的中文 endpoint 在实机上经常判不出来，
    // 文本一直增长/不切句。加「文本停滞超时」兜底：只要有字且 1.2s 没新增，就强制切句。
    private var lastPartialText = ""
    private var lastTextChangeAt = 0L
    // 2026-12-07：同一句话被切两次（endpoint 与停滞兜底both命中 / ASR 换版）会发两遍。
    // 记上次提交时间与文本，短时间内重复或高度相似的直接丢弃。
    private var lastUtteranceAt = 0L
    private var lastUtteranceText = ""

    /** 播放期检测到的连续人声块数，用于判定 barge-in。 */
    private var bargeBlocks = 0
    /** 轮次号：打断时自增；旧轮发现与当前不符就不再碰状态（2026-12-06 插话后卡 IDLE）。 */
    private val turnSeq = java.util.concurrent.atomic.AtomicInteger(0)
    // 2026-12-06 道友实测：隔壁房说话也被当成插话，一直循环打断。
    // 根因是两个：1) 只要 VAD 说「有人声」就算，不管多小；
    //            2) 3 帧=96ms 就判插话，一声碰响都能触发。
    // 改成双条件：响度过门限（近场）+ 持续时间够长（真说话）。
    // 阈值取 RMS 0.06 约等于「一米内正常说话」，远场/电视会低于这个值。
    private val bargeRmsThreshold = 0.06f
    private val bargeThreshold = 12   // 12 块 × 32ms ≈ 380ms，真人开口至少要这么久
    /** 收音期音量门限：低于这个值当背景噪声，不交给识别器（隔房/电视）。 */
    // 只挡真正的安静噪底（空调、远风扇）。设高会切断字间气口，反而让识别乱猜。
    private val listenRmsThreshold = 0.008f

    /** 正在播的回复文本（自听判据用）。 */
    @Volatile private var speakingText = ""
    // 2026-12-07：每轮用唯一 session key 避免网关串行排队（见 GatewayLlmStream），
    // 代价是丢服务端上下文 → 这里自己存最近两轮，拼进 prompt 补回连贯性。
    private val recentTurns = ArrayDeque<Pair<String, String>>()
    private var echoDropped = 0

    /**
     * 判断识别文本是不是「听到了自己的扬声器」。
     * 用最长公共子串：白话就是「识别结果里有一大段和正在说的话一模一样」。
     * 阈值 5 字：短于此容易把「好的」这种随机重合误杀。
     */
    private fun echoOverlap(recognized: String): Boolean {
        val ref = speakingText
        if (ref.isEmpty()) return false
        val r = recognized.replace(" ", "")
        if (r.length < 5) return false
        // 快速路径：整句被包含（识别器把整段当一句重新输出时最常见）
        if (ref.contains(r)) return true
        // 否则取 8 字片断探（音频线程，不能跑完整 LCS）
        val n = minOf(8, r.length)
        var i = 0
        while (i + n <= r.length) {
            if (ref.contains(r.substring(i, i + n))) return true
            i += n / 2
        }
        return false
    }

    private var partialCb: ((String) -> Unit)? = null
    private var utteranceCb: ((String) -> Unit)? = null
    private var hangupCb: (() -> Unit)? = null
    private var log: (String) -> Unit = {}

    /** 挂断关键词（道友 2026-12-07：说「再见/结束/挂断」应该散回太极球，而不是继续聊或关 App）。 */
    private val HANGUP_WORDS = arrayOf("再见", "挂了", "挂断", "拜拜", "退下", "不聊了", "结束吧", "关了吧")
    private fun isHangup(text: String): Boolean {
        val t = text.replace(" ", "")
        if (t.isEmpty()) return false
        // 必须很短，避免「再见识一下」这种误判；或整句就是告别词
        if (t.length > 12) return false
        return HANGUP_WORDS.any { t.contains(it) }
    }

    fun setOnHangup(cb: (() -> Unit)?) { hangupCb = cb }

    // ---------------- 状态 ----------------

    private fun setState(s: VoiceState) {
        val prev = state
        state = s
        if (prev != s) try { listener(s) } catch (_: Throwable) {}
    }

    override fun setStateListener(l: (VoiceState) -> Unit) {
        listener = l
        try { l(state) } catch (_: Throwable) {}
    }

    // ---------------- 生命周期 ----------------

    override fun start() {
        // 2026-12-07 修（道友实测：点停止后再点开始，一直提示「已停止听」）：
        // stop() 第一行把 stopped 置 true，但原代码**没有任何地方复位它**，
        // 于是 stop() 之后 start()/listen() 全被 `if (stopped) return` 挡死，永远起不来。
        // 这里必须先复位。
        stopped = false
        if (asr != null) return
        if (config.vadModelPath.isNotBlank()) {
            try {
                val f = File(config.vadModelPath)
                require(f.isFile) { "VAD 模型不存在：${f.absolutePath}" }
                vad = SileroVad(f.absolutePath, config.sampleRate)
            } catch (t: Throwable) {
                log("VAD 初始化失败（降级为无 VAD）：${t.message}")
                vad = null
            }
        }
        if (config.asrModelDir.isNotBlank()) {
            asr = StreamingAsr(config.asrModelDir, config.sampleRate, config.hotwordsFile)
        }
        if (asr == null) throw IllegalStateException("ASR 模型未配置，无法收音")
    }

    override fun stop() {
        stopped = true
        // 2026-12-22 S108b：挂断时把还在跑的这轮 LLM（可能是网关手机操作）也取消 + abort
        try { llmHandle?.cancel() } catch (_: Throwable) {}
        // 2026-12-09：先关麦克风（含采集线程 join），再置 mic=null。
        // 否则 AudioCapture.stop() 超时时采集回调可能仍持旧引用继续跑 onAudio，
        // 与下面 work 线程的 asr/vad release 撞车 → native use-after-free → 进程消失。
        val m = mic
        mic = null
        try { m?.stop() } catch (_: Throwable) {}
        // 2026-12-07 修（道友实测：停止后再开始，状态卡 LISTENING 但收不到音）：
        // 原来释放包在 work.execute 里异步跑，紧接着调 start() 时 asr 还是旧值→
        // start() 的 `if (asr != null) return` 提前返回，然后异步任务又把 asr 置 null，
        // 结果：引擎自认为已启动、界面显示 LISTENING，但 asr==null，onAudio 直接 return，永远收不到音。
        // 修法：work 是单线程队列，排一个同步释放任务进去，并让 start() 等它做完（见 start）。
        work.execute {
            // 2026-12-08：释放 asr/vad 也持 asrLock，与 onAudio 的「使用」互斥。
            // 并把 asr/vad 先置 null 再 release，即使回调掠过也拿不到旧指针。
            synchronized(asrLock) {
                val oldAsr = asr; val oldVad = vad
                asr = null
                vad = null
                try { oldAsr?.release() } catch (_: Throwable) {}
                try { oldVad?.release() } catch (_: Throwable) {}
            }
            if (ttsReady) { try { tts.release() } catch (_: Throwable) {}; ttsReady = false }
        }
        // 排队后同步等它完成（work 是单线程，submit 一个空任务即可等到前面全部完成）
        try { work.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
    }

    /** 2026-12-09：彻底销毁——停掉工作线程池，否则每次 destroy 只置 null 会泄漏线程/句柄。 */
    fun close() {
        try { stop() } catch (_: Throwable) {}
        try { work.shutdownNow() } catch (_: Throwable) {}
    }

    override fun listen() {
        if (stopped) return
        if (mic?.isRunning == true) { setState(VoiceState.LISTENING); return }
        if (asr == null) { log("还没准备好，先调 start()"); return }

        val cap = AudioCapture(
            appContext = ctx.applicationContext,
            sampleRate = config.sampleRate,
            blockFrames = 512,
            onSamples = { samples -> onAudio(samples) },
            onError = { e -> log("麦克风错误：${e.message}") },
            enableAec = true
        )
        mic = cap
        cap.start()
        // 2026-12-06 道友实测定案：**打断是真的**——他主动说话造成的，不是自听。
        // 说明这台机的 VOICE_COMMUNICATION 采集通路确实带了回声消除（厂商 HAL lib_hiecho），
        // 系统 AcousticEchoCanceler API 报告不可用，但 HAL 层在实际干活。
        // 所以我上一版「 播放期丢样本」的判断是错的，把可用功能白丢了。改回不丢样本。
        dropWhileSpeaking.set(false)
        log("采集启动：系统回声消除 API=${if (cap.aecEnabled) "已启用" else "未提供"}；说话期间也能听（可插话）")
        setState(VoiceState.LISTENING)
    }

    // ---------------- 音频处理 ----------------

    private fun onAudio(samples: FloatArray) {
        // 2026-12-08：整段持 asrLock，与 stop() 里的 release 互斥，杜绝 use-after-free。
        synchronized(asrLock) {
        val a = asr ?: return

        // AEC 不可用时的兜底：播放期间整体丢样本（等同 C 阶段，插话无效）
        if (dropWhileSpeaking.get() && (speaking.get() || System.currentTimeMillis() < muteUntil)) return

        // 2026-12-06 道友实测：识别出「你现在这个吗」这种莫名其妙的句子。
        // 根因是我上版把小声块**换成全零**再喂给识别器——音频被剪得支离破碎，
        // 识别器只好乱猜。正确做法：低于门限的块**整块跳过**，不喂也不清零。
        // 识别器只处理真正的语音段，尾巴自然不会接错。
        val curRms = rmsOf(samples)
        if (!speaking.get() && curRms < listenRmsThreshold) {
            bargeBlocks = 0
            // 2026-12-07 道友实测「说完还在识别、识别很卡」，根因就在这里：
            // 上一版把低音量块**整块 return 丢弃**，识别器收不到静音帧 → 永远判不出句尾 →
            // 一直识别 + 只能等 2.5s 停滞兜底。
            // 正确做法：低音量块**照样喂给识别器**（它需要静音才能判 endpoint），
            // 只是不参与「说话/插话」判断。而且要判一次 endpoint，静音命中就切句。
            val epSilent = a.accept(samples)
            if (epSilent && inUtterance) {
                // 静音段命中句尾：走和下方一致的切句+判重+提交逻辑
                commitUtterance(a)
            }
            return
        }

        val endpoint = a.accept(samples)
        val text = a.currentText()
        val hasSpeech = try { vad?.accept(samples) ?: false } catch (_: Throwable) { false }


        // 2026-12-06 道友实测：卡在「在说话」十几秒后无任何回答。
        // 根因：LLM 还在想的时候 speaking=true，而 speakingText 是空的（要 onDone 才赋值），
        //   echoOverlap 永远 false → 任何声音都算插话 → 本轮作废 → 永远等不到回答。
        // 修法：只有 TTS **真的开口以后**才允许打断。思考期绝不打断。
        if (speaking.get() && !dropWhileSpeaking.get() && ttsAudible.get()) {
            // 自听保护（2026-12-06）：采集通路的回声消除若无效，会把正在播的回复听成输入。
            // 判据：识别文本与正在播的回复有长串公共子串 → 判为自听，丢弃本句。
            if (text.length >= 6 && echoOverlap(text)) {
                echoDropped++
                if (echoDropped <= 2) log("丢弃自听片段：${text.take(20)}")
                try { asr?.reset() } catch (_: Throwable) {}
                inUtterance = false
                bargeBlocks = 0
                return
            }
            if (hasSpeech) {
                // 响度不够就不算插话：隔壁房/电视/远处噪音都在这一步被挡掉
                val rms = rmsOf(samples)
                if (rms < bargeRmsThreshold) {
                    // 不够响：不累计，但也不清零（避免说了半句被一个静音帧打断）
                    if (bargeBlocks > 0) bargeBlocks = (bargeBlocks - 1).coerceAtLeast(0)
                } else {
                    bargeBlocks++
                    if (bargeBlocks >= bargeThreshold) {
                        bargeBlocks = 0
                        log("检测到插话（响度 ${String.format("%.3f", rms)}），打断")
                        work.execute { doBargeIn() }
                    }
                }
            } else {
                bargeBlocks = 0
            }
        }

        if (text.isNotEmpty()) {
            inUtterance = true
            // 文本变了就刷新时间戳；界面只推变化，避免重复刷同一串
            if (text != lastPartialText) {
                lastPartialText = text
                lastTextChangeAt = System.currentTimeMillis()
            }
            onPartial(text)
        }

        // 停滞兜底（2026-12-07）：模型 endpoint 判不出句尾时，靠「文本 2.5s 没新增」强制切句。
        // 这是解决「说完了还一直在识别」的关键——不再完全依赖模型的静音判定。
        val stalled = inUtterance && text.isNotEmpty() &&
            lastTextChangeAt > 0 && System.currentTimeMillis() - lastTextChangeAt >= 2500L
        if ((endpoint && inUtterance) || (stalled && inUtterance)) {
            commitUtterance(a)
        }
        } // end synchronized(asrLock)
    }

    /**
     * 提交一句话：取最终文本、清界面、判重、触发一轮 LLM。
     * 2026-12-07 抽出：静音段命中 endpoint 和正常 endpoint/停滞兜底都要走这里，避免两份逻辑漂移。
     */
    private fun commitUtterance(a: StreamingAsr) {
        if (!inUtterance) return
        inUtterance = false
        lastPartialText = ""
        lastTextChangeAt = 0L
        try { vad?.reset() } catch (_: Throwable) {}
        val finalText = a.finishUtterance().trim()
        onPartial("")
        val noiseOnes = setOf("唉", "哎", "啊", "呃", "嗯", "哦", "噢", "诶", "嘿", "哈")
        val now = System.currentTimeMillis()
        val tooSoon = now - lastUtteranceAt < 1500L
        val similar = finalText.isNotEmpty() && lastUtteranceText.isNotEmpty() &&
            (finalText == lastUtteranceText || shareHead(finalText, lastUtteranceText))
        if (finalText.length <= 1 && finalText in noiseOnes) log("忽略语气词：$finalText")
        else if (finalText.isEmpty()) { /* 空 */ }
        else if (tooSoon && similar) log("丢弃重复句：$finalText")
        else {
            lastUtteranceAt = now
            lastUtteranceText = finalText
            onUtterance(finalText)
        }
    }

    /** 用户插话：停 TTS、复位状态、开始听用户说。必须在工作线程跑。 */
    private fun doBargeIn() {
        // 2026-12-06 道友实测：插话后界面停在 IDLE、再说话没反应。
        // 根因：打断只 setState(LISTENING)，但旧 runTurn 还在跑，
        // tts.speak 抛 InterruptedException 后照样走到 finishSpeaking()，把状态踩回 IDLE。
        // 所以打断必须「作废旧轮」，旧轮收尾时发现序号不符就不再碰状态。
        turnSeq.incrementAndGet()
        speaking.set(false)
        ttsAudible.set(false)
        speakingText = ""
        bargeBlocks = 0
        inUtterance = false
        muteUntil = 0L   // 打断后用户正在说，不能留任何屏蔽窗口
        try { if (ttsReady) tts.stop() } catch (_: Throwable) {}
        // 注意：不 reset ASR。插话的这段音频已经被识别器吃进去了，
        // reset 会把用户刚说的话一起扔掉。
        setState(VoiceState.INTERRUPTED)
        setState(VoiceState.LISTENING)
    }

    /** 两句开头是否高度重合（ASR 把同一句识别成两个近似版本时用来判重）。 */
    private fun shareHead(a: String, b: String): Boolean {
        val n = minOf(a.length, b.length)
        if (n < 3) return false
        var same = 0
        for (i in 0 until n) { if (a[i] == b[i]) same++ else break }
        return same >= n - 1 && same >= 3
    }

    /** 一块音频的 RMS 响度（0~1，静音≈0）。用作近场/远场区分。 */
    private fun rmsOf(a: FloatArray): Float {
        if (a.isEmpty()) return 0f
        var sum = 0.0
        for (v in a) sum += v.toDouble() * v
        return kotlin.math.sqrt(sum / a.size).toFloat()
    }

    private fun onPartial(t: String) { try { partialCb?.invoke(t) } catch (_: Throwable) {} }

    private fun onUtterance(text: String) {
        // 挂断词：不送 LLM，直接通知宿主散回太极球
        if (isHangup(text)) {
            log("识别到告别词「$text」，挂断")
            turnSeq.incrementAndGet()
            try { llmHandle?.cancel() } catch (_: Throwable) {}
            speaking.set(false)
            ttsAudible.set(false)
            try { if (ttsReady) tts.stop() } catch (_: Throwable) {}
            try { hangupCb?.invoke() } catch (_: Throwable) {}
            return
        }
        try { utteranceCb?.invoke(text) } catch (_: Throwable) {}
        // 2026-12-06 道友实测：每说一句都新开一轮，旧的还挂在 readLine 上等网关，
        // 几轮同时挂着 = 日志里好几条「已等 45 秒」，永远等不到回答。
        // 规则：新一句就是新话题，上一轮立刻作废 + 取消请求。
        turnSeq.incrementAndGet()
        try { llmHandle?.cancel() } catch (_: Throwable) {}
        dropWhileSpeaking.set(false)
        muteUntil = 0L
        speaking.set(false)
        ttsAudible.set(false)
        setState(VoiceState.PROCESSING)
        work.execute { runTurn(text) }
    }

    // ---------------- 对话 ----------------

    private fun runTurn(userText: String) {
        val myTurn = turnSeq.incrementAndGet()
        if (!ttsReady) {
            ttsReady = tts.init()
            log("TTS 引擎：${tts.name} 就绪=${if (ttsReady) "是" else "否"}")
        }
        val sb = StringBuilder()
        var spoken = 0              // 已经交给 TTS 的字符下标
        speaking.set(true)
        bargeBlocks = 0
        echoDropped = 0
        // 2026-12-06 道友实测：日志卡在「在说话」但全程无出声、无 LLM 返回。
        // 根因：这里一进来就 setState(SPEAKING)，而 LLM 还没回任何东西，
        // 界面因此误导——看着像「已经开口了但没声音」，实际是「还在等模型」。
        // 正确顺序：PROCESSING（在想）→ 收到第一段文字 → SPEAKING（在说话）。
        setState(VoiceState.PROCESSING)
        log("问你：${userText.take(30)}，已发给主 App，等回话…")
        // 2026-12-06 道友实测：界面上「已等 69s」仍无回复，插件这边却没有任何交代。
        // 这里加一个整轮看门狗：超过 45 秒还停在「在想」，就在日志里明说是「主 App 慢」，
        // 不让用户对着一个不动的界面猜。到 120 秒直接放弃这一轮回到收音。
        val turnStart = System.currentTimeMillis()
        Thread({
            while (myTurn == turnSeq.get() && state == VoiceState.PROCESSING) {
                Thread.sleep(5000)
                val waited = (System.currentTimeMillis() - turnStart) / 1000
                if (myTurn != turnSeq.get()) return@Thread
                if (waited == 45L) log("已经等了 45 秒，主 App 那边还在想（模型慢，不是插件卡住）")
                if (waited >= 120L) {
                    if (myTurn == turnSeq.get()) {
                        log("等了 120 秒仍无回复，放弃这一轮")
                        try { llmHandle?.cancel() } catch (_: Throwable) {}
                        finishSpeaking()
                    }
                    return@Thread
                }
            }
        }, "turn-watchdog").start()
        val promptWithHistory = buildString {
            // 2026-12-17 s56：本地模型（keepsOwnHistory=true）自己的 native 历史里
            // 已经有完整的 user/assistant 轮次，再拼「对方：…你：…」纯文本前缀只会变成
            // 第二套历史 → 称呼错乱、记忆串台。只有不自带历史的链路（网关）才拼这段。
            if (!llm.keepsOwnHistory && recentTurns.isNotEmpty()) {
                append("（前面对话）\n")
                recentTurns.forEach { (u, a) -> append("对方：").append(u).append("\n你：").append(a).append("\n") }
                append("（以上是之前的对话，请自然地接着聊）\n\n")
            }
            append(userText)
        }
        // 2026-12-07 道友报「回复要十秒、两个声音叠在一起」。根因：「等整个回复生成完再一次性 speak」。
        // 改成**边收边按句播**：LLM 每吐出一句就马上交给 TTS，第一声延迟从「整段生成完」降到「第一句生成完」。
        // TTS 串行播放用独立队列（speakQ），不会两句叠在一起。
        val sentTerm = charArrayOf('。', '！', '？', '\n', '；', '…', '，')
        fun flushSentence(force: Boolean) {
            val pending = sb.substring(spoken)
            if (pending.isBlank()) return
            // 找最后一个句末/顿号位置断句；force 时全部吐出（onDone 尾部）
            var cut = -1
            if (!force) {
                for (i in pending.length - 1 downTo 0) {
                    if (pending[i] in sentTerm) { cut = i; break }
                }
                if (cut < 0 && pending.length < 18) return   // 没断点且还短，等更多
                if (cut < 0) cut = pending.length - 1          // 没标点但够长，硬切
            } else cut = pending.length - 1
            val piece = pending.substring(0, cut + 1).trim()
            spoken += cut + 1
            if (piece.isEmpty()) return
            enqueueSpeak(myTurn, piece)
        }
        llmHandle = llm.send(
            promptWithHistory,
            onChunk = { c ->
                if (sb.isEmpty()) {
                    log("模型开口了，边收边播")
                    setState(VoiceState.SPEAKING)
                }
                sb.append(c)
                speakingText = sb.toString()   // 边收边更新台词参照，供自听过滤（流式下否则 echoOverlap 拿不到参照）
                flushSentence(false)
            },
            onDone = {
                if (myTurn != turnSeq.get()) { log("本轮已作废（被插话），丢弃回复"); return@send }
                flushSentence(true)   // 尾部剩余一次性发出
                val reply = sb.toString()
                log("回答收到，${reply.length} 字")
                if (reply.isNotBlank()) {
                    recentTurns.addLast(userText to reply)
                    while (recentTurns.size > 60) recentTurns.removeFirst()
                    speakingText = reply
                } else log("模型回了空内容")                // 所有句子已入队；speakQ 播完最后一 句后自己 finishSpeaking（见 enqueueSpeak）
                markSpeakEnd(myTurn)
            },
            onError = { e ->
                log("LLM 错误：${e.javaClass.simpleName} ${e.message}")
                if (myTurn == turnSeq.get()) finishSpeaking()
                else log("旧轮错误（已被插话替代），忽略")
            }
        )
    }

    // ---------------- 边收边播（句级 TTS 队列） ----------------
    // 专一播放执行器：保证同一时刻只有一句在出声，多句排队不叠加。
    private val speakQ = Executors.newSingleThreadExecutor { r -> Thread(r, "voice-speak") }
    private val speakPending = java.util.concurrent.atomic.AtomicInteger(0)

    private fun enqueueSpeak(myTurn: Int, text: String) {
        speakPending.incrementAndGet()
        // 2026-12-12（道友：要带感情的语音）：声音参数在这一句**入队时**就定下，
        // 不能在 worker 里改 —— 队列里可能排着好几句，最后入队那向的情绪会把前几句一起改了。
        // 2026-12-12：情绪不再让模型标（那会在句首多出一个字），改为引擎按标点/关键词自己判断。
        // stripTag 仍保留为兜底：万一模型自己吐出 [emotion:xxx] 也不会念出来。
        val stripped = EmotionMap.stripTag(text)
        val body = stripped.second
        val emotion = if (stripped.first != Emotion.NEUTRAL) stripped.first else EmotionMap.guess(body)
        val vp = if (config.emotionVoice) EmotionMap.params(emotion) else VoiceParams(config.fixedSpeaker, 1.0f)
        // 2026-12-12（道友：“一句话有男声有女声”）：情绪先只调语速，**音色不随句变**。
        // 根因：每句一个情绪→一句一个 speaker，加上多说话人模型音域差异大，听感就是“忽男忽女”。
        // 改法：emotionVoice 模式下，一句轮内锁定同一个 speaker（取第一句算出的），
        //       只让语速随情绪走 —— “语气起伏”仍在，“换人”消失。
        //       想换声音就让用户用 UI 的“嗓音A/B/C”，那是明确意图。
        // 一轮内以**第一句算出的 speaker** 为准：后面分句的 want 可能因情绪不同而变化，
        // 但我们只采纳首个，避免一句里跳音色。
        val lockSp = if (config.emotionVoice) turnSpeaker(myTurn, vp.speaker) else vp.speaker
        speakQ.execute {
            try {
                if (myTurn != turnSeq.get()) return@execute   // 已被插话，丢弃
                if (!ttsReady) { ttsReady = tts.init() }
                if (!ttsReady) return@execute
                // 音色：锁本轮的 speaker；语速/响度：跟情绪（2026-12-12 s35 去掉硬插静音）
                try { tts.setSpeaker(lockSp) } catch (_: Throwable) {}
                try { tts.setSpeed(vp.speed) } catch (_: Throwable) {}
                try { tts.setVolumeScale(vp.gain) } catch (_: Throwable) {}
                // 句前/句尾静音：sherpa 引擎专有能力（系统 TTS 的引擎无此项，用接口可选项表示）。
                if (emotion != Emotion.NEUTRAL) log("情绪：${emotion.label}（语速 ${vp.speed} 响度 ${vp.gain}）")
                ttsAudible.set(true)
                try { tts.speak(body) } catch (_: Throwable) {}
                ttsAudible.set(false)
            } finally {
                speakPending.decrementAndGet()
                maybeFinishAfterSpeak(myTurn)
            }
        }
    }

    /**
     * 2026-12-12：一轮（一次提问到回答完）内锁定同一说话人。
     * 第一个入队分句的 speaker 定为本轮音色，后续分句一律用它 —— 但语速仍各自按情绪调。
     * 新一轮（turnSeq 变了）自然重置。
     */
    @Volatile private var speakerTurn = -1
    @Volatile private var speakerIdThisTurn = -1
    private fun turnSpeaker(myTurn: Int, want: Int): Int {
        // want = -1 表示“跟随 UI 设置”→ 直接返回 -1，交给帧擎用 normalizedSpeaker() 解析。
        if (want < 0) return -1
        if (speakerTurn != myTurn) {
            speakerTurn = myTurn
            speakerIdThisTurn = want
        }
        return speakerIdThisTurn
    }

    @Volatile private var speakEndMarked = 0
    private fun markSpeakEnd(myTurn: Int) { speakEndMarked = myTurn }

    /** 当已入队结束标记、且队列播空、且没被插话 → 收尾回 IDLE。 */
    private fun maybeFinishAfterSpeak(myTurn: Int) {
        if (myTurn != turnSeq.get()) return
        if (speakEndMarked == myTurn && speakPending.get() == 0) {
            speakEndMarked = 0
            work.execute { if (myTurn == turnSeq.get()) finishSpeaking() }
        }
    }

    /** 播放结束（或被 LLM 错误终止）：解除屏蔽、清识别残留、回 IDLE。 */
    private fun finishSpeaking() {
        muteUntil = System.currentTimeMillis() + tailAfterSpeakMs
        speaking.set(false)
        ttsAudible.set(false)
        bargeBlocks = 0
        inUtterance = false
        speakingText = ""
        try { asr?.reset() } catch (_: Throwable) {}
        try { vad?.reset() } catch (_: Throwable) {}
        if (!stopped) setState(VoiceState.IDLE)
    }

    override fun speak(text: String) {
        work.execute {
            if (!ttsReady) ttsReady = tts.init()
            speaking.set(true)
            bargeBlocks = 0
            setState(VoiceState.SPEAKING)
            try { tts.speak(text) } catch (_: Throwable) {}
            finishSpeaking()
        }
    }

    /**
     * 2026-12-12（道友：要带感情的语音）：从 UI 切音色。
     * @param id >=0 锁定该说话人；-2 = 解锁，交给情绪自动分配
     * 只改引擎字段，不重建模型，下一句生效。`tts` 是 lazy，未初始化时直接跳过
     * （下次 speak 时 enqueueSpeak 会按情绪设一次，所以不会丢设置）。
     */
    fun setTtsVoice(id: Int) {
        if (!ttsReady) return
        try {
            if (id >= 0) {
                tts.setSpeaker(id)
                tts.setSpeed(1.0f)
                log("音色锁定为 $id")
            } else {
                log("音色恢复为跟随情绪")
            }
        } catch (t: Throwable) {
            Log.w("VoiceEngine", "切音色失败: ${t.message}")
        }
    }

    override fun interrupt() {
        speaking.set(false)
        speakingText = ""
        try { if (ttsReady) tts.stop() } catch (_: Throwable) {}
        muteUntil = System.currentTimeMillis() + tailAfterSpeakMs
        bargeBlocks = 0
        inUtterance = false
        work.execute {
            try { asr?.reset() } catch (_: Throwable) {}
            try { vad?.reset() } catch (_: Throwable) {}
        }
        setState(VoiceState.INTERRUPTED)
        if (!stopped) setState(VoiceState.LISTENING)
    }

    // ---------------- 宿主扩展口 ----------------

    fun setOnUtterance(cb: (String) -> Unit) { utteranceCb = cb }
    fun setOnPartial(cb: (String) -> Unit) { partialCb = cb }
    fun setOnLog(cb: (String) -> Unit) { log = cb }

    val ttsName: String get() = tts.name

    /** AEC 当前是否生效（自检面板显示用）。 */
    val aecOn: Boolean get() = mic?.aecEnabled ?: false
}

package com.xundao.yongwuzhijing

import android.app.Application
import android.content.Context

class YwzjApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashCatcher.init(this)
        CrashCatcher.install(this)
        // 2026-12-09 s27：彻底关闭 xcrash，验证「人物消失」是不是它导致。
        // 线索：s24（无 xcrash）有人物但会闪退；s25/s26（有 xcrash）不闪退但人物空白，
        // 且 s26 日志证明 canvas=100x150/opacity=1/渲染循环已跑 —— 画不出来，高度指向
        // xcrash native handler 拦了 GPU 驱动的良性 SIGSEGV（GPU 用它探测可写内存），
        // 导致 WebGL 静默失效。
        // 本版先不装 xcrash（只留 CrashCatcher 抓 Java 崩）。若人物回来 → 坐实，
        // 下一版换不干扰 GPU 的崩溃捕获（如只在 Java 层 + 自己写轻量 native hook 或换方案）。
        // initXCrash()
        // 仍需在启动时转写「上次崩溃摘要」（不依赖 xcrash 本身）
        dumpPrevCrash(this)
        CrashCatcher.stage("YwzjApp.onCreate")
        Diag.step(this, "YwzjApp.onCreate（进程起来）")
        Boot.trace(this, "App 启动 v" + NativeBridge.VERSION)
        GatewayLauncher.wireDiag(this)
        // 知识库预热（后台，不阻塞首屏）
        Thread({
            try { Knowledge.ensure(this) } catch (_: Throwable) {}
        }, "kb-warm").start()
        // 2026-12-08：语音模型预热（后台拷 141MB 模型，不建引擎不吃内存）。
        // 延迟 8 秒，避开启动瞬间网关/首屏的内存峰值，避免互相抢。
        Thread({
            try { Thread.sleep(8_000) } catch (_: Throwable) {}
            try { VoiceController.prewarm(this) } catch (_: Throwable) {}
        }, "voice-prewarm-defer").start()
        // 2026-12-08：内存守卫（道友实测「聊着聊着闪退」）。
        // 原因：语音引擎（141MB 模型 + onnx）+ 3D + 对话上下文，聊久了 RSS 涨到被 LMK 杀。
        // 这里每 20s 把 RSS/系统可用内存记进 gateway.log，闪退前一秒的数据就留下了；
        // 超过危险线时主动调 VoiceController 释放 TTS 缓存（非致命降载）。
        startMemGuard()
    }

    private fun initXCrash() {
        try {
            val dir = java.io.File(filesDir, "xcrash")
            dir.mkdirs()
            val cfg = xcrash.XCrash.InitParameters()
            cfg.setLogDir(dir.absolutePath)
            cfg.setAppVersion(NativeBridge.VERSION)
            cfg.setJavaLogCountMax(3)
            cfg.setNativeLogCountMax(5)
            cfg.setNativeRethrow(true)
            cfg.setJavaRethrow(true)
            cfg.setNativeDumpFds(false)
            cfg.setNativeDumpNetwork(false)
            cfg.setNativeDumpAllThreads(false)
            xcrash.XCrash.init(this, cfg)
            Diag.step(this, "xcrash 就绪 dir=" + dir.absolutePath)
        } catch (t: Throwable) {
            Diag.step(this, "xcrash 初始化失败: " + t.javaClass.simpleName + " " + t.message)
        }
    }

    /** 启动时把上次崩溃日志（如果有）转写进 gateway.log（不依赖 xcrash 是否启用）。 */
    private fun dumpPrevCrash(ctx: Context) {
        try {
            val dir = java.io.File(ctx.filesDir, "xcrash")
            val logs = dir.listFiles { f -> f.isFile && !f.name.startsWith(".") }
            if (logs != null && logs.isNotEmpty()) {
                logs.sortedByDescending { it.lastModified() }.take(3).forEach { f ->
                    val isText = f.name.endsWith(".txt")
                    if (!isText) {
                        Diag.step(ctx, "上次 native 崩渡文件: " + f.name + " (" + f.length() + "B)")
                        return@forEach
                    }
                    val txt = try { f.readText() } catch (_: Throwable) { "" }
                    if (txt.isNotBlank()) {
                        val head = txt.lineSequence().take(60).joinToString("\n")
                        Diag.step(ctx, "===== 上次崩溃 [" + f.name + "] =====\n" + head)
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    private fun startMemGuard() {
        Thread({
            while (true) {
                try {
                    Thread.sleep(20_000)
                    val rs = android.os.Debug.MemoryInfo()
                    android.os.Debug.getMemoryInfo(rs)
                    val pssMb = rs.totalPss / 1024
                    val sysAvail = availMemMb()
                    Diag.step(this, "memguard pss=${pssMb}MB sysAvail=${sysAvail}MB")
                    // 2026-12-08：先只取证不降载。聊着聊着闪退很可能是 native/系统内存被 LMK 杀，
                    // 降低前必须先用几轮 PSS 日志确认阈值（不看数据乱释放会把功能改坏），
                    // 所以 trimMemory 暂不调。
                } catch (_: Throwable) { }
            }
        }, "mem-guard").start()
    }

    private fun availMemMb(): Int = try {
        var kb = -1L
        java.io.File("/proc/meminfo").forEachLine { ln ->
            if (ln.startsWith("MemAvailable")) {
                val m = Regex("(\\d+)").find(ln); if (m != null) kb = m.groupValues[1].toLong()
            }
        }
        if (kb < 0) -1 else (kb / 1024).toInt()
    } catch (_: Throwable) { -1 }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Diag.step(this, "onTrimMemory level=$level")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Diag.step(this, "onLowMemory")
    }
}

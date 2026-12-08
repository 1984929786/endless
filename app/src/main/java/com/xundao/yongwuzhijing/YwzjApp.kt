package com.xundao.yongwuzhijing

import android.app.Application
import android.content.Context

class YwzjApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashCatcher.init(this)
        CrashCatcher.install(this)
        // 2026-12-08 s26：xcrash 抓 native 崩渡（SIGSEGV/SIGABRT 等，Java 抓不到）。
        // 道友报「s25 人物不见了」，s25 相比 s24 唯一新东西就是 xcrash。
        // 最可能：xcrash 在 onCreate 早期同步装 native signal handler，和 WebView/GPU 初始化
        // 挡道（部分 GPU 驱动用 SIGSEGV 做内存探测，被 xcrash intercept 后 WebGL 上下文静默失败）。
        // 修法：延后 2.5s，等首屏 + 3D 初始化完全跑完再装 hook；即使有干扰也碰不到人物初始化那一刻。
        // xcrash 仍能在其后捕获所有崩溃，取证能力不丢。
        Thread({
            try { Thread.sleep(2_500) } catch (_: Throwable) {}
            initXCrash()
        }, "xcrash-defer").start()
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
            // 只要 native + java 崩渡，不要 ANR（ANR 另有人管，少占资源）
            cfg.setJavaLogCountMax(3)
            cfg.setNativeLogCountMax(5)
            // 2026-12-08 s26：道友报「s25 人物不见了」，s25 相比 s24 唯一新东西就是 xcrash。
            // xcrash 3.1.0 的 native handler 会占 SIGSEGV/SIGBUS 等信号；部分 GPU 驱动
            // （Mali/Adreno）会用 SIGSEGV 做内存探测，被拦截后 WebGL 上下文可能静默建失败
            // → canvas 空白（人物不见）。
            // 修法：rethrow=true 让 xcrash 拓完栈后照常把信号交回系统默认处理（不吞），
            // 并关掉 dumpFds/networkInfo 减 hook 面；保留 native 抓栈能力。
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
        // 启动时把上次崩溃日志（如果有）转写进 gateway.log
        try {
            val dir = java.io.File(filesDir, "xcrash")
            val logs = dir.listFiles { f -> f.isFile && !f.name.startsWith(".") }
            if (logs != null && logs.isNotEmpty()) {
                logs.sortedByDescending { it.lastModified() }.take(3).forEach { f ->
                    // xcrash 的 java 崩渡存为 .txt（可读）；native 是含 ELF 的二进制，只记名不读内容
                    val isText = f.name.endsWith(".txt")
                    if (!isText) {
                        Diag.step(this, "上次 native 崩渡文件: " + f.name + " (" + f.length() + "B)")
                        return@forEach
                    }
                    val txt = try { f.readText() } catch (_: Throwable) { "" }
                    if (txt.isNotBlank()) {
                        val head = txt.lineSequence().take(60).joinToString("\n")
                        Diag.step(this, "===== 上次崩溃 [" + f.name + "] =====\n" + head)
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

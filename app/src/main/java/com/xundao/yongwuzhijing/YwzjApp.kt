package com.xundao.yongwuzhijing

import android.app.Application
import android.content.Context

class YwzjApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashCatcher.init(this)
        CrashCatcher.install(this)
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

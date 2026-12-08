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
    }
}

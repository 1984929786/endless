package com.xundao.yongwuzhijing

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机自启（2026-12-05）
 *
 * 缘起：manifest 里申请了 RECEIVE_BOOT_COMPLETED，但全仓库没有任何接收器用它。
 * 权限申请了却没人用 = 手机重启后网关永远不会自己起来。
 *
 * 只做一件事：系统开机完成 → 把网关前台服务拉起来。
 * 不在这里启动网关进程本身，交给 GatewayService，保持单一入口。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val a = intent.action ?: return
        if (a != Intent.ACTION_BOOT_COMPLETED &&
            a != "android.intent.action.QUICKBOOT_POWERON" &&
            a != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        try {
            Boot.trace(ctx, "开机/更新后拉起网关服务: " + a)
            GatewayService.start(ctx)
            FloatOverlay.startIfPermitted(ctx)
        } catch (t: Throwable) {
            Boot.trace(ctx, "开机自启失败: " + t.message)
        }
    }
}

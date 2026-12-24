package com.xundao.yongwuzhijing

/**
 * 2026-12-22 S105：运行时权限（通知 / 麦克风）请求器。
 * NativeBridge 只有 applicationContext，弹不了运行时授权，由 MainActivity 装进来。
 * kind: "notif" | "mic" | "contacts"
 */
object PermAsk {
    @Volatile var request: ((String) -> Unit)? = null
}

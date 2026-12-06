package com.xundao.voice.core

/**
 * 桌宠语音状态机。
 * IDLE → LISTENING → PROCESSING → SPEAKING → IDLE，
 * 任何非 IDLE 状态下用户插话 → INTERRUPTED → LISTENING。
 */
enum class VoiceState {
    IDLE,
    LISTENING,
    PROCESSING,
    SPEAKING,
    INTERRUPTED;

    /** 界面直接显示这个，不要直接把 enum 名字喷上去（2026-12-06 道友：看不到）。 */
    val cn: String
        get() = when (this) {
            IDLE -> "空闲"
            LISTENING -> "在听你说"
            PROCESSING -> "在想…"
            SPEAKING -> "在说话"
            INTERRUPTED -> "被打断了"
        }
}

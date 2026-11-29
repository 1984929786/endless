package com.xundao.yongwuzhijing

/**
 * 阶段标记：轻量线程安全计数器
 */
object Stage {
    @Volatile private var count = 0

    fun next(): Int = synchronized(this) { return ++count }
}

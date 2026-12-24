package com.xundao.yongwuzhijing

import android.content.Context
import java.io.File
import java.util.Locale

/**
 * 2026-12-24 S130：把语音/ASR 听错的人名，对到「学过的真名」（VoiceController.learnName 写的
 * filesDir/voice/names.txt：纠正过 / 成功发过的联系人名）。不需要通讯录权限。
 *
 * 借鉴 Freefall「只做精确身份匹配，不猜」：这里也只在**唯一最佳**且足够像时才替换，
 * 有两个并列的候选就返回 null（交给上层问用户），绝不瞎猜一个发错人。
 *
 * 中文相似度用拼音比（android.icu Transliterator Han-Latin），
 * 例如「布布一/布布宜」→ bubuyi，跟「布衣」→ buyi 相似度 0.67，能对上。
 */
object ContactMatch {
    private var cacheAt = 0L
    private var cache: List<String> = emptyList()
    private val TTL = 30_000L

    private fun namesFile(ctx: Context) = File(ctx.filesDir, "voice/names.txt")

    fun names(ctx: Context): List<String> {
        val now = System.currentTimeMillis()
        if (now - cacheAt < TTL) return cache
        val out = ArrayList<String>()
        try {
            val f = namesFile(ctx)
            if (f.exists()) {
                f.forEachLine { ln ->
                    val n = ln.trim()
                    if (n.length in 1..20 && !out.contains(n)) out.add(n)
                }
            }
        } catch (_: Throwable) {}
        cache = out
        cacheAt = now
        return out
    }

    /** 记一个真名（纠正/发送成功时调用），并让缓存下次失效。 */
    fun learn(ctx: Context, name: String) {
        try {
            val n = name.trim()
            if (n.isEmpty() || n.length > 10) return
            val f = namesFile(ctx)
            f.parentFile?.mkdirs()
            val old = if (f.exists()) f.readText() else ""
            if (!old.lines().any { it.trim() == n }) {
                f.appendText((if (old.isEmpty() || old.endsWith("\n")) "" else "\n") + n + "\n")
            }
            cacheAt = 0L
        } catch (_: Throwable) {}
    }

    /** ASR 听到的名字 → 学过的真名；不确定就原样返回。 */
    fun resolve(ctx: Context, spoken: String): String {
        val q = spoken.trim()
        if (q.isEmpty()) return q
        val list = names(ctx)
        if (list.isEmpty()) return q
        if (list.any { it.equals(q, true) }) return list.first { it.equals(q, true) }

        val qp = py(q)
        val qr = q.filter { it.isLetterOrDigit() }
        var best: String? = null
        var bestScore = 0.0
        var second = 0.0
        for (n in list) {
            val np = py(n)
            val nr = n.filter { it.isLetterOrDigit() }
            var s = sim(qp, np)
            s = maxOf(s, sim(qr, nr))
            if (s > bestScore) { second = bestScore; bestScore = s; best = n }
            else if (s > second) second = s
        }
        // 阈值：>=0.6 且对第二名有明显优势（>=0.12），否则不猜
        return if (best != null && bestScore >= 0.6 && bestScore - second >= 0.12) best else q
    }

    private fun py(s: String): String = try {
        val t = android.icu.text.Transliterator.getInstance("Han-Latin")
        val out = t.transliterate(s).lowercase(Locale.ROOT)
        out.replace(Regex("[^a-z]"), "")
    } catch (_: Throwable) { s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") }

    private fun sim(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val d = editDist(a, b)
        return 1.0 - d.toDouble() / maxOf(a.length, b.length)
    }

    private fun editDist(a: String, b: String): Int {
        val m = a.length; val n = b.length
        var prev = IntArray(n + 1) { it }
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[n]
    }
}

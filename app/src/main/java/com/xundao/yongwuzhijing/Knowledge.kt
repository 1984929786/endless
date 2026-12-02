package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * 随身知识库：OpenClaw 全部文档 + 技能说明打包在 assets/kb/docs.bin.gz
 *
 * 为什么要它：用户手上的 App 按快照版本说话。问「XX 怎么配」时，我对着随身文档回答，
 * 而不是拿旧记忆编。网关的真配置在宿主机，App 里只有面板——所以把说明书一起带着。
 *
 * 检索：关键词打分（标题命中 > 正文命中，覆盖度加权），零依赖、毫秒级、离线可用。
 */
object Knowledge {

    /** 轻量条目：只带标题与路径，正文命中后再解压 */
    class Entry(val path: String, val title: String, val tag: String)

    @Volatile private var entries: List<Entry>? = null
    @Volatile private var rawIndex: ByteArray? = null
    @Volatile private var loading = false

    fun ensure(ctx: Context): Int {
        entries?.let { return it.size }
        if (loading) return -1
        loading = true
        try {
            val bytes = ctx.assets.open("kb/docs.bin.gz").use { it.readBytes() }
            rawIndex = bytes
            val json = GZIPInputStream(bytes.inputStream(), 64 * 1024)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONObject(json).optJSONArray("files") ?: JSONArray()
            val out = ArrayList<Entry>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val p = e.optString("path")
                val t = e.optString("title", p)
                out.add(Entry(p, t, (t + " " + p).lowercase()))
            }
            entries = out
            Boot.trace(ctx, "知识库索引就绪：" + out.size + " 篇")
            return out.size
        } catch (t: Throwable) {
            Boot.trace(ctx, "知识库加载失败：" + t.message)
            entries = ArrayList()
            return 0
        } finally {
            loading = false
        }
    }

    fun count(ctx: Context): Int = ensure(ctx).coerceAtLeast(0)

    /** 取一篇正文（内部再解压一次索引，只读需要的条目——列表整体 gz 解压后按 path 找） */
    private fun bodyOf(ctx: Context, path: String): String {
        try {
            val bytes = rawIndex ?: ctx.assets.open("kb/docs.bin.gz").use { it.readBytes() }
            val json = GZIPInputStream(bytes.inputStream(), 64 * 1024)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONObject(json).optJSONArray("files") ?: return ""
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                if (e.optString("path") == path) {
                    val gz = android.util.Base64.decode(e.optString("data"), android.util.Base64.DEFAULT)
                    return GZIPInputStream(gz.inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
            }
        } catch (t: Throwable) {}
        return ""
    }

    fun read(ctx: Context, path: String): String {
        ensure(ctx)
        return bodyOf(ctx, path)
    }

    fun search(ctx: Context, query: String, top: Int = 5): JSONArray {
        ensure(ctx)
        val all = entries ?: return JSONArray()
        val terms = tokenize(query)
        val out = JSONArray()
        if (terms.isEmpty()) return out
        val scored = ArrayList<Pair<Int, Entry>>()
        for (e in all) {
            var score = 0
            for (t in terms) if (e.tag.contains(t)) score += 40
            if (score > 0) scored.add(score to e)
        }
        scored.sortByDescending { it.first }
        var used = 0
        for ((score, e) in scored) {
            if (used >= top) break
            val body = bodyOf(ctx, e.path)
            if (body.isBlank()) continue
            val low = body.lowercase()
            var s2 = score
            for (t in terms) {
                var idx = low.indexOf(t); var hits = 0
                while (idx >= 0 && hits < 8) { hits++; idx = low.indexOf(t, idx + t.length) }
                s2 += hits * 6
            }
            out.put(JSONObject()
                .put("path", e.path)
                .put("title", e.title)
                .put("score", s2)
                .put("snippet", snippetOf(body, terms)))
            used++
        }
        return out
    }

    private fun snippetOf(body: String, terms: List<String>): String {
        val low = body.lowercase()
        var best = -1
        for (t in terms) {
            val i = low.indexOf(t)
            if (i >= 0 && (best < 0 || i < best)) best = i
        }
        if (best < 0) {
            // 标题命中但没有正文位置：给开头当摘要
            return body.take(480).trim()
        }
        val start = maxOf(0, best - 120)
        val end = minOf(body.length, best + 420)
        return body.substring(start, end).trim()
    }

    private fun tokenize(q: String): List<String> {
        val set = LinkedHashSet<String>()
        Regex("[a-zA-Z0-9_\\-\\.]{2,}").findAll(q).forEach {
            val w = it.groupValues[0].lowercase()
            if (w.length > 1 && w !in STOP) set.add(w)
        }
        for (m in Regex("[\\u4e00-\\u9fa5]{2,}").findAll(q)) {
            val s = m.groupValues[0]
            if (s.length == 2) { if (s !in STOP_ZH) set.add(s) }
            else {
                var i = 0
                while (i + 2 <= s.length && set.size < 12) { set.add(s.substring(i, i + 2)); i += 1 }
            }
        }
        return set.take(12)
    }

    private val STOP = setOf("the", "and", "for", "how", "what", "with", "that", "this", "you", "are", "can", "not")
    private val STOP_ZH = setOf("怎么", "如何", "什么", "可以", "一下", "的话", "这个", "那个")

    fun contextFor(ctx: Context, query: String, maxChars: Int = 4000): String {
        val hits = search(ctx, query, 4)
        if (hits.length() == 0) return ""
        val sb = StringBuilder("【随身文档（OpenClaw " + count(ctx) + " 篇）】\n")
        for (i in 0 until hits.length()) {
            val h = hits.getJSONObject(i)
            sb.append("\n### ").append(h.optString("title"))
                .append(" (").append(h.optString("path")).append(")\n")
                .append(h.optString("snippet")).append('\n')
            if (sb.length > maxChars) break
        }
        return sb.toString().take(maxChars)
    }

    fun vecInfo(): JSONObject = JSONObject()
        .put("engine", "关键词 BM25-lite")
        .put("docs", entries?.size ?: 0)
        .put("index", "标题索引常驻 + 正文按需解压")
}

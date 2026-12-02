package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 本机搜索扩展（2026-12-02）
 *
 * 为什么要有这个东西：网关自带的 web_search 后端是 DuckDuckGo，
 * 在国内网络里 html.duckduckgo.com / lite.duckduckgo.com 的 DNS 直接被拒
 * （实测 ECONNREFUSED，不是超时、不是慢）。所以 App 里的「搜索」等于坏的。
 *
 * 实测在这个网络下能通、且能解析出结果的只有：
 *   cn.bing.com  200 / ~600ms / 65KB
 *   www.baidu.com 200 / ~4.3s / 2.5MB
 *   www.sogou.com 302 → 也算通
 *
 * 所以这里按「引擎优先级 + 逐级降级」做：bing → 百度 → sogou，
 * 任一引擎给出 ≥1 条结果就返回。全挂就明确报错，不返回空数组假装成功。
 *
 * 这不是模型工具，是给 App 的「联网搜索」开关用的：结果直接塞进对话上下文。
 */
object SearchKit {

    data class Hit(val title: String, val url: String, val snippet: String)

    /**
     * 搜索。engine 可传 "auto" / "bing" / "baidu" / "sogou"。
     * 返回的 JSONObject 一定带 ok 字段；失败带 err。
     */
    fun search(ctx: Context, query: String, count: Int = 8, engine: String = "auto"): JSONObject {
        val q = query.trim()
        if (q.isBlank()) return JSONObject().put("ok", false).put("err", "搜索词为空")
        val n = count.coerceIn(1, 20)
        val tries = when (engine.lowercase()) {
            "bing" -> listOf("bing")
            "baidu" -> listOf("baidu")
            "sogou" -> listOf("sogou")
            else -> listOf("bing", "baidu", "sogou")
        }
        val failures = StringBuilder()
        for (e in tries) {
            val hits = when (e) {
                "bing" -> tryBing(ctx, q, n)
                "baidu" -> tryBaidu(ctx, q, n)
                else -> trySogou(ctx, q, n)
            }
            if (hits.isNotEmpty()) {
                val arr = JSONArray()
                for (h in hits) {
                    arr.put(JSONObject().put("title", h.title).put("url", h.url).put("snippet", h.snippet))
                }
                return JSONObject().put("ok", true).put("engine", e).put("query", q).put("items", arr)
            }
            if (failures.isNotEmpty()) failures.append("；")
            failures.append(e).append(" 无结果")
            Boot.trace(ctx, "搜索 $e 无结果: $q")
        }
        return JSONObject().put("ok", false)
            .put("err", "所有搜索引擎都没给出结果（" + failures + "）")
            .put("query", q)
    }

    /** 把搜索结果转成一段给模型看的纯文本 */
    fun asContext(r: JSONObject): String {
        if (!r.optBoolean("ok")) return ""
        val items = r.optJSONArray("items") ?: return ""
        if (items.length() == 0) return ""
        val sb = StringBuilder()
        sb.append("以下是刚刚检索到的网络结果（来源：").append(r.optString("engine")).append("）：\n")
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            sb.append(i + 1).append(". ").append(o.optString("title")).append("\n")
            sb.append("   ").append(o.optString("url")).append("\n")
            val sn = o.optString("snippet")
            if (sn.isNotBlank()) sb.append("   ").append(sn).append("\n")
        }
        return sb.toString()
    }

    // ───────────────── 各引擎 ─────────────────

    private fun tryBing(ctx: Context, q: String, n: Int): List<Hit> {
        val u = "https://cn.bing.com/search?q=" + enc(q) + "&ensearch=0&setlang=zh-CN"
        val html = fetch(ctx, u) ?: return emptyList()
        // Bing 结果容器：<li class="b_algo"> ... <h2><a href="URL">TITLE</a></h2> ... <p>SNIPPET</p>
        val out = ArrayList<Hit>()
        val blocks = html.split("class=\"b_algo\"")
        for (b in blocks.drop(1)) {
            val href = firstMatch(b, "<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"")
            val title = firstMatch(b, "<h2[^>]*>\\s*<a[^>]*>(.*?)</a>")
            val snip = firstMatch(b, "<p[^>]*>(.*?)</p>") ?: ""
            if (href.isNullOrBlank() || title.isNullOrBlank()) continue
            val tu = unescape(title)
            if (tu.isBlank()) continue
            out.add(Hit(tu, unescape(href), unescape(stripTags(snip))))
            if (out.size >= n) break
        }
        return out
    }

    private fun tryBaidu(ctx: Context, q: String, n: Int): List<Hit> {
        val u = "https://www.baidu.com/s?wd=" + enc(q) + "&rn=" + n
        val html = fetch(ctx, u) ?: return emptyList()
        val out = ArrayList<Hit>()
        // 百度结果：<h3 class="t"> <a href="http://www.baidu.com/link?url=...">TITLE</a>
        val blocks = html.split("<h3").drop(1)
        for (b in blocks) {
            val href = firstMatch(b, "href=\"([^\"]+)\"") ?: continue
            val title = firstMatch(b, ">(.*?)</a>") ?: continue
            val tu = unescape(stripTags(title)).trim()
            if (tu.isBlank()) continue
            out.add(Hit(tu, unescape(href), ""))
            if (out.size >= n) break
        }
        return out
    }

    private fun trySogou(ctx: Context, q: String, n: Int): List<Hit> {
        val u = "https://www.sogou.com/web?query=" + enc(q)
        val html = fetch(ctx, u) ?: return emptyList()
        val out = ArrayList<Hit>()
        val blocks = html.split("<h3").drop(1)
        for (b in blocks) {
            val href = firstMatch(b, "href=\"([^\"]+)\"") ?: continue
            val title = firstMatch(b, ">(.*?)</a>") ?: continue
            val tu = unescape(stripTags(title)).trim()
            if (tu.isBlank()) continue
            out.add(Hit(tu, if (href.startsWith("/")) "https://www.sogou.com" + href else unescape(href), ""))
            if (out.size >= n) break
        }
        return out
    }

    // ───────────────── 工具 ─────────────────

    private fun enc(s: String): String = try { URLEncoder.encode(s, "UTF-8") } catch (t: Throwable) { s }

    private fun fetch(ctx: Context, url: String): String? {
        var c: HttpURLConnection? = null
        return try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 20000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
                setRequestProperty("Accept", "text/html,application/xhtml+xml")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            }
            val code = c.responseCode
            if (code >= 400) {
                Boot.trace(ctx, "搜索请求 HTTP $code: $url")
                return null
            }
            val ins = c.inputStream
            val bo = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val r = ins.read(buf)
                if (r <= 0) break
                total += r
                if (total > 3_000_000) break // 百度首页能有 2.5MB，兜个上限
                bo.write(buf, 0, r)
            }
            ins.close()
            String(bo.toByteArray(), Charsets.UTF_8)
        } catch (t: Throwable) {
            Boot.trace(ctx, "搜索请求失败: " + (t.message ?: t.javaClass.simpleName) + " url=" + url)
            null
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun firstMatch(s: String, re: String): String? {
        return try {
            val m = Regex(re, setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).find(s)
            m?.groupValues?.getOrNull(1)
        } catch (t: Throwable) { null }
    }

    private fun stripTags(s: String): String = s.replace(Regex("<[^>]+>"), "").trim()

    private fun unescape(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: "" }
}

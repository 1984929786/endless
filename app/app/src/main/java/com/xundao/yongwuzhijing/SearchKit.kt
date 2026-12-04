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
        if (query.isBlank()) return JSONObject().put("ok", false).put("err", "搜索词为空")
        val n = count.coerceIn(1, 20)
        // 2026-12-02 质量修复：以前直接拿用户原句去搜，长句会被搜索引擎当词典查询。
        // 道友实测：「播放音乐」搜回来全是“播放”的词典解释。→ 先改写再搜。
        val q = rewrite(query)
        val keywords = keywordsOf(q)
        val tries = when (engine.lowercase()) {
            "bing" -> listOf("bing")
            "baidu" -> listOf("baidu")
            "sogou" -> listOf("sogou")
            else -> listOf("bing", "baidu", "sogou") // sogou 实测会跳验证码，仅作最后兜底
        }
        val failures = StringBuilder()
        val all = ArrayList<Hit>()
        var usedEngine = ""
        var lastRaw = 0
        for (e in tries) {
            val hits = when (e) {
                "bing" -> tryBing(ctx, q, n)
                "baidu" -> tryBaidu(ctx, q, n)
                else -> trySogou(ctx, q, n)
            }
            lastRaw += hits.size
            if (hits.isEmpty()) {
                if (failures.isNotEmpty()) failures.append("；")
                failures.append(e).append(" 无结果")
                Boot.trace(ctx, "搜索 $e 无结果: $q")
                continue
            }
            // 2026-12-02：相关性过滤 —— 这是编造事实的源头。
            // 以前拿到什么就往上下文里塞，模型把垃圾当事实用，编出「天空无极限」那种两次不同的错。
            // 现在：标题/摘要一个关键词都不含 → 当无结果，换下一家。
            val good = hits.filter { relevant(it, keywords) }
            if (good.isEmpty()) {
                if (failures.isNotEmpty()) failures.append("；")
                failures.append(e).append(" 结果不相关")
                Boot.trace(ctx, "搜索 $e 结果不相关(${hits.size}条): $q")
                continue
            }
            if (all.isEmpty()) usedEngine = e
            // 合并去重：不同引擎的相同页面只留一条
            for (h in good) {
                if (all.none { samePage(it, h) }) all.add(h)
                if (all.size >= n) break
            }
            if (all.size >= n) break
        }
        if (all.isNotEmpty()) {
            val arr = JSONArray()
            for (h in all) arr.put(JSONObject().put("title", h.title).put("url", h.url).put("snippet", h.snippet))
            return JSONObject().put("ok", true).put("engine", usedEngine).put("query", q)
                .put("asked", query).put("items", arr)
        }
        // 拿到过原始结果但全被判不相关 → 告诉调用方真实原因（而不是假装搜到了）
        val why = if (lastRaw > 0) "搜到 $lastRaw 条但都不相关" else "所有搜索引擎都没给出结果（$failures）"
        return JSONObject().put("ok", false).put("err", why).put("query", q)
    }

    // ───────────── 查询改写 / 相关性（2026-12-02） ─────────────

    /** 口语前缀与疑问尾巴：留着它们会把整句变成词典查询 */
    private val NOISE = listOf(
        "帮我", "帮忙", "麻烦", "请问", "我想", "我要", "我想问", "能不能", "可不可以", "可以", "是否",
        "你知道", "告诉我", "一下", "怎么样", "怎么办", "如何", "为什么", "是什么", "是谁", "吗？", "吗?",
        "呢", "吧", "啊", "呀", "哦"
    )

    /** 把用户原话改写成搜索引擎友好的一串关键词 */
    fun rewrite(raw: String): String {
        var s = raw.trim()
        if (s.isBlank()) return s
        // 只取第一行/第一句（模型上下文里可能夹着我们自己加的回执）
        s = s.split('\n').first().trim()
        for (sep in listOf("（", "(以上是", "\n（")) {
            val i = s.indexOf(sep)
            if (i > 0) s = s.substring(0, i).trim()
        }
        // 去掉搜索类动词（它们不影响搜索意图，反而污染关键词）
        for (w in listOf("搜一下", "搜索", "帮我搜", "帮我查", "查一下", "查查", "上网查", "网上查", "联网", "最新的", "最新的")) {
            s = s.replace(w, " ")
        }
        // 去口语噪音
        for (w in NOISE) s = s.replace(w, " ")
        // 去标点（中英文都是）
        s = s.replace(Regex("[？？！。，、；：“”‘’\"'()（）\\[\\]{}]+"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        // 过长就截前 30 字（搜索引擎对超长查询一律降级）
        if (s.length > 30) s = s.substring(0, 30).trim()
        // 改完变成空了（用户就发了个「搜一下」）→ 退回原句
        return if (s.isBlank()) raw.trim().take(30) else s
    }

    /** 提取关键词：中文按 2 字滑窗，英文/数字按词 */
    fun keywordsOf(q: String): List<String> {
        val out = LinkedHashSet<String>()
        val en = Regex("[A-Za-z0-9_+.#-]{2,}").findAll(q).map { it.value.lowercase() }
        en.forEach { out.add(it) }
        val cjk = q.filter { it.code in 0x4E00..0x9FFF }
        if (cjk.length >= 2) {
            for (i in 0 until cjk.length - 1) out.add(cjk.substring(i, i + 2))
        } else if (cjk.length == 1) out.add(cjk)
        return out.toList()
    }

    /** 相关性：标题或摘要命中任一关键词即算相关（关键词本身多，命中门槛不能高） */
    private fun relevant(h: Hit, keywords: List<String>): Boolean {
        if (keywords.isEmpty()) return true
        val hay = (h.title + " " + h.snippet + " " + h.url).lowercase()
        return keywords.any { hay.contains(it) }
    }

    /** 同页去重：域名+路径主干相同即视为同一页 */
    private fun samePage(a: Hit, b: Hit): Boolean {
        fun norm(u: String): String {
            var s = u.substringAfter("://", u).substringBefore('#')
            s = s.substringBefore('?')
            s = s.removeSuffix("/")
            return s.lowercase()
        }
        return norm(a.url) == norm(b.url)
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
        // 2026-12-03 实测必应已改结构：<a href=...><h2>TITLE</h2></a>，<a> 在 <h2> 外面。
        // 旧正则 "<h2..><a..>TITLE</a>" 一条都匹配不到 → 必应永远“无结果”，
        // 只剩百度兜底（而百度在国内基本只给跳转链接），于是搜索看起来像坏了。
        // 现在两种结构都认：先试 h2 内，再试 h2 外；并补 snippet。
        val out = ArrayList<Hit>()
        val blocks = html.split("class=\"b_algo\"")
        for (b in blocks.drop(1)) {
            val href = firstMatch(b, "<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"")
                ?: firstMatch(b, "<a[^>]*href=\"(https?:[^\"]+)\"")
            val title = firstMatch(b, "<h2[^>]*>([\\s\\S]*?)</h2>")
                ?: firstMatch(b, "<h2[^>]*>\\s*<a[^>]*>([\\s\\S]*?)</a>")
            val snip = firstMatch(b, "<p[^>]*>([\\s\\S]*?)</p>") ?: ""
            if (href.isNullOrBlank() || title.isNullOrBlank()) continue
            if (href.contains("bing.com/search") || href.contains("go.microsoft.com")) continue
            val tu = unescape(stripTags(title)).replace(Regex("\\s+"), " ").trim()
            if (tu.isBlank()) continue
            out.add(Hit(tu, unescape(href), unescape(stripTags(snip)).replace(Regex("\\s+"), " ").trim()))
            if (out.size >= n) break
        }
        return out
    }

    private fun tryBaidu(ctx: Context, q: String, n: Int): List<Hit> {
        val u = "https://www.baidu.com/s?wd=" + enc(q) + "&rn=" + n
        val html = fetch(ctx, u) ?: return emptyList()
        val out = ArrayList<Hit>()
        // 2026-12-03 实测：百度移动版结果里 9 个 <h3>，旧正则靠 ">(.*?)</a>" 只能抠出 3 条，
        // 其余是新版卡片（<h3 class="cosc-title.."><span..>TITLE</span></h3>，没有 <a>）。
        // 而且真正的目标链接被包在 rl-link-href（百度跳转）里，经常只有跳转没有原文链接。
        // 现在：标题直接取 <h3> 内的全部文本；链接在 h3 后 3KB 窗口里找第一个「不是百度跳转」的
        // http 链接，找不到就退回跳转链（至少标题可用，模型能据此回答）。
        val blocks = html.split("<h3").drop(1)
        for (b in blocks) {
            val title = firstMatch(b, "^(?:[^>]*>)?([\\s\\S]*?)</h3>") ?: continue
            val tu = unescape(stripTags(title)).replace(Regex("<!--.*?-->"), "").replace(Regex("\\s+"), " ").trim()
            if (tu.isBlank()) continue
            val win = b.take(3000)
            val hrefs = Regex("href=\"([^\"]+)\"").findAll(win).map { it.groupValues[1] }.toList()
            val real = hrefs.firstOrNull {
                it.startsWith("http") && !Regex("^https?://(m\\.)?baidu\\.com/from=").containsMatchIn(it)
            }
            val link = real ?: hrefs.firstOrNull { it.startsWith("http") } ?: ""
            out.add(Hit(tu, unescape(link), ""))
            if (out.size >= n) break
        }
        return out
    }

    private fun trySogou(ctx: Context, q: String, n: Int): List<Hit> {
        val u = "https://www.sogou.com/web?query=" + enc(q)
        val html = fetch(ctx, u) ?: return emptyList()
        // 2026-12-03 实测：sogou 现在直接 302 到 /captcha/（反爬验证码），页面里一个结果都没有。
        // 以前拿不到结果只当「无结果」，静默跳过；现在明确记一条，免得以为是查询词的问题。
        if (html.contains("/captcha") || html.contains("antip=")) {
            Boot.trace(ctx, "sogou 触发验证码，跳过")
            return emptyList()
        }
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

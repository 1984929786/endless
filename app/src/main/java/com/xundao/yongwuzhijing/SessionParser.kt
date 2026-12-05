package com.xundao.yongwuzhijing

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * OpenClaw 会话文件（agents/<agent>/sessions 下的 jsonl）读取器。
 * 格式已实测：每行一个对象，type=session|model_change|message|…
 * message.content 是形如 [{type:'text',text:'…'}, {type:'toolCall',…}] 的数组
 * 分支通过 parentId 串起来，末端为最后一行有 id 的记录。
 */
object SessionParser {

    fun parse(f: File, limit: Int): JSONArray = toJson(f, limit)

    fun toJson(f: File, limit: Int): JSONArray {
        val out = JSONArray()
        val chain = chainWithGaps(f, limit) ?: return out
        for (o in chain) {
            if (o.optString("type") != "message") continue
            val m = o.optJSONObject("message") ?: continue
            val role = m.optString("role")
            if (role != "user" && role != "assistant") continue
            val parts = m.optJSONArray("content") ?: continue
            var skip = false
            var tools = 0
            val toolNames = LinkedHashSet<String>()
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                when (p.optString("type")) {
                    "text" -> sb.append(p.optString("text"))
                    // 2026-12-02 上下文断裂修复：
                    // 以前 toolResult 直接丢，模型就不知道上一轮自己调过什么工具、做过什么，
                    // 道友实测：它刚给自己列了 A/B 选项，下一轮说「你只发了个 A」。
                    // 现在保留一行摘要，不塞完整输出（那会把上下文炸掉）。
                    "toolResult", "tool_result" -> { skip = true; tools++ }
                    "toolCall", "tool_call" -> {
                        val nm = p.optString("name").ifBlank {
                            p.optJSONObject("function")?.optString("name") ?: ""
                        }
                        if (nm.isNotBlank()) toolNames.add(nm)
                        tools++
                    }
                    "attachment" -> sb.append("[图片]")
                }
            }
            // 纯工具往返（无正文）以前整条丢掉；现在如果有工具痕迹，也保留一行摘要，
            // 否则模型看不到「我上一轮调了搜索」这件事。
            if (tools > 0) {
                val names = toolNames.joinToString("/")
                sb.append(if (names.isNotBlank()) "\n[上一步：调用工具 " + names + "]" else "\n[上一步：工具返回结果]")
            }
            if (skip && sb.isEmpty()) continue
            if (sb.toString().isBlank()) continue
            out.put(JSONObject()
                .put("role", if (role == "user") "user" else "assistant")
                .put("content", sb.toString()))
        }
        // 2026-12-02：从「按条数截」改成「按字符预算截」。
        // 以前 limit=40 条，但一条回复可能 3000 字，40 条 = 12 万字直接超模型上下文；
        // 而短消息又可能只剩 40 条就丢掉早期内容。按字符算才是真正的预算。
        val budget = if (limit > 0) limit * 600 else 0   // 兼容旧调用：limit 条数 * 平均 600 字
        if (budget > 0) {
            val trimmed = JSONArray()
            var used = 0
            for (i in out.length() - 1 downTo 0) {
                val o = out.getJSONObject(i)
                val len = o.optString("content").length
                if (used + len > budget && trimmed.length() > 0) break
                used += len
                trimmed.put(0, o)
            }
            return trimmed
        }
        return out
    }

    /** 当前分支（末端回溯 parentId） */
    fun chainOf(f: File): List<JSONObject>? {
        if (!f.exists()) return null
        val objs = ArrayList<JSONObject>()
        try {
            f.bufferedReader(Charsets.UTF_8).use { r ->
                var line: String?
                while (true) {
                    line = r.readLine() ?: break
                    if (line.isEmpty() || line[0] != '{') continue
                    try { objs.add(JSONObject(line)) } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) { return null }
        if (objs.isEmpty()) return null
        val byId = HashMap<String, JSONObject>()
        for (o in objs) {
            val id = o.optString("id")
            if (id.isNotEmpty()) byId[id] = o
        }
        val chain = ArrayList<JSONObject>()
        val seen = HashSet<String>()
        var cur: JSONObject? = objs.lastOrNull { it.optString("id").isNotEmpty() }
        while (cur != null) {
            val id = cur.optString("id")
            if (id.isEmpty() || !seen.add(id)) break
            chain.add(cur)
            val pid = cur.optString("parentId", "")
            cur = if (pid.isEmpty()) null else byId[pid]
        }
        chain.reverse()
        // 2026-12-05 容错：如果回溯在文件中途断了（parentId 指向一个不存在的 id），
        // 以前就直接用这条残缺的链 —— 于是模型只看得到最后几句，前面全忘（道友实测「只有你那句你好」）。
        // 根因已修（写入侧改用完整 UUID），但**旧会话文件里已经混了大量 8 位 id，不可修复地断了链**。
        // 所以这里必须能退化：链明显短于文件实际消息数时，改成「按文件顺序取最后一段」。
        // 这不是掩盖 bug，是让旧数据仍可读 —— 宁可多带几句上下文，也不要让它失忆。
        val msgCount = objs.count { it.optString("type") == "message" }
        val inChain = chain.count { it.optString("type") == "message" }
        if (msgCount > 0 && inChain < msgCount) {
            // 链不完整：按文件顺序取全部消息（上限由调用方按字符预算再截），
            // 非 message 的控制类节点（session/model_change）保留但不参与父子链判断。
            return objs
        }
        return chain
    }

    /**
     * 2026-12-03 修复「会话里只显示用户发言、不显示助手回复」：
     * 根因有两个，都是只会出现在真实数据结构里、单测样例覆盖不到的情况：
     *   A) assistant 节点 content 为空数组（例如带图轮次之后、被中断的替身），回溯链里这一轮正文就没了；
     *   B) 本轮真正的 assistant 文本挂在另一条分支（分支切换/toolResult 之后的续写），末端回溯走不到它。
     * 修法：拿到链之后，对链里每一条 user 做一次「本轮补正文」：
     *   - 找该 user 节点在这条链上的下一个 user 之前，链上有没有 assistant 文本；
     *   - 没有，就按文件顺序在该 user 之后的节点里找第一条非工具结果的 assistant 文本，
     *     且该节点没有出现在链上（否则会重复），才补进去。
     * 这会保证「每条 user 后面至少有一条助手回复」，除非整轮确实没有任何助手文本
     * （例如只调了下一次 user 就打断），那种情况下界面会显示「（没有收到任何内容）」，是真实信息。
     */
    private fun chainWithGaps(f: File, limit: Int): List<JSONObject>? {
        val chain = chainOf(f) ?: return null
        val all = readAll(f) ?: return chain
        val seenIds = HashSet<String>()
        for (o in chain) seenIds.add(o.optString("id"))
        val result = ArrayList<JSONObject>(chain.size + 16)
        val used = HashSet<String>()
        for (i in chain.indices) {
            val o = chain[i]
            result.add(o)
            used.add(o.optString("id"))
            if (o.optString("type") != "message") continue
            val m = o.optJSONObject("message") ?: continue
            if (m.optString("role") != "user") continue
            // 链上下一条（直到下一个 user）有没有正文
            var hasText = false
            var j = i + 1
            while (j < chain.size) {
                val nx = chain[j]
                if (nx.optString("type") == "message") {
                    val nm = nx.optJSONObject("message")
                    if (nm != null && nm.optString("role") == "user") break
                    val nt = nm?.let { textOfNode(it) } ?: ""
                    if (nt.isNotBlank()) { hasText = true; break }
                }
                j++
            }
            if (hasText) continue
            // 从全量里按顺序找这条 user 之后的第一个非工具 assistant 正文
            val pos = all.indexOfFirst { it.optString("id") == o.optString("id") && it.optString("id").isNotEmpty() }
            if (pos < 0) continue
            var k = pos + 1
            while (k < all.size) {
                val nx = all[k]
                if (nx.optString("type") == "message") {
                    val nm = nx.optJSONObject("message")
                    val role = nm?.optString("role") ?: ""
                    if (role == "user") break
                    val nid = nx.optString("id")
                    if (!used.contains(nid)) {
                        val nt = nm?.let { textOfNode(it) } ?: ""
                        if (nt.isNotBlank()) { result.add(nx); used.add(nid); break }
                    }
                }
                k++
            }
        }
        return result
    }

    private fun textOfNode(m: JSONObject): String {
        if (m.optString("role") == "toolResult") return ""
        val parts = m.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optString("type") == "text") sb.append(p.optString("text"))
        }
        return sb.toString()
    }

    private fun readAll(f: File): List<JSONObject>? {
        if (!f.exists()) return null
        val objs = ArrayList<JSONObject>()
        try {
            f.bufferedReader(Charsets.UTF_8).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.isEmpty() || line[0] != '{') continue
                    try { objs.add(JSONObject(line)) } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) { return null }
        return objs
    }

    fun count(f: File): Int {
        val chain = chainOf(f) ?: return 0
        var n = 0
        for (o in chain) if (o.optString("type") == "message") n++
        return n
    }

    fun lastId(f: File): String = try {
        chainOf(f)?.lastOrNull { it.optString("id").isNotEmpty() }?.optString("id") ?: ""
    } catch (t: Throwable) { "" }

    fun lastAssistant(f: File): String {
        val chain = chainOf(f) ?: return ""
        for (o in chain.asReversed()) {
            if (o.optString("type") != "message") continue
            val m = o.optJSONObject("message") ?: continue
            if (m.optString("role") != "assistant") continue
            val parts = m.optJSONArray("content") ?: continue
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optString("type") == "text") sb.append(p.optString("text"))
            }
            if (sb.isNotBlank()) return sb.toString()
        }
        return ""
    }
}

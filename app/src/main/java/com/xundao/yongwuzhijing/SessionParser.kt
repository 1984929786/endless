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
            // 2026-12-21 根因修复（s66c 实机：hist 永远只有 1 条、每轮只记得第一句「你好」）：
            // org.json 的 JSONArray.put(int, Object) 是「设置第 index 位」，**不是插入**。
            // 以前 trimmed.put(0, o) 每一步都覆盖第 0 位 → 循环跑完只剩 out[0] 一条（最早那句）。
            // 所以不是 parentId 分叉、不是模型弱，就是这一行把历史砍成了 1 条。
            // 改成真正的头部插入（ArrayList.add(0,..)），再装回 JSONArray。
            val kept = ArrayList<JSONObject>()
            var used = 0
            for (i in out.length() - 1 downTo 0) {
                val o = out.getJSONObject(i)
                val len = o.optString("content").length
                if (used + len > budget && kept.isNotEmpty()) break
                used += len
                kept.add(0, o)
            }
            val trimmed = JSONArray()
            for (o in kept) trimmed.put(o)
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
        // 2026-12-05 重大修正（道友实测：记得第一句，后面全忘）：
        // 以前链不完整时才退化；但「链完整但走错了分支」这条路径没被覆盖：
        // 网关和我方各写各的，文件里长出两条并联链，从末端回溯只会拿到其中一条短链。
        // 结果：模型只看得到最后几句，而最早的「你好」因在主干源头反而被带进来。
        //
        // 现在改为：**只要检测到可能有多条链，就以文件物理顺序为准**。
        // 理由：jsonl 是按时间 append 的，物理顺序 == 对话发生的顺序，
        // 这比 parentId 回溯更可靠（parentId 只能证明「回复关系」，
        // 不能证明「时间顺序」，而对话上下文需要的是时间顺序）。
        //
        // 判据：链上的 message 数 < 文件里 message 总数 → 一定有分叉，走文件顺序。
        val msgCount = objs.count { it.optString("type") == "message" }
        val inChain = chain.count { it.optString("type") == "message" }
        if (msgCount > 0 && inChain < msgCount) {
            // 分叉：按文件顺序返回全部消息（调用方会按字符预算从尾部截）。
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
        // 2026-12-21 s65：原来每条 user 都 all.indexOfFirst 一次（O(n²)）。
        val idxById = HashMap<String, Int>()
        for (ai in all.indices) {
            val id = all[ai].optString("id")
            if (id.isNotEmpty() && !idxById.containsKey(id)) idxById[id] = ai
        }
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
            val pos = idxById[o.optString("id")] ?: -1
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

    /**
     * 2026-12-05 重大修正：parentId 必须取「文件里物理最后一条有 id 的记录」，
     * 不能用 chainOf().last —— 前者是「时间上最新的」，后者是「当前分支的末端」。
     *
     * 为什么这是个坑（道友实测：记得第一句「你好」，后面的全忘）：
     * 网关自己也会往同一个 jsonl 写 assistant 消息，用的是**它自己的** parentId，
     * 它根本不知道我方插进去的新消息。两边各写各的，文件里就会长出两条并联的链。
     * 而 chainOf() 从「文件最后一个有 id 的节点」回溯 —— 如果不巧最后那条
     * 挂在旧分支上，回溯出来的就是一条**很短的链**，于是：
     *   · toJson 拿这段短链当上下文 → 模型只看到最后几句；
     *   · 而最早那句「你好」因为位于主干源头，反而被包含进来。
     * 这正好是「记得开头、忘了中途」的形状。
     *
     * 修法：追加消息时，parentId 无条件指向**物理顺序上的最后一条**，
     * 保证文件始终是一条从头到尾的单链；网关那边不管怎么写，
     * 我们总是接在最新的一条后面，不会另起分支。
     */
    fun lastPhysicalId(f: File): String {
        return try {
            if (!f.exists()) return ""
            var last = ""
            f.bufferedReader(Charsets.UTF_8).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.length < 2 || line[0] != '{') continue
                    try {
                        val o = JSONObject(line)
                        val id = o.optString("id")
                        if (id.isNotEmpty()) last = id
                    } catch (_: Throwable) {}
                }
            }
            last
        } catch (t: Throwable) { "" }
    }

    fun lastId(f: File): String {
        // 优先用物理末条（与 append 时的 parentId 保持一致）；
        // 读不出来（空文件/损坏）才退到链式末端。
        return try {
            val phys = lastPhysicalId(f)
            if (phys.isNotEmpty()) phys
            else chainOf(f)?.lastOrNull { it.optString("id").isNotEmpty() }?.optString("id") ?: ""
        } catch (t: Throwable) { "" }
    }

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

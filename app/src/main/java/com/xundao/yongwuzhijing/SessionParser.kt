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
        val chain = chainOf(f) ?: return out
        for (o in chain) {
            if (o.optString("type") != "message") continue
            val m = o.optJSONObject("message") ?: continue
            val role = m.optString("role")
            if (role != "user" && role != "assistant") continue
            val parts = m.optJSONArray("content") ?: continue
            var skip = false
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                when (p.optString("type")) {
                    "text" -> sb.append(p.optString("text"))
                    "toolResult", "tool_result" -> skip = true
                    "attachment" -> sb.append("[图片]")
                }
            }
            if (skip && sb.isEmpty()) continue
            if (sb.toString().isBlank()) continue
            out.put(JSONObject()
                .put("role", if (role == "user") "user" else "assistant")
                .put("content", sb.toString()))
        }
        if (limit > 0 && out.length() > limit) {
            val trimmed = JSONArray()
            for (i in out.length() - limit until out.length()) trimmed.put(out.get(i))
            return trimmed
        }
        return out
    }

    /** 当前分支（末端回溯 parentId） */
    private fun chainOf(f: File): List<JSONObject>? {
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
        return chain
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

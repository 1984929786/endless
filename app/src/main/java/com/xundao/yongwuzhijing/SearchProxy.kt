package com.xundao.yongwuzhijing

import android.content.Context
import android.util.Log
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * 本地 SearXNG 兼容代理（2026-12-03）
 *
 * ── 治的病 ─────────────────────────────────────────────────────────────
 * 网关自带的 `web_search` 后端是 DuckDuckGo，本机连不上（ECONNREFUSED）。
 * 模型一调 web_search 就 `fetch failed` → 拿不到结果 → 整轮没有回复，
 * 界面只显示「网关没有返回正文」。这是「无极做不到」的头号原因。
 *
 * ── 怎么治 ─────────────────────────────────────────────────────────────
 * OpenClaw 官方支持 SearXNG 作为搜索 provider，走的是极简协议：
 *     GET <baseUrl>/search?q=...&format=json
 *     → {"results":[{"url","title","content"}, ...]}
 * loopback 地址被明确允许（dist/searxng-search-provider-*.js 里的
 * `assertHttpUrlTargetsPrivateNetwork(..., allowPrivateNetwork: true)`）。
 *
 * 所以：在 App 内部起一个只听 127.0.0.1 的小 HTTP 服务，把请求转给
 * SearchKit（bing → 百度 → sogou，实测本机可通），输出 SearXNG 格式。
 * 然后在网关配置里写 `SEARXNG_BASE_URL=http://127.0.0.1:<port>`。
 *
 * 好处：
 *   1. 不依赖任何境外服务，不花钱、不要 key
 *   2. 复用已有的 SearchKit（已经处理了查询改写与相关性过滤）
 *   3. 模型调 web_search 是真的能拿到结果，不再是 fetch failed
 *
 * 注意：只绑 127.0.0.1，不对外暴露；不需要任何权限。
 */
object SearchProxy {

    private const val TAG = "SearchProxy"
    const val PORT = 18901

    @Volatile private var server: ServerSocket? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var appCtx: Context? = null
    // 2026-12-21 s65：以前 accept 循环里同步 handle，一次搜索卡 30-90 秒全队队列堵死。
    private val pool: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
        Thread(r, "search-conn").apply { isDaemon = true }
    }

    fun baseUrl(): String = "http://127.0.0.1:$PORT"

    /** 幂等启动；端口被占（自己上一轮留下的）也算成功 */
    @Synchronized
    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        if (server?.isClosed == false) return
        try {
            val ss = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
            server = ss
            val t = Thread({ loop(ss) }, "search-proxy")
            t.isDaemon = true
            t.start()
            thread = t
            Log.i(TAG, "listening on ${baseUrl()}")
        } catch (e: Throwable) {
            // 端口被占：可能是重启时上一轮还没退。再试一次绑定不成就静默（不致命）。
            Log.w(TAG, "start failed: " + e.message)
        }
    }

    @Synchronized
    fun stop() {
        try { server?.close() } catch (_: Throwable) {}
        server = null
        thread = null
    }

    private fun loop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (e: Throwable) {
                if (ss.isClosed) return else continue
            }
            try {
                pool.execute {
                    try { handle(s) } catch (e: Throwable) { Log.w(TAG, "handle: " + e.message) }
                    finally { try { s.close() } catch (_: Throwable) {} }
                }
            } catch (e: Throwable) {
                try { s.close() } catch (_: Throwable) {}
            }
        }
    }

    /** 单连接、单请求、Connection: close —— 极简就够，不做 keep-alive */
    private fun handle(s: Socket) {
        s.soTimeout = 15000
        val ins: InputStream = s.getInputStream()
        val head = readHead(ins) ?: return
        val first = head.lineSequence().firstOrNull() ?: return
        val parts = first.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]

        // 健康检查：/  或 /healthz
        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""

        val out = BufferedOutputStream(s.getOutputStream())

        if (method != "GET") {
            writeJson(out, 405, "{\"results\":[]}")
            return
        }

        if (path != "/search" && path != "/") {
            writeJson(out, 200, "{\"results\":[],\"note\":\"search proxy\"}")
            return
        }

        val params = parseQuery(query)
        val q = params["q"] ?: ""
        val wantFormat = params["format"] ?: ""
        if (q.isBlank()) {
            writeJson(out, 200, "{\"results\":[]}")
            return
        }

        // SearXNG 的 format=json 才返回 JSON；不带就按 HTML 处理（我们一律返回 JSON，够用）
        if (wantFormat.isNotBlank() && wantFormat != "json") {
            writeJson(out, 200, "{\"results\":[]}")
            return
        }

        val ctx = appCtx
        if (ctx == null) {
            writeJson(out, 503, "{\"results\":[],\"error\":\"no context\"}")
            return
        }

        val r = try {
            SearchKit.search(ctx, q, count = 10, engine = "auto")
        } catch (e: Throwable) {
            Log.w(TAG, "search: " + e.message)
            null
        }

        val items = StringBuilder()
        if (r != null && r.optBoolean("ok")) {
            val arr = r.optJSONArray("items")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (items.isNotEmpty()) items.append(',')
                    items.append("{\"url\":").append(js(o.optString("url")))
                        .append(",\"title\":").append(js(o.optString("title")))
                        .append(",\"content\":").append(js(o.optString("snippet")))
                        .append('}')
                }
            }
        }
        writeJson(out, 200, "{\"results\":[" + items + "]}")
    }

    private fun readHead(ins: InputStream): String? {
        val sb = StringBuilder()
        val buf = ByteArray(1)
        var total = 0
        var lineLen = 0
        // 读到「空行」为止（HTTP 头结束）。上限 8KB 防被撑爆。
        while (total < 8192) {
            val n = ins.read(buf)
            if (n <= 0) return if (sb.isEmpty()) null else sb.toString()
            total++
            val c = buf[0].toInt()
            if (c == '\n'.code) {
                if (lineLen == 0) return sb.toString() // 刚读到的是空行 → 头结束
                sb.append('\n')
                lineLen = 0
            } else if (c != '\r'.code) {
                sb.append(c.toChar())
                lineLen++
            }
        }
        return sb.toString()
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val m = HashMap<String, String>()
        if (raw.isBlank()) return m
        for (kv in raw.split('&')) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            val k = decode(kv.substring(0, i))
            val v = decode(kv.substring(i + 1))
            m[k] = v
        }
        return m
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Throwable) { s }

    private fun js(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun writeJson(out: BufferedOutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }
}

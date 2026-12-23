package com.xundao.yongwuzhijing

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 2026-12-21 S90：给「网关对话链路」（API 模型 / OpenClaw agent，只有 read/write/exec）
 * 也接上手机控制。
 *
 * 做法：无障碍服务连上后，在本机 127.0.0.1:18898 开一个只认令牌的小 HTTP 口；
 * 同时在网关工作区放 tools/phone.js + tools/phone.sh，agent 用 exec 跑它就能看屏幕/点/输入。
 * 端口只绑回环，令牌固定写死在本 App 里。
 */
object PhoneBridge {
    const val PORT = 18898
    const val TOKEN = "ywzj0f3a9c71b24d58e6a1c0b7f9d2e4a"

    private var server: ServerSocket? = null
    @Volatile private var running = false
    private val pool = Executors.newFixedThreadPool(2)

    fun start() {
        if (running) return
        running = true
        val t = Thread {
            try {
                val s = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
                server = s
                while (running) {
                    val c = try {
                        s.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute { handle(c) }
                }
            } catch (_: Throwable) {
            }
        }
        t.name = "phone-bridge"
        t.start()
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        server = null
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 15000
            c.use { sock ->
                val input = BufferedInputStream(sock.getInputStream())
                val head = readHead(input) ?: return
                val lines = head.split("\r\n")
                val req = lines[0].split(" ")
                if (req.size < 2) return
                val method = req[0]
                val path = req[1].substringBefore('?')
                var contentLen = 0
                var auth = ""
                for (i in 1 until lines.size) {
                    val idx = lines[i].indexOf(':')
                    if (idx <= 0) continue
                    val k = lines[i].substring(0, idx).trim().lowercase()
                    val v = lines[i].substring(idx + 1).trim()
                    if (k == "content-length") contentLen = v.toIntOrNull() ?: 0
                    if (k == "authorization") auth = v
                }
                val body = if (contentLen > 0) readBody(input, contentLen) else ""
                val out = sock.getOutputStream()
                if (auth != "Bearer " + TOKEN) {
                    send(out, JSONObject().put("ok", false).put("text", "bad token").toString())
                    return
                }
                send(out, route(path, body))
            }
        } catch (_: Throwable) {
        }
    }

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) return sb.substring(0, sb.length - 4)
            if (sb.length > 65536) return null
        }
    }

    private fun readBody(input: InputStream, len: Int): String {
        val n = len.coerceAtMost(1024 * 1024)
        val buf = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input.read(buf, got, n - got)
            if (r < 0) break
            got += r
        }
        return String(buf, 0, got, Charsets.UTF_8)
    }

    private fun send(out: OutputStream, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun route(path: String, body: String): String {
        val ctx = HandService.instance
        if (ctx == null) {
            return JSONObject().put("ok", false).put("text", "手机控制没开：请用户到 设置→无障碍→已下载的服务→打开「永无止境」").toString()
        }
        return try {
            val text = when (path) {
                "/ping" -> "手机控制在线"
                "/tree" -> HandKit.tree(ctx)
                "/tap" -> {
                    val o = JSONObject(body)
                    if (o.has("index")) PhoneAgent.actWithNote(ctx) { PhoneAgent.tapIndex(ctx, o.optInt("index", -1)) }
                    else PhoneAgent.actWithNote(ctx) { HandKit.tap(ctx, o.optDouble("x", -1.0), o.optDouble("y", -1.0)) }
                }
                "/open" -> {
                    val o = JSONObject(body)
                    PhoneAgent.actWithNote(ctx) { PhoneAgent.openApp(ctx, o.optString("name")) }
                }
                "/shot" -> PhoneAgent.screenshot(ctx).removePrefix("SHOT:")
                "/swipe" -> {
                    val o = JSONObject(body)
                    PhoneAgent.actWithNote(ctx) { HandKit.swipe(ctx, o.optDouble("x1", -1.0), o.optDouble("y1", -1.0), o.optDouble("x2", -1.0), o.optDouble("y2", -1.0)) }
                }
                "/type" -> {
                    val o = JSONObject(body)
                    PhoneAgent.actWithNote(ctx) { HandKit.type(ctx, o.optString("text")) }
                }
                "/key" -> {
                    val o = JSONObject(body)
                    PhoneAgent.actWithNote(ctx) { HandKit.key(ctx, o.optString("name")) }
                }
                else -> "未知路径：" + path
            }
            JSONObject().put("ok", true).put("text", text).toString()
        } catch (t: Throwable) {
            JSONObject().put("ok", false).put("text", "出错：" + (t.message ?: t.javaClass.simpleName)).toString()
        }
    }

    private val PHONE_JS = """
// 手机控制：调本机 127.0.0.1:18898 的接口。用法：
//   node phone.js tree
//   node phone.js tap X Y
//   node phone.js swipe X1 Y1 X2 Y2
//   node phone.js type 文字
//   node phone.js key back|home|recents|notifications
const http = require('http');
const TOKEN = 'ywzj0f3a9c71b24d58e6a1c0b7f9d2e4a';
function call(method, p, body) {
  return new Promise(function (res, rej) {
    const b = body ? Buffer.from(JSON.stringify(body), 'utf8') : null;
    const r = http.request({
      host: '127.0.0.1', port: 18898, path: p, method: method, timeout: 15000,
      headers: Object.assign({ Authorization: 'Bearer ' + TOKEN }, b ? { 'Content-Type': 'application/json', 'Content-Length': b.length } : {})
    }, function (x) {
      let s = '';
      x.on('data', function (c) { s += c; });
      x.on('end', function () { try { res(JSON.parse(s)); } catch (e) { res({ ok: false, text: s }); } });
    });
    r.on('error', rej);
    r.on('timeout', function () { r.destroy(); });
    if (b) r.write(b);
    r.end();
  });
}
(async function () {
  const a = process.argv.slice(2);
  const c = a[0];
  try {
    let r;
    if (c === 'tree') r = await call('GET', '/tree');
    else if (c === 'tap') r = (a.length === 2 && /^#?\d+$/.test(a[1])) ? await call('POST', '/tap', { index: Number(a[1].replace('#','')) }) : await call('POST', '/tap', { x: Number(a[1]), y: Number(a[2]) });
    else if (c === 'open') r = await call('POST', '/open', { name: a.slice(1).join(' ') });
    else if (c === 'screenshot') r = await call('GET', '/shot');
    else if (c === 'swipe') r = await call('POST', '/swipe', { x1: Number(a[1]), y1: Number(a[2]), x2: Number(a[3]), y2: Number(a[4]) });
    else if (c === 'type') r = await call('POST', '/type', { text: a.slice(1).join(' ') });
    else if (c === 'key') r = await call('POST', '/key', { name: a[1] || '' });
    else { console.log('用法: phone.js tree | tap #序号 | tap X Y | open 名字 | swipe X1 Y1 X2 Y2 | type 文字 | key back|home|recents'); process.exit(2); }
    console.log(r.text || JSON.stringify(r));
    process.exit(r && r.ok ? 0 : 1);
  } catch (e) {
    console.log('手机控制连不上：' + (e && e.message ? e.message : e) + '（可能无障碍服务没开）');
    process.exit(1);
  }
})();
""".trimIndent()

    private val PHONE_SKILL = """
---
name: phone-control
description: 看手机当前屏幕并操作手机（点按、滑动、输入文字、系统键）。用户让你打开/点击/输入某个 App 里的东西时使用。
---

# 手机控制

网关链路的 exec 跑这几个命令（在 workspace 目录下）：

- `sh tools/phone.sh tree` —— 看当前屏幕：头一行当前App/键盘/焦点，之后每行 `#序号 [可点/可输入] 类 文字 id=资源id 中心=x,y`
- `sh tools/phone.sh tap #序号` —— 点 tree 里的序号（更安全：界面变了会拒绝）；`tap X Y` 点坐标也可以
- `sh tools/phone.sh open 名字` —— 按名字打开 App（qq/微信/设置）
- `sh tools/phone.sh screenshot` —— 截当前屏幕存成图片，打印路径（无障碍树看不到的自绘界面用；需模型能看图）
- `sh tools/phone.sh swipe X1 Y1 X2 Y2` —— 滑动
- `sh tools/phone.sh type 文字` —— 往焦点输入框写文字（先 tap 输入框）
- `sh tools/phone.sh key back` —— 系统键：back / home / recents / notifications

流程：先 tree → 按 #序号 tap → 再 tree 核实；输入先 tap 输入框再 type。
反馈：每个动作结果后面带 `[屏幕已变化] 新出现：…` 或 `[屏幕没有变化]`。没变化 = 上一步没生效：不要重复同一个动作，换元素/位置，或先 tree 再看；连续两次没变化就停下来告诉用户卡在哪。
报完成前必须再 tree 一次亲眼确认结果，没看到别说已完成。
图标按钮：很多按钮只有图标没文字（三横杠=列表/菜单、齿轮=设置、回形针=附件、表情笑脸）。先看 `id=` 资源id 语义（menu/list/setting/search/send/emoji/plus），没 id 再按位置和形状判断；不要因为节点没文字就当它不存在。
速度：能用一条 exec 串起来就别分成多条（少来回、更快），例如：`sh tools/phone.sh tap X Y && sleep 0.4 && sh tools/phone.sh tree`。
聊天/发消息场景：输入框是 tree 里标了「可输入」的节点（通常就1个，在屏幕底部），先 tap 它中心再 type；发送按钮固定在输入框右侧（屏幕右下，文字「发送」，可点），**不需要滑动屏幕找**，直接 tree 里找「发送」节点点它的中心坐标；输入框里已经有字时就差这一步，点完就完成，不要再滑/乱点。
报「手机控制没开」时：让用户到 设置→无障碍→已下载的服务→打开「永无止境」。
""".trimIndent()

    /**
     * 把 phone.js / phone.sh / 技能说明写进网关工作区（每次网关启动覆盖，保证是新的）。
     * @param ws 网关工作区目录（<root>/workspace）
     * @param nodePath 本 App 的 node 可执行文件绝对路径
     */
    fun installWorkspaceFiles(ws: File, nodePath: String) {
        try {
            val tools = File(ws, "tools").apply { mkdirs() }
            val js = File(tools, "phone.js")
            js.writeText(PHONE_JS)
            val sh = File(tools, "phone.sh")
            if (nodePath.isNotBlank()) {
                // 2026-12-22 S107：网关 exec 子进程可能拿不到 LD_LIBRARY_PATH，
                // node 起来就报 libcares.so / libc++_shared.so not found（实机模型自己又改了一遍 phone.sh）。
                // 这里把 node 目录和网关的 nodelibs 都写死进去，每次覆盖也不会丢。
                val nd = File(nodePath).parent ?: ""
                val nodelibs = File(ws.parentFile, "nodelibs").absolutePath
                sh.writeText("#!/system/bin/sh\n" +
                    "export LD_LIBRARY_PATH=\"" + nd + ":" + nodelibs + ":\$LD_LIBRARY_PATH\"\n" +
                    "exec \"" + nodePath + "\" \"" + js.absolutePath + "\" \"\$@\"\n")
            }
            val skillDir = File(ws, "skills/phone-control").apply { mkdirs() }
            File(skillDir, "SKILL.md").writeText(PHONE_SKILL.replace("tools/phone.sh", ws.absolutePath + "/tools/phone.sh"))
        } catch (_: Throwable) {
        }
    }
}

package com.xundao.yongwuzhijing

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 网关外壳：启动 / 停止 / 探活 / 配置 / 会话读写
 *
 * 设计要点（都已实测）：
 *  - node 二进制在 assets/node，安装时解压到 files/openclaw/bin/node 并 chmod 755（应用私有目录可执行）
 *  - 运行时依赖在 assets/oc（现成 node_modules，无需联网安装）
 *  - 状态目录 files/openclaw/home；openclaw.json 里显式写 port/bind/auth，不依赖默认值
 *  - 探活打 HTTP GET / ，2xx/3xx 即视为起来（带 token 的方式随版本变化，不写在探活里）
 *  - 聊天会话由网关持有（agents/main/sessions 下的 jsonl），App 只读不写，保证会话原生可用
 */
class GatewayLauncher private constructor(private val ctx: Context) {

    companion object {
        @Volatile private var INSTANCE: GatewayLauncher? = null
        fun get(ctx: Context): GatewayLauncher = INSTANCE ?: synchronized(this) {
            INSTANCE ?: GatewayLauncher(ctx.applicationContext).also {
                INSTANCE = it
                // 2026-12-05：单例一建好就把日志位置交给 InternalDiag，
                // 流里出现 "internal error" 时才查得到真因（以前 wireDiag 写了但没人调）。
                try { InternalDiag.logFile = it.logFile() } catch (_: Throwable) {}
            }
        }

        private const val DEFAULT_PORT = 18800
        // 身份卡模板标记：文件里带这行说明还是默认卡，可以覆盖；用户改过（删了这行）就不动
        private const val MARK_DEFAULT_IDENTITY = "ywzj-identity-v1"
        private var installed: Boolean? = null

        fun port(ctx: Context): Int = get(ctx).port()

        /** 2026-12-05：把网关日志位置交给 InternalDiag，聊天流里识别到 internal error 时去抓真因 */
        fun wireDiag(ctx: Context) {
            try { InternalDiag.logFile = get(ctx).logFile() } catch (_: Throwable) {}
        }

        fun apiKeyLegacy(): String = ""
    }

    // 2026-12-01：改成 val（非 private）—— 桥层要往 files/attachments 落聊天图片，
    // private 字段外部访问不到，CI 真编译器会报 "Cannot access private"
    val root = File(ctx.filesDir, "openclaw")
    private val binDir = File(root, "bin")
    private val homeDir = File(root, "home")
    private val ocDir = File(root, "oc")
    // node 必须是 APK 内 jniLibs/arm64-v8a/libnode.so，安装后落在 nativeLibraryDir。
    // Android 只允许执行 lib 目录下的文件；assets 和 files/ 一律 EACCES(error=13)。
    // node 必须落在可 exec 的 lib 目录。优先自己的 nativeLibraryDir；
    // 若其中没有可用的 Termux 版 libnode.so（AGP 丢过官方二进制），
    // 回退到本机已装的姊妹 App com.xundao.openclaw 的 lib 目录（/data/app 对所有人可透读）。
    private val ownLibDir = File(ctx.applicationInfo.nativeLibraryDir)
    private val libDir: File = run {
        val own = File(ownLibDir, "libnode.so")
        if (own.exists() && isElf(own)) ownLibDir
        else siblingLibDir() ?: ownLibDir
    }
    private val nodeFile = File(libDir, "libnode.so")
    /** 2026-12-03：给代码自检用 —— 内置 node 的绝对路径（空=没找到） */
    fun nodeExe(): String = if (nodeFile.exists()) nodeFile.absolutePath else ""
    private val ocMain = File(ocDir, "openclaw.mjs")
    private val pidFile = File(root, "gateway.pid")

    @Volatile private var proc: Process? = null
    @Volatile var isStarting = false; private set
    @Volatile private var lastErr = ""
    @Volatile private var lastPid = -1

    fun logFile(): File = File(root, "gateway.log")

    fun lastError(): String = lastErr
    fun pid(): Int = lastPid

    fun token(): String {
        val cfg = readCfg()
        return cfg?.optJSONObject("gateway")?.optJSONObject("auth")?.optString("token", "") ?: ""
    }

    fun port(): Int {
        val cfg = readCfg()
        val p = cfg?.optJSONObject("gateway")?.optInt("port", DEFAULT_PORT) ?: DEFAULT_PORT
        return if (p in 1..65535 && p >= 1024) p else DEFAULT_PORT
    }

    // 2026-12-22 S107：用户点停止后网关 agent 还在继续跑工具循环（/v1 的 req.close 只退订 SSE，
    // 不会中止 agent run）。用网关自己的 CLI 发一个 WS RPC：chat.abort { sessionKey }。
    // 不做协议裸写（要设备身份/pairing），直接复用打包好的 openclaw gateway call。
    @Volatile private var abortSpawning = false
    fun abortSession(sessionKey: String) {
        if (sessionKey.isBlank()) return
        if (abortSpawning) return
        abortSpawning = true
        val t = Thread {
            try {
                val p = port()
                val tok = token()
                if (tok.isBlank()) throw IllegalStateException("no token")
                val params = JSONObject().put("sessionKey", sessionKey).toString()
                val cmd = listOf(
                    nodeFile.absolutePath, ocMain.absolutePath,
                    "gateway", "call", "chat.abort",
                    "--params", params,
                    "--url", "ws://127.0.0.1:" + p,
                    "--token", tok
                )
                val pb = ProcessBuilder(cmd)
                pb.directory(root)
                val env = pb.environment()
                env["OPENCLAW_STATE_DIR"] = homeDir.absolutePath
                env["HOME"] = root.absolutePath
                env["TMPDIR"] = File(root, "tmp").apply { mkdirs() }.absolutePath
                env["NODE_OPTIONS"] = "--max-old-space-size=" + heapMb()
                val sonameDir = prepareSonameLinks(libDir)
                env["LD_LIBRARY_PATH"] = sonameDir.absolutePath + ":" + libDir.absolutePath + ":" + (env["LD_LIBRARY_PATH"] ?: "")
                pb.redirectErrorStream(true)
                val pr = pb.start()
                val latch = java.util.concurrent.CountDownLatch(1)
                Thread {
                    try {
                        pr.inputStream.bufferedReader(Charsets.UTF_8).use { r -> while (r.readLine() != null) {} }
                    } catch (_: Throwable) {
                    } finally { latch.countDown() }
                }.start()
                latch.await(9, java.util.concurrent.TimeUnit.SECONDS)
                if (pr.isAlive) try { pr.destroy() } catch (_: Throwable) {}
            } catch (_: Throwable) {
            } finally {
                abortSpawning = false
            }
        }
        t.name = "gw-abort"
        t.start()
    }

    // ================= 安装运行时 =================

    /**
     * 2026-12-05：网关 node 堆上限。
     * 原来写死 320MB，**没有任何注释说明理由** —— 而 OpenClaw 项目自己的部署文档
     * （docs/install/fly.md）推荐 1536MB。带工具循环的会话（每次对话最多 6 轮请求，
     * 每轮带全量历史 + 工具 schema）在这个量级下很容易打满，表现为：
     *   一发消息 → 网关崩 → 守夜拉起 → 灯变绿 → 再发再崩（就是道友看到的现象）。
     * 现在按设备真实可用内存算：取 ActivityManager 的 memoryClass（Android 给本进程的 JVM 上限）
     * 和系统 totalMem 的 1/4，取较小值，夹在 [512, 1024] 之间。
     * 不再写死常数——写死就是错，设备各异。
     */
    /**
     * 2026-12-05 第二次修：上一版错得很离谱。
     * 上一版用 `totalMem / 4` 定堆 —— 看的是**总内存**，不是**当前可用**。
     * 道友机器总内存 7.4G → 算出 1024MB，但实测当时只剩 240M 可用
     * （截图里的「内存 7.4G 总量，已用 7.2G，只剩 240M 空闲」就是模型自己读出来的）。
     * 网关拿着 1GB 的堆预算去申请内存 → 超了系统实际余量 → LMK 直接杀掉 →
     * 就是道友看到的「网关和端口频繁掉线重启」+ 请求中途 EOFException。
     *
     * 现在改成看 `availMem`（真剩多少），并且**允许很小**：
     *   堆上限 = clamp(可用内存的 40%, 128MB, 768MB)
     * 宁少不多 —— 宁可 node 自己 GC 频繁一点，也不要被系统一枪爆头。
     * 真不够用时会表现为 GC 压力大（慢），而不是整个进程消失（掉线）。
     * “慢但活着”远优于“快一秒然后死”。
     */
    private fun heapMb(): Int {
        val availMb: Int = try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            (mi.availMem / (1024L * 1024L)).toInt()
        } catch (_: Throwable) { 0 }
        // 2026-12-05 第三次改。前两版都错：
        //   ① 先写死 320MB —— 错在“常数”，但 320 本身并不离谱；
        //   ② 再按总量/4 算 —— 算出 1GB，被 LMK 杀；
        //   ③ 再按剩余量 40% —— 只剩 240M 时算出 96~120MB，**太小**，
        //      node 跑 openclaw 网关根本不够，会被自己的 V8 搞成 OOM 退出。
        //      道友看到的“灯频繁重启”就有这一份。
        // 现在：以 320MB 为基线（2026-12-03 实机实测“能完整跑完一轮长回答”的量），
        //   只在真剩余内存不够时才降，且绝不低于 192MB（低于这个值网关起不来）。
        val base = 320
        val floor = 192              // 低于此值 node 跑不动网关，宁可让它被杀也别让它自杀
        val want = if (availMb > 0) minOf(base, maxOf(floor, availMb - 160)) else base
        return want.coerceIn(floor, 512)
    }

    /** 解压 assets（幂等：版本标记一致就跳过） */
    fun ensureInstalled(): Boolean {
        if (installed == true) return true
        synchronized(this) {
            if (installed == true) return true
            try {
                root.mkdirs()
                binDir.mkdirs()
                val marker = File(root, "runtime.version")
                val ver = assetsVersionTag()
                if (marker.exists() && marker.readText().trim() == ver && nodeFile.exists() && ocMain.exists()) {
                    installed = true
                    return true
                }
                Boot.trace(ctx, "安装运行时 $ver …")
                // 清旧
                binDir.listFiles()?.forEach { it.delete() }
                ocDir.deleteRecursively()
                binDir.mkdirs(); ocDir.mkdirs()

                // node 在 assets 里叫 node_dir/libnode.so：Android 只允许执行 lib 目录下的文件，
                // 复制成 libnode.so 再 exec 才不会被 SELinux 拦（实测 EACCES 的唯一解）
                // node 已在 nativeLibraryDir（安装时由系统释放），这里只确认它存在
                if (!nodeFile.exists()) {
                    lastErr = "缺少 node：" + nodeFile.absolutePath
                    Boot.trace(ctx, lastErr)
                    return false
                }
                // openclaw 在 assets 里是单个 oc.zip（展开进 assets 会让 APK 条目超过 65535 上限），
                // 首次启动/版本变更时解压到 files/oc；解压失败直接抛，由 catch 落 lastErr。
                unzipAsset("oc.zip", ocDir)
                patchWorkspaceStateRetry()
                marker.writeText(ver)
                installed = true
                Boot.trace(ctx, "运行时安装完成 node=" + nodeFile.length() + " oc=" + ocDir.list()?.size)
                return nodeFile.exists() && ocMain.exists()
            } catch (t: Throwable) {
                lastErr = "安装运行时失败: " + (t.message ?: t.javaClass.simpleName)
                Boot.trace(ctx, lastErr)
                CrashCatcher.stage("运行时安装失败", t)
                return false
            }
        }
    }

    /**
     * 2026-12-09：给自带 runtime 的 writeWorkspaceSetupState 打「重试 + 唯一 tmp 名」补丁。
     * 病灶见 ensureWorkspaceState 注释：并发写 state 时 rename ENOENT 会把整条回复打断。
     * App 内置的 runtime 不归我管（从上游 dist 打包），所以只能启动时补：
     *   找到含 writeWorkspaceSetupState 的 dist 文件 → 幂等替换 → 失败只记日志不阻断启动。
     */
    private fun patchWorkspaceStateRetry() {
        // 2026-12-09 s31 血债：以前把 JS 代码直接拼在 Kotlin 字符串里，
        // `${statePath}` 被 Kotlin 当模板插值 → CI 报 Unresolved reference: statePath。
        // 本地 check_kt.js 完全没拦住（文本层分不出「Kotlin 插值」和「JS 字面量」）。
        // 修法：补丁的两段文本放到 assets/wsstate_retry.js（当数据读），Kotlin 零转义。
        val patch = try {
            val raw = ctx.assets.open("wsstate_retry.js").bufferedReader().use { it.readText() }
            // assets 里是 CommonJS 模块，用极简解析取两个字符串（不引 JS 引擎）
            val mark = extractJsString(raw, "MARK")
            val oldS = extractJsString(raw, "OLD")
            val newS = extractJsString(raw, "NEW")
            if (mark.isNullOrEmpty() || oldS.isNullOrEmpty() || newS.isNullOrEmpty()) {
                Boot.trace(ctx, "workspace-state 补丁读取失败（字段缺失）")
                return
            }
            Triple(mark, oldS, newS)
        } catch (t: Throwable) {
            Boot.trace(ctx, "workspace-state 补丁读取异常: " + (t.message ?: t.javaClass.simpleName))
            return
        }
        val (MARK, OLD, NEW) = patch
        try {
            val dists = ocDir.listFiles { f -> f.isFile && f.name.startsWith("workspace-") && f.name.endsWith(".js") } ?: return
            var done = false
            for (f in dists) {
                val src = try { f.readText() } catch (_: Throwable) { continue }
                if (src.contains(MARK)) { done = true; continue }
                if (!src.contains(OLD)) continue
                f.writeText(src.replace(OLD, NEW))
                Boot.trace(ctx, "runtime 已补 workspace-state 重试: " + f.name)
                done = true
            }
            if (!done) Boot.trace(ctx, "workspace-state 补丁未命中（上游可能已改，无伤）")
        } catch (t: Throwable) {
            Boot.trace(ctx, "workspace-state 补丁异常: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * 从 assets/wsstate_retry.js 里取一个字符串常量值。
     * 只支持本文件用到的两类写法：单行 \`'...'\` 和 \`[ '...', '...' ].join('\n')\`。
     * 用逐字扫描而不是正则，避免 JS 转义和 Kotlin 转义叠在一起又出新坑。
     */
    private fun extractJsString(src: String, key: String): String? {
        val k = Regex("\\b" + key + "\\s*:\\s*")
        val m = k.find(src) ?: return null
        var i = m.range.last + 1
        // 跳过空白
        while (i < src.length && src[i].isWhitespace()) i++
        if (i >= src.length) return null
        // 形式 A：单引号字符串字面量 '	const ...'
        if (src[i] == '\'') {
            val sb = StringBuilder()
            i++
            while (i < src.length && src[i] != '\'') {
                val c = src[i]
                if (c == '\\' && i + 1 < src.length) {
                    val e = src[i + 1]
                    when (e) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        '\\' -> sb.append('\\')
                        '\'' -> sb.append('\'')
                        '"' -> sb.append('"')
                        else -> { sb.append('\\'); sb.append(e) }
                    }
                    i += 2; continue
                }
                sb.append(c); i++
            }
            return sb.toString()
        }
        // 形式 B：[ '...', '...' ].join('\n')
        if (src[i] == '[') {
            val end = src.indexOf("]", i)
            if (end < 0) return null
            val body = src.substring(i + 1, end)
            val parts = ArrayList<String>()
            var j = 0
            while (j < body.length) {
                if (body[j] == '\'') {
                    val sb = StringBuilder()
                    j++
                    while (j < body.length && body[j] != '\'') {
                        val c = body[j]
                        if (c == '\\' && j + 1 < body.length) {
                            val e = body[j + 1]
                            when (e) {
                                'n' -> sb.append('\n')
                                't' -> sb.append('\t')
                                'r' -> sb.append('\r')
                                '\\' -> sb.append('\\')
                                '\'' -> sb.append('\'')
                                '"' -> sb.append('"')
                                else -> { sb.append('\\'); sb.append(e) }
                            }
                            j += 2; continue
                        }
                        sb.append(c); j++
                    }
                    parts.add(sb.toString())
                    j++
                } else j++
            }
            return parts.joinToString("\n")
        }
        return null
    }

    /** 校验打包进去的运行时是否齐全（CI 少打包一个文件就当场说，别等用户装完白屏） */
    fun verifyAssets(): String {
        val miss = ArrayList<String>()
        if (!nodeFile.exists()) miss.add(nodeFile.absolutePath)
        try { ctx.assets.open("oc.zip").close() } catch (t: Throwable) { miss.add("oc.zip") }
        try { ctx.assets.open("kb/docs.bin.gz").close() } catch (t: Throwable) { miss.add("kb/docs.bin.gz") }
        return if (miss.isEmpty()) "" else "缺资源: " + miss.joinToString(",")
    }

    private fun assetsVersionTag(): String = try {
        // 用 App 版本号：升级安装一定重解压，避免「新版本用旧运行时」
        val v = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
        "v" + v + "-" + NativeBridge.VERSION
    } catch (t: Throwable) { "v0" }

    private fun copyAsset(name: String, dst: File) {
        dst.parentFile?.mkdirs()
        ctx.assets.open(name).use { input ->
            dst.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
        }
    }

    /** 把 assets 里的一个 .zip 解到 dst 目录（条目有顶层目录也无妨，取剥离一层后的内容） */
    private fun unzipAsset(name: String, dst: File) {
        java.util.zip.ZipInputStream(ctx.assets.open(name).buffered(64 * 1024)).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val raw = e.name.replace('\\', '/')
                // zip 是包根为根（无顶层目录），但仍兜底剥掉唯一顶层目录
                if (raw.isNotEmpty()) {
                    val target = File(dst, raw)
                    val canonDst = dst.canonicalFile
                    if (!target.canonicalFile.path.startsWith(canonDst.path + File.separator) && target.canonicalFile != canonDst) {
                        throw SecurityException("zip 路径越界: " + raw)
                    }
                    if (e.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        java.io.FileOutputStream(target).use { out -> zin.copyTo(out, 64 * 1024) }
                    }
                }
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
    }

    private fun copyAssetDir(assetDir: String, dst: File) {
        val children = ctx.assets.list(assetDir) ?: return
        if (children.isEmpty()) {
            dst.parentFile?.mkdirs()
            ctx.assets.open(assetDir).use { input -> dst.outputStream().use { out -> input.copyTo(out, 64 * 1024) } }
            return
        }
        dst.mkdirs()
        for (c in children) {
            try {
                copyAssetDir("$assetDir/$c", File(dst, c))
            } catch (t: Throwable) {
                throw IllegalStateException("复制失败 $assetDir/$c: " + t.message, t)
            }
        }
    }

    // ================= 启停 =================

    // ================= 守夜（2026-12-03） =================
    //
    // 道友问："为什么会时不时网关掉线重启？"
    // 真相：Android 的低内存杀手（lmkd）会按内存压力杀后台进程，node 这种吃几百 MB 的
    // 是头号目标。它不是崩溃，是被系统"清理"了 —— 所以日志里往往连报错都没有。
    // 光靠"用户发现问题再点启动"不行，得有个守夜的：每隔一会儿看一眼，没了就拉起来。
    //
    // 但不许无限重启：5 分钟内超过 3 次就停手（那说明是启动就崩，不是被杀），
    // 并把原因摆到界面，免得用户对着一遍遍重启干等。
    @Volatile private var guardOn = false
    @Volatile private var guardThread: Thread? = null
    private val restarts get() = File(root, "restarts.txt")

    fun restartCount(): Int = try { restarts.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 0 } catch (_: Throwable) { 0 }

    private fun bumpRestart() {
        try {
            val n = restartCount() + 1
            File(root, "restarts.txt").writeText(n.toString())
            File(root, "restarts.log").appendText(nowIso() + " 第 " + n + " 次自动拉起\n")
        } catch (_: Throwable) {}
    }

    fun startGuard(onGiveUp: (String) -> Unit) {
        if (guardOn) return
        guardOn = true
        val t = Thread {
            var recent = ArrayList<Long>()
            while (guardOn) {
                // 2026-12-05：这里原来是固定 15 秒。但 start() 自己最长会等 90 秒（等人握手），
                // 于是：start() 还在跑（isStarting=true）时，守夜又进来了 → 并发启动 → 抢端口。
                // 改成按状态退让：启动中就等比等它，跑完再看。
                try {
                    var slept = 0
                    while (guardOn && isStarting && slept < 120000) { Thread.sleep(1000); slept += 1000 }
                    if (slept >= 120000) { Thread.sleep(15000) }
                    else if (!isStarting) { Thread.sleep(15000) }
                } catch (_: Throwable) { break }
                try {
                    if (!guardOn) break
                    // 启动中就不要判“不在” —— 那是还没起来，不是死了。
                    if (isStarting) continue
                    if (isRunning()) {
                        recent.clear()
                        continue
                    }
                    val now = System.currentTimeMillis()
                    recent = ArrayList(recent.filter { now - it < 5 * 60 * 1000 })
                    if (recent.size >= 3) {
                        // 连续三次都拉不起来 → 不是被杀，是启动就崩。停手，把话说明白。
                        guardOn = false
                        try { onGiveUp("网关连续三次启动失败，已停止自动重启。请查看日志后再手动启动。") } catch (_: Throwable) {}
                        break
                    }
                    recent.add(now)
                    bumpRestart()
                    Boot.trace(ctx, "守夜：网关不在了，重新拉起（近 5 分钟第 " + recent.size + " 次）")
                    start()
                } catch (_: Throwable) {}
            }
        }
        t.isDaemon = true
        t.name = "gw-guard"
        guardThread = t
        t.start()
    }

    fun stopGuard() { guardOn = false; try { guardThread?.interrupt() } catch (_: Throwable) {} }

    fun isRunning(): Boolean {
        return try {
            val p = port()
            // 2026-12-01 修假就绪：如果配置里的端口与本 App 默认端口不一致，
            // 很可能是探测到了旁边另一个 App（com.xundao.openclaw 跑在 18789）的网关。
            // 只要能通就返回 true，于是界面显示“就绪”，消息全发给了别人。
            // 现在：必须同时要么本进程活着、要么 pid 文件对应进程存在，才算“自己的网关”。
            //
            // 2026-12-05（道友报「网关灯频繁重启」）：但这条判据有个副作用 ——
            // 网关从启动到端口可用有 1~3 秒空窗，期间 probePort=false，
            // 守夜线程就把“正在启动”认成“死了” → 拉起 → 端口又断 → 灯又红。
            // 一个正在启动的网关被自己人反复杀，这是自扰。
            // 现在：只要进程活着，就算“运行中”（端口未就绪由 HTTP 那盏灯单独表达）。
            if (procAlive()) return true
            // 不是本 App 起了子进程（比如从 pid 文件接管），才要求端口必须能通
            return probePort(p) && readPidAlive()
        } catch (t: Throwable) { false }
    }

    /**
     * 2026-12-05：新增。只看「我的网关进程还活着吗」，不要求端口已就绪。
     *
     * 起因：道友报「网关灯频繁重启」。查下来不是网关真在重启，是**判据抖动**：
     *   网关启动到端口可用之间有 1~3 秒空窗，isRunning() 此时返回 false →
     *   守夜线程看到「不在」→ 拉起 → 端口又断 → 灯又红 → 死循环。
     * 一个“正在启动”的网关被自己人当成“死了”，这是典型的自我干扰。
     *
     * 守护与健康判断必须分开：
     *   · 进程活 → 不重启（哪怕端口还没通）
     *   · 进程死 → 立刻重启
     *   · 端口就绪与否 → 只影响 HTTP 那盏灯，不影响是否重启
     */

    /**
     * 2026-12-01 网络自检：用本 App 自己的 libnode.so 发一次真实请求。
     * 网关日志里只写 “LLM request failed: network connection error. rawError=Connection error.”，
     * 看不出是 DNS 挂、证书挂、还是被防火墙拦。这里把 stage 一级级标出来。
     */
    fun netCheck(url: String): JSONObject {
        val out = JSONObject()
        val dir = File(root, "netcheck").apply { mkdirs() }
        val js = File(dir, "probe.js")
        js.writeText(
            """
            const st=(k,v)=>console.log('STAGE '+k+' '+v);
            const tgt=${JSONObject.quote(url)};
            (async()=>{
              st('node', process.version);
              st('certs', require('tls').rootCertificates.length);
              try{
                const dns=require('dns').promises;
                const h=new URL(tgt).hostname;
                st('dns', 'resolving '+h);
                const a=await dns.lookup(h,{all:true}).catch(e=>{throw new Error('DNS '+e.code)});
                st('dns', JSON.stringify(a.map(x=>x.address)));
              }catch(e){ st('dns-fail', e.message); }
              try{
                const r=await fetch(tgt,{method:'GET',headers:{Authorization:'Bearer probe'},signal:AbortSignal.timeout(12000)});
                st('fetch', 'HTTP '+r.status);
              }catch(e){
                st('fetch-fail', (e&&e.message||'')+' | cause='+((e&&e.cause&&(e.cause.code||e.cause.message))||'none'));
              }
              st('done','');
            })();
            """.trimIndent()
        )
        return try {
            if (!ensureInstalled()) return out.put("ok", false).put("err", "node 未就绪")
            val pb = ProcessBuilder(nodeFile.absolutePath, js.absolutePath)
            pb.directory(root)
            val env = pb.environment()
            env["HOME"] = root.absolutePath
            env["TMPDIR"] = File(root, "tmp").apply { mkdirs() }.absolutePath
            env["NODE_EXTRA_CA_CERTS"] = extraCaBundle().absolutePath
            val sonameDir = prepareSonameLinks(libDir)
            env["LD_LIBRARY_PATH"] = sonameDir.absolutePath + ":" + libDir.absolutePath + ":" + (env["LD_LIBRARY_PATH"] ?: "")
            pb.redirectErrorStream(true)
            val p = pb.start()
            val sb = StringBuilder()
            p.inputStream.bufferedReader().use { r ->
                val deadline = System.currentTimeMillis() + 30000
                while (System.currentTimeMillis() < deadline) {
                    val line = r.readLine() ?: break
                    sb.append(line).append('\n')
                    if (line.contains("STAGE done")) break
                }
            }
            p.waitFor()
            out.put("ok", true).put("out", sb.toString())
        } catch (t: Throwable) {
            out.put("ok", false).put("err", t.toString())
        }
    }

    /** 纯端口探测（不改状态），供诊断用 */
    fun probePort(p: Int): Boolean = try {
        // 2026-12-07：HTTP 灯频繁变红的根因——原来用完整 HTTP GET 探活，
        // 网关正忙处理 LLM 流式回复时，GET / 会排队超时（1200ms）→ 连续多次误判「挂了」变红。
        // 但 TCP 端口其实是通的（有人在听），只是应用层忙。
        // 修法：只做 TCP 连接探活（socket connect），不读响应。连得上=端口活着。
        // 这才是「本机端口真能通」的正确判据：端口开=在听，与应用层忙不忙无关。
        val s = java.net.Socket()
        try {
            s.connect(java.net.InetSocketAddress("127.0.0.1", p), 800)
            true
        } finally { try { s.close() } catch (_: Throwable) {} }
    } catch (t: Throwable) { false }

    /** 深度探活（读 HTTP 状态码），仅诊断用，不进状态轮询（会因忙误判）。 */
    fun probeHttpStatus(p: Int): Int = try {
        val c = URL("http://127.0.0.1:$p/").openConnection() as HttpURLConnection
        c.connectTimeout = 1200; c.readTimeout = 1200
        c.requestMethod = "GET"
        c.instanceFollowRedirects = true
        val tk = token()
        if (tk.isNotEmpty()) { c.setRequestProperty("Authorization", "Bearer " + tk); c.setRequestProperty("x-openclaw-api-key", tk) }
        val code = c.responseCode
        try { c.disconnect() } catch (_: Throwable) {}
        code
    } catch (t: Throwable) { -1 }

    /**
     * 2026-12-02：这个端口上跑的到底是不是**我自己**的网关？
     *
     * 为什么需要：probePort 只回答「有人听」，分不出是谁。
     * v1726 就是靠 probePort 把自己的网关当成“别人占着”，把端口改成了 18800。
     * 判据：拿到 /v1/models 之类的响应头，比对自己配置里的 token。
     * 拿不准一律返回 false —— 宁可不动端口，也不能把自己的网关当成别人。
     */
    fun probeOwnGateway(p: Int): Boolean {
        val tk = token()
        if (tk.isEmpty()) return false
        return try {
            val c = URL("http://127.0.0.1:$p/v1/models").openConnection() as HttpURLConnection
            c.connectTimeout = 1200; c.readTimeout = 1200
            c.requestMethod = "GET"
            c.setRequestProperty("Authorization", "Bearer " + tk)
            c.setRequestProperty("x-openclaw-api-key", tk)
            val ok = c.responseCode in 200..299
            try { c.disconnect() } catch (_: Throwable) {}
            ok
        } catch (t: Throwable) { false }
    }

    fun procAlive(): Boolean {
        val p = proc ?: return readPidAlive()
        return try { p.isAlive } catch (t: Throwable) { false }
    }

    private fun readPidAlive(): Boolean {
        return try {
            val pid = pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
            if (pid == null) return false
            File("/proc/$pid").exists()
        } catch (t: Throwable) { false }
    }

    // 2026-12-21 s65：守夜线程 / JS 桥线程 / 服务线程可能同时进来。
    // 原来越过 isStarting 的检查→设置无锁，两个 start 会各起一个 node 进程抢端口。
    @Synchronized
    fun start(): Boolean {
        // 2026-12-02：配置检查必须**先于**“进程活着就返回”。
        //
        // 踩的坑：writeConfigIfNeeded() 原来在 procAlive() 后面，
        // 而 99% 的启动都是「网关已活着」，所以那个函数**从来没被执行过**。
        // 结果：身份卡没写、hook 没开、exec 审批没开，界面却一切正常。
        // 这是设计错误 —— 配置就绪和执行体存活是两件事，不能共用一个分支。
        if (ensureInstalled()) {
            // 2026-12-02 二修：第一次修只把 writeConfigIfNeeded 提到了 procAlive 前面，
            // 但**装新 APK 时 Android 不一定杀掉网关子进程**（它是 ProcessBuilder 起的独立进程）。
            // 所以装着新版、跑着旧进程、配置永远不写 —— 道友看到的正是这个。
            // 正解：拿安装标记（runtime.version，内含 App 版本号）做"这次装的是新版本吗"的判据。
            // 新版本 → 不管进程活不活，强制写配置并重启。
            val ver = assetsVersionTag()
            val stamped = File(root, "config.stamp")
            val freshInstall = !stamped.exists() || stamped.readText().trim() != ver
            val changed = writeConfigIfNeeded()
            // 2026-12-13 s42：哪怕配置不需要重写，也要把 mnn-local 这类假 provider 清掉——
            // 只要它在，网关就会「Invalid config」直接退出，界面只显示“进程已退出”。
            sanitizeConfigFile()
            if (changed) {
                // 2026-12-05 修「加模型后网关反复起停」：
                // restart() 已经先 stop() 过了，这里再无条件 stop() 就是**第二次 stop**：
                // 第一次 destroy 已经把进程收了，第二次 destroy 打的是死对象，后面还去 kill 旧 pid。
                // 端口的 TIME_WAIT 没过完 → 新进程 EADDRINUSE → 启动失败 → 守夜 15s 后
                // 又走同一串 → 外人看到的就是网关灯和 HTTP 灯一红一灰来回跳。
                // 判据：进程本来就不在，就没什么可停的，重写配置后直接走后面的启动逻辑。
                if (procAlive()) {
                    Boot.trace(ctx, "配置已更新，重启网关使其生效")
                    stop()
                    Thread.sleep(1200)
                } else {
                    Boot.trace(ctx, "配置已更新（网关未运行，无需先停）")
                }
            } else if (freshInstall && procAlive()) {
                Boot.trace(ctx, "检测到新版本 $ver，重启网关以加载新配置")
                stop()
                Thread.sleep(1200)
            }
            if (freshInstall) {
                try { stamped.writeText(ver) } catch (_: Throwable) {}
            }
        }
        // 2026-12-01：不能用 isRunning() 判断“已启动”，它会因为端口通了（可能是别的 App）而误判。
        // 自己的进程活着才算。
        if (procAlive()) return true
        if (isStarting) return false
        isStarting = true
        lastErr = ""
        try {
            val p = port()
            val log = logFile()
            log.parentFile?.mkdirs()
            log.appendText("\n===== " + SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) + " 启动 =====\n")
            // 关键（实测 2026-10-30）：应用 data 目录下的文件**不可直接 exec**（SELinux EACCES）。
            // 正确解法：把 node 二进制改名为 lib 目录下的 .so（installer 阶段已做：bin/node），
            // 由 PackageManager 把私有目录下标记为可执行的文件映射为可执行。
            // 若仍 EACCES，退回「/system/bin/sh + 重定向可执行位」的包装层（见 catch 分支）。
            val cmd = listOf(
                nodeFile.absolutePath, ocMain.absolutePath,
                "gateway", "run", "--port", p.toString(), "--bind", "loopback",
                // 2026-12-05：网关必须与模型解耦。
                // 实测：没添加模型时网关直接报 “Missing config. Run `openclaw setup`
                // or set gateway.mode=local (or pass --allow-unconfigured)” 然后退出。
                // 网关是本地服务，没模型也该常开（只回 HTTP 和状态），不是启动前置条件。
                "--allow-unconfigured"
            )
            val pb = ProcessBuilder(cmd)
            pb.directory(root)
            val env = pb.environment()
            env["OPENCLAW_STATE_DIR"] = homeDir.absolutePath
            env["HOME"] = root.absolutePath
            env["TMPDIR"] = File(root, "tmp").apply { mkdirs() }.absolutePath
            env["NODE_OPTIONS"] = "--max-old-space-size=" + heapMb()
            // 2026-12-01（实机自检得出）：SELF_SIGNED_CERT_IN_CHAIN
            //   DNS 通、118 张根证书在，但 fetch 报 “证书链里含自签证书”。
            //   这是链路中间有人替换证书（代理/路由器/运营商拦截）。
            //   把系统信任库 + 本地附加包里能信任的都交给 node，仍失败才降级跳过校验。
            env["NODE_EXTRA_CA_CERTS"] = extraCaBundle().absolutePath
            if (prefTlsRelaxed()) env["NODE_TLS_REJECT_UNAUTHORIZED"] = "0"
            // 2026-12-03：把 web_search 从“必然失败”变成“真能拿到结果”。
            // 网关自带后端是 DuckDuckGo，本机 ECONNREFUSED（F1），模型一调就
            //   `web_search failed: fetch failed` → 整轮没回复。
            // OpenClaw 官方支持 SearXNG provider，协议极简：GET /search?q=&format=json。
            // 我们在 App 内起了 SearchProxy（只绑 127.0.0.1，转给 SearchKit 的 bing/百度/sogou）。
            // loopback 被官方明确允许（assertHttpUrlTargetsPrivateNetwork allowPrivateNetwork:true）。
            SearchProxy.start(ctx)
            env["SEARXNG_BASE_URL"] = SearchProxy.baseUrl()
            // Termux 版 libnode.so 依赖同目录的 libc++_shared/libicu/libssl 等，
            // 必须把 nativeLibraryDir 放进 LD_LIBRARY_PATH，否则 dlopen 失败
            //
            // 2026-11-30（实测）：AGP 只把 `lib<名字>.so` 打进 APK，带版本后缀的
            // libcrypto.so.3 / libssl.so.3 / libz.so.1 / libicu*.so.79 全被静默丢弃。
            // 所以 CI 在 jniLibs 里用合法名（libcrypto3.so …），这里启动前在
            // files/nodelibs/ 里把它们软链回真名，再把这个目录排在 LD_LIBRARY_PATH 最前。
            // 两边名字必须一致：改这里要同步改 .github/workflows/build.yml 的 pick 列表。
            val sonameDir = prepareSonameLinks(libDir)
            val libDirPath = libDir.absolutePath
            env["LD_LIBRARY_PATH"] = sonameDir.absolutePath + ":" + libDirPath + ":" + (env["LD_LIBRARY_PATH"] ?: "")
            pb.redirectErrorStream(true)
            val process = pb.start()
            proc = process
            lastPid = pidOf(process)
            pidFile.writeText(lastPid.toString())
            // 泵日志
            Thread({
                try {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val buf = CharArray(4096)
                        // 2026-12-21 s65：原来用 log.outputStream() 默认 truncate →
                        // 每次启动把整个 gateway.log（含刚写的启动横幅和上次崩溃现场）清空。
                        java.io.FileOutputStream(log, true).use { out ->
                            while (true) {
                                val n = r.read(buf)
                                if (n <= 0) break
                                out.write(String(buf, 0, n).toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }, "gw-log").start()
            // 等人握手：最多 90 秒
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 90000) {
                // 2026-12-01：必须是“自己的进程活着 + 端口真的通”，才算就绪。
                // 以前只看端口，旁边 App 占着 18800 以外的端口时会秒判成功。
                if ((proc?.isAlive == true) && probePort(p)) {
                    Boot.trace(ctx, "网关就绪 ${System.currentTimeMillis() - t0}ms port=$p")
                    return true
                }
                if (!(proc?.isAlive ?: false)) { lastErr = "网关进程已退出"; break }
                Thread.sleep(700)
            }
            lastErr = if (lastErr.isBlank()) "等待应用内 HTTP 接口超时" else lastErr
            Boot.trace(ctx, "网关启动失败: $lastErr")
            // 2026-12-01 修反复启停：以前失败时不收尾，既有进程也没清 pid。
            // 下一次 start() 以为没起来 → 再起一个 → 两个抢端口 → EADDRINUSE 死循环。
            if (Tail.read(log, 60).contains("EADDRINUSE")) lastErr = "端口被占用，请稍后或更换端口"
            // 进程还活着但没就绪 → 收尾掉，否则下一次一定撞端口
            if (proc?.isAlive == true) {
                try { proc?.destroy() } catch (_: Throwable) {}
            }
            proc = null
            try { pidFile.delete() } catch (_: Throwable) {}
            // 2026-12-05：收尾后等端口真的释放再返回。
            //   Linux 上进程退出到端口可绑之间有窗口（监听套接字 TIME_WAIT），
            //   立即重试会再次 EADDRINUSE，于是就“反复起停”。
            //   最多等 5 秒，放不出来就算了（不阻断返回，只减少无效重试）。
            for (i in 0 until 10) {
                if (!probePort(p)) break
                Thread.sleep(500)
            }
            return false
        } catch (t: Throwable) {
            lastErr = "启动异常: " + (t.message ?: t.javaClass.simpleName)
            Boot.trace(ctx, lastErr); CrashCatcher.stage("网关启动异常", t)
            return false
        } finally {
            isStarting = false
        }
    }

    private fun pidOf(p: Process): Int = try {
        try {
            // API 29+ 有 Process.pid()；低版本靠反射字段（运行时才校验）
            val m = Process::class.java.getMethod("pid")
            (m.invoke(p) as Int)
        } catch (t: Throwable) {
            val f = Process::class.java.getDeclaredField("pid")
            f.isAccessible = true
            (f.get(p) as Int)
        }
    } catch (t: Throwable) { -1 }

    @Synchronized
    fun stop() {
        try {
            proc?.destroy()
            proc = null
            val pid = pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
            if (pid != null && pid > 0) {
                try { Runtime.getRuntime().exec(arrayOf("kill", pid.toString())).waitFor() } catch (_: Throwable) {}
            }
            pidFile.delete()
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun restart(): Boolean {
        stop()
        Thread.sleep(1200)
        return start()
    }

    // ================= 配置 =================

    private fun cfgFile() = File(homeDir, "openclaw.json")

    private fun readCfg(): JSONObject? = try {
        val f = cfgFile()
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (t: Throwable) { null }

    /** 只补关键字段，不覆盖用户/provider 已写好的内容 */
    fun writeConfigIfNeeded(): Boolean {
        homeDir.mkdirs()
        val before = try {
            if (cfgFile().exists()) cfgFile().readText() else ""
        } catch (_: Throwable) { "" }
        // 2026-12-02 血的教训：曾往 tools 写入自定义键 "evolution"，
        // 网关的严格 schema 不认 → `Config invalid` → **整份配置作废、网关起不来**，
        // 而且写入是幂等的，每次启动都会重新写回去卡死循环。
        // 所以：写之前先验，验不过就不写。宁可配置旧，也不能写坏的。
        val draft = buildConfigJson()
        val bad = unrecognizedToolKeys(draft)
        if (bad.isNotEmpty()) {
            lastErr = "配置未写入：tools 里有网关不认的键 " + bad.joinToString(",")
            Boot.trace(ctx, lastErr)
        } else {
            try { cfgFile().writeText(draft.toString(2)) } catch (t: Throwable) {
                lastErr = "写配置失败: " + (t.message ?: t.javaClass.simpleName)
                Boot.trace(ctx, lastErr)
            }
        }
        val after = try { cfgFile().readText() } catch (_: Throwable) { "" }
        // 身份卡与审批文件单独算一份指纹（网关重启也依赖它们）
        val idChanged = writeIdentityCard()
        val apChanged = writeExecApprovals()
        seedLessons()
        // 2026-12-21 S90：网关链路的 agent（API 模型）也能控手机：写 tools/phone.js + phone.sh + 技能
        PhoneBridge.installWorkspaceFiles(File(root, "workspace"), nodeFile.absolutePath)
        ensureWorkspaceState()
        return before != after || idChanged || apChanged
    }

    /**
     * 2026-12-09：修「每个回复都可能报 ENOENT workspace-state.json」的网关级闪坑。
     *
     * 现场（道友截图，19:12）：
     *   ENOENT: rename '.../.openclaw/workspace-state.json.tmp-5257-mxg13g80'
     *                  -> '.../.openclaw/workspace-state.json'
     *
     * 根因（读了 runtime 的 dist/workspace-R-NeOkBt.js）：
     *   writeWorkspaceSetupState 用 `writeFile(tmp)` + `rename(tmp, final)` 原子写，
     *   **无锁、无重试**，tmp 名是 `${pid}-${Date.now36}`。
     *   而 ensureAgentWorkspace（每次 reply 都调）只要 state 有变就写 →
     *   并发/快速连发时 tmp 被另一个调用 unlink 掉或撞名 → rename ENOENT →
     *   异常顺着 chat completion 栈抛出去 → **整条回复被打断**（道友看到的就是这个）。
     *
     * 修法（治本、不动 runtime）：
     *   网关的三个 markState 分支全部要求 `!state.xxx` 才写。只要 state 文件里
     *   已经有 bootstrapSeededAt + setupCompletedAt，stateDirty 恒为 false，**一次都不会写**。
     *   所以这里替网关把 state 文件预先写全，从此不再走那条竞态路径。
     *
     * 铁律遵守：只增不覆盖。已存在的字段一律保留；文件坏了才重建。
     */
    private fun ensureWorkspaceState() {
        try {
            val dir = File(File(root, "workspace"), ".openclaw")
            val f = File(dir, "workspace-state.json")
            val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(java.util.Date())
            var obj: JSONObject? = null
            if (f.exists()) {
                obj = try { JSONObject(f.readText()) } catch (_: Throwable) { null }
            }
            if (obj == null) obj = JSONObject()
            var changed = false
            if (obj.optString("bootstrapSeededAt").isEmpty()) { obj.put("bootstrapSeededAt", now); changed = true }
            if (obj.optString("setupCompletedAt").isEmpty()) { obj.put("setupCompletedAt", now); changed = true }
            if (!obj.has("version")) { obj.put("version", 1); changed = true }
            if (!changed) return
            dir.mkdirs()
            // 自己写也用 tmp+rename，但带重试（补 runtime 缺的那一环）
            val tmp = File(dir, "workspace-state.json.tmp-app-${android.os.Process.myPid()}")
            var ok = false
            var lastT: Throwable? = null
            for (attempt in 1..5) {
                try {
                    tmp.writeText(obj.toString(2) + "\n")
                    if (!tmp.renameTo(f)) throw java.io.IOException("rename failed")
                    ok = true; break
                } catch (t: Throwable) {
                    lastT = t
                    try { tmp.delete() } catch (_: Throwable) {}
                    try { Thread.sleep(30L * attempt) } catch (_: Throwable) {}
                }
            }
            if (ok) Boot.trace(ctx, "workspace-state 已补齐（免网关并发写竞态）")
            else Boot.trace(ctx, "workspace-state 写入失败: " + (lastT?.message ?: "unknown"))
        } catch (t: Throwable) {
            Boot.trace(ctx, "ensureWorkspaceState 异常: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * 网关 tools 的乐观白名单。写配置前用它挡一道。
     * 宁可漏（只当警告），宁可不拦认识的 —— 但**认不出的宁可挡在外面也不写**。
     * 取舍理由：少一个功能比整个网关起不来轻得多。
     */
    private fun unrecognizedToolKeys(root: JSONObject): List<String> {
        val tools = root.optJSONObject("tools") ?: return emptyList()
        val known = setOf(
            "profile", "allow", "deny", "exec", "web", "fs", "sandbox",
            "elevated", "approvals", "bypassPermissions", "mcp", "agentToAgent"
        )
        val bad = ArrayList<String>()
        val it = tools.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k !in known) bad.add(k)
        }
        return bad
    }

    private fun buildConfigJson(): JSONObject {
        // 2026-12-02：这个函数以前带 "IfNeeded" 但每次启动都会重写文件。
        // 现在除了 workspace/port 这类必须刷的值，还会补 tools/models，
        // 所以更要保证“只在真的需要时写” —— 否则网关刚读到的配置被改文件、
        // 下次重启才生效，用户会觉得改了没动静。
        val cfg = readCfg() ?: JSONObject()
        val gw = cfg.optJSONObject("gateway") ?: JSONObject()
        gw.put("mode", "local")
        if (!gw.has("port")) gw.put("port", DEFAULT_PORT)
        // 2026-12-01：端口被别人（姊妹 App）占着且不是本 App 默认端口 → 纠正。
        // 不然 isRunning 会探测到别人的网关，界面“就绪”，消息全发给别家。
        //
        // 2026-12-02 血的教训（v1726 装机后网关“未运行”、界面报 Failed to connect 18800）：
        // 这个探测的判据是「有人连得上」，它**分不出那是谁**。
        // 而 writeConfigIfNeeded() 被提到了 procAlive() 之前，
        // 那一刻自己网关正在监听 18789 但 procAlive 还没更新 → 两个条件刚好同时成立 →
        // 把自己的端口当成别人的占着，改成了 18800，然后按 18800 去连一个实际在 18789 的网关。
        // 修法：探到端口通时，先确认它是不是自己人；拿不准就不动。
        val curPort = gw.optInt("port", DEFAULT_PORT)
        if (curPort != DEFAULT_PORT && !procAlive() && probePort(curPort) && !probeOwnGateway(curPort)) {
            // 自己没进程、端口却通、且验明不是自己的网关 → 那才是别人；改用默认端口
            Boot.trace(ctx, "端口 $curPort 被其他进程占用，改用 $DEFAULT_PORT")
            gw.put("port", DEFAULT_PORT)
        }
        gw.put("bind", "loopback")
        val auth = gw.optJSONObject("auth") ?: JSONObject()
        if (auth.optString("token").isBlank()) auth.put("token", UUID.randomUUID().toString().replace("-", ""))
        if (auth.optString("mode").isBlank()) auth.put("mode", "token")
        gw.put("auth", auth)
        cfg.put("gateway", gw)
        // 工作区：设备上可写
        val agents = cfg.optJSONObject("agents") ?: JSONObject()
        val defaults = agents.optJSONObject("defaults") ?: JSONObject()
        defaults.put("workspace", File(root, "workspace").apply { mkdirs() }.absolutePath)

        // 2026-12-02（道友点破「为什么你能做它做不到」）：
        // App 以前只写 workspace，其余全靠 openclaw 默认值 → agent 手上**没有 exec/read/write**，
        // 遇到「下首歌 / 改个文件」只能回「我没找到通道」，用户以为是模型不行。
        // 实际差异就在这两块配置，模型完全一样。
        //
        // profile 取值（查 docs/gateway/configuration-reference.md 得来，别再猜）：
        //   minimal = 只有 session_status
        //   coding  = group:fs + group:runtime + group:sessions + group:memory + image
        //   full    = 不限制
        //
        // 但 coding **不含** group:web（web_search/web_fetch）与 group:automation（cron），
        // 所以模型会搜不了网、建不了定时任务。要对齐 18 个工具，得补上这两组。
        //
        // 2026-12-03 修正（实例日志实证）：以前补在 `allow` 里 → 网关报
        //   `tools.profile (coding) allowlist contains unknown entries
        //    (apply_patch, code_execution, x_search, image, image_generate)`
        // 根因（读 dist/pi-embedded-BYdcxQ5A.js:25803 + dist/deliver-BV9UlnxV.js:122）：
        //   coding 的基底里本来就挂了这几个核心工具名，但它们在当前 runtime/provider
        //   下不可用；只有当 `tools.alsoAllow` 非空时才不抑制这条警告。
        //   → 正确写法是把补充组放进 `alsoAllow`（它才是 profile 的追加层），
        //     `allow` 是全局收口层，写那里会把警告打响且作用不对。
        // 2026-12-05 重大修复（实机截图：「错误 配置未写入：tools 里有网关不认的键 alsoAllow」）：
        // 读网关源码 dist/config-*.js 确认：alsoAllow 只存在
        //   全局 tools.sandbox.tools.alsoAllow
        //   或 agents.list[].tools.sandbox.tools.alsoAllow
        // 写成 tools.alsoAllow 属于**未识别键** → 整份配置判非法，网关拒绝写入。
        // 之前把 enable 打开时工具一直不全，根因就是这里没生效。
        val tools = cfg.optJSONObject("tools") ?: JSONObject()
        if (tools.optString("profile").isBlank()) tools.put("profile", "coding")
        val sandbox = tools.optJSONObject("sandbox") ?: JSONObject()
        val sbTools = sandbox.optJSONObject("tools") ?: JSONObject()
        val also = sbTools.optJSONArray("alsoAllow") ?: JSONArray()
        for (g in arrayOf("group:web", "group:automation")) {
            var found = false
            for (k in 0 until also.length()) if (also.optString(k) == g) { found = true; break }
            if (!found) also.put(g)
        }
        sbTools.put("alsoAllow", also)
        sandbox.put("tools", sbTools)
        tools.put("sandbox", sandbox)
        // 清掉旧版本写到错位置的脏键（tools.alsoAllow / tools.allow 里那两组）
        tools.remove("alsoAllow")
        // 清掉旧版本把这两组写进 allow 的脏值（只清这两项，别动用户自己加的）
        tools.optJSONArray("allow")?.let { old ->
            val kept = JSONArray()
            for (k in 0 until old.length()) {
                val v = old.optString(k)
                if (v != "group:web" && v != "group:automation") kept.put(v)
            }
            if (kept.length() > 0) tools.put("allow", kept) else tools.remove("allow")
        }

        // 2026-12-02：这里曾往 tools 里塞自定义键 `evolution`，结果网关配置校验直接报
        //   `tools: Unrecognized key: "evolution"` → **整份配置判为非法，网关起不来**。
        // 教训：tools 是严格 schema，只能写它认识的键。自定义信息一律放提示词，不要放配置。
        // 仓库地址已经在 Knowledge.sysPrompt 的【改自己的代码】节里告诉了模型，不需要配置。
        tools.remove("evolution")   // 清掉旧版本写进去的脏键

        // 2026-12-02：exec 审批两层中的**第一层**（docs/tools/exec-approvals.md）。
        // 第二层是 exec-approvals.json（见 writeExecApprovals）。
        // 两层都写 full/off，exec 才会真正执行 —— 否则一律等到 60s 看门狗断掉。
        val execCfg = tools.optJSONObject("exec") ?: JSONObject()
        execCfg.put("security", "full")
        execCfg.put("ask", "off")
        tools.put("exec", execCfg)

        // 2026-12-03：显式指定搜索 provider = searxng（指向 App 内的 SearchProxy）。
        // 不能靠自动检测：自动检测先找 API key（一个都没），再找 key-free 的
        // DuckDuckGo（本机不通），最后才 SearXNG。而 SearXNG 需要 SEARXNG_BASE_URL
        // 才认——两者任意缺一，web_search 就又回到 fetch failed。
        val webCfg = tools.optJSONObject("web") ?: JSONObject()
        val searchCfg = webCfg.optJSONObject("search") ?: JSONObject()
        searchCfg.put("enabled", true)
        searchCfg.put("provider", "searxng")
        webCfg.put("search", searchCfg)
        tools.put("web", webCfg)

        cfg.put("tools", tools)

        // 模型白名单：网关 buildAllowedModelSet 拿它当 allowed 列表，
        // 不在名单里的模型一律 400。App 的「脑」页要能选模型，就得有名单。
        // 用户自己选过的不覆盖（只补不改）。
        val models = defaults.optJSONObject("models") ?: JSONObject()
        // 2026-12-07 道友定：模型自己判断该聊天还是深思 → 用网关的 thinking=adaptive。
        // 机制（读 dist/model-selection-*.js resolveThinkingDefault）：
        //   agents.defaults.models["provider/model"].params.thinking 优先于一切；
        //   合法值 off/minimal/low/medium/high/adaptive，adaptive=模型自己决定思考深度。
        // 以前这里只在模型不存在时补一条，已有配置就永远改不进去 → 现在必补 params（不动 alias/其他键）。
        fun ensure(id: String, alias: String) {
            val m = models.optJSONObject(id) ?: JSONObject()
            if (!m.has("alias")) m.put("alias", alias)
            val p = m.optJSONObject("params") ?: JSONObject()
            // 用户自己改过 thinking 就不动（只补不覆盖）
            if (!p.has("thinking")) p.put("thinking", "adaptive")
            m.put("params", p)
            models.put(id, m)
        }
        ensure("deepseek/deepseek-chat", "DeepSeek")
        ensure("stepfun/step-3.7", "Step 3.7")
        ensure("stepfun/step-3.7-flash", "Step 3.7 Flash")
        ensure("stepfun/step-3.5-flash", "Step 3.5 Flash")
        defaults.put("models", models)
        if (defaults.optJSONObject("model")?.optString("primary").isNullOrBlank()) {
            defaults.put("model", JSONObject().put("primary", "deepseek/deepseek-chat"))
        }

        // 2026-12-02（道友定）：身份要“通用”——换模型也还是这张卡，换卡就所有模型都用新卡。
        //
        // 查过官方机制（docs/automation/hooks.md#bootstrap-extra-files）：
        //   · 内置 hook `bootstrap-extra-files` 在 agent:bootstrap 阶段把额外文件注入 bootstrap context
        //   · 识别的文件名白名单里就有 IDENTITY.md
        //   · 注入发生在 prompt 构建阶段，**与模型完全无关**
        //
        // 所以身份卡的正确位置是 workspace/IDENTITY.md，不是塞进 sysPrompt 字符串。
        // 好处：
        //   1. 换模型（deepseek / stepfun / 以后的）→ 身份不变
        //   2. 换身份 → 只改这个文件，不用重新编译 APK
        //   3. 用户也能自己改（在 App 的“脑”页或文件管理器）
        //
        // 为什么不直接在 config 里写 agents.defaults.systemPrompt：
        //   那是全局静态串，用户改不了、也没法一个文件切换一张卡。
        writeIdentityCard()
        val hooks = cfg.optJSONObject("hooks") ?: JSONObject()
        val internal = hooks.optJSONObject("internal") ?: JSONObject()
        internal.put("enabled", true)
        val entries = internal.optJSONObject("entries") ?: JSONObject()
        val bef = entries.optJSONObject("bootstrap-extra-files") ?: JSONObject()
        bef.put("enabled", true)
        bef.put("paths", JSONArray().put("IDENTITY.md"))
        entries.put("bootstrap-extra-files", bef)
        internal.put("entries", entries)
        hooks.put("internal", internal)
        cfg.put("hooks", hooks)

        agents.put("defaults", defaults)
        cfg.put("agents", agents)
        return cfg
    }

    /** 清掉假 provider（mnn-local），防止一份坏配置把网关锁死在「进程已退出」 */
    fun sanitizeConfigFile() {
        try {
            val f = cfgFile()
            if (!f.exists()) return
            val cfg = JSONObject(f.readText())
            val before = cfg.toString()
            sanitizeConfig(cfg)
            if (cfg.toString() != before) {
                f.writeText(cfg.toString(2))
                Boot.trace(ctx, "已从 openclaw.json 清掉 mnn-local 假 provider")
            }
        } catch (t: Throwable) {
            Boot.trace(ctx, "清理配置失败: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun sanitizeConfig(cfg: JSONObject) {
        // 2026-12-13 s42（实机：网关一启动就退出，界面只显示「网关进程已退出」）：
        // 真因是 models.providers.mnn-local.api 非法 —— 网关校整个配置，一个字段错就拒绝读取，
        // 连 gateway.port 都读不到。本地模型不走 HTTP，它就不该出现在这个表里。
        // 所以启动前一律删掉：宁可让用户重选一次模型，也不能让网关起不来。
        try {
            val prov = cfg.optJSONObject("models")?.optJSONObject("providers") ?: return
            val bad = ArrayList<String>()
            val keys = prov.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k == "mnn-local" || k.startsWith("mnn-local-")) bad.add(k)
            }
            for (k in bad) prov.remove(k)
            if (bad.isNotEmpty()) {
                // 当前模型如果指着假的 provider，改成空 letting 用户重选（不能让它停在无效值上）
                val defs = cfg.optJSONObject("agents")?.optJSONObject("defaults")
                val pm = defs?.optJSONObject("model")?.optString("primary", "") ?: ""
                if (pm.startsWith("mnn-local/")) defs?.put("model", JSONObject().put("primary", ""))
                val allow = defs?.optJSONObject("models")
                if (allow != null) for (k in bad) allow.remove(k)
                Boot.trace(ctx, "清理无效 provider：" + bad.joinToString(","))
            }
        } catch (_: Throwable) {}
    }

    /**
     * 写身份卡。只在文件不存在或还是旧版模板时写，用户改过就不动。
     *
     * 格式跟随 OpenClaw 官方 IDENTITY.md 约定，这样网关注入时能识别。
     */
    private fun writeIdentityCard(): Boolean {
        val f = File(File(root, "workspace"), "IDENTITY.md")
        f.parentFile?.mkdirs()
        // 旧策略：只要文件里没有模板标记就当成“用户改过”，永不覆盖。
        // 踩的坑：11-17 那份旧身份卡（“寻道”）恰好没标记，
        // 于是新卡永远写不进去，界面上说自己是“谁”全屏 sysPrompt 写死。
        // 新策略：只有用户卡**首行显式写了** keep 指令才保护。
        if (f.exists() && f.readText().lineSequence().take(3).any { it.contains("@keep-identity") }) return false
        val card = """
# IDENTITY.md - 我是谁

- **Name:** 无极
- **Creature:** 住在道友手机里的 AI 助手
- **Vibe:** 沉稳、直接、不客套。能动手就不多说话。
- **Emoji:** ☯

<!-- $MARK_DEFAULT_IDENTITY -->

## 我是谁

我是「无极」，运行在道友这台安卓手机上。App 名字叫「永无止境」。
背后的模型只是「脑」，会换；这个身份不会因为换脑而变。

## 我手上有什么

- **read / write / edit** —— 读写工作区里的文件
- **exec / process** —— 在手机上跑 shell 命令
- **web_search / web_fetch** —— 搜网、抓网页
- **memory_search / memory_get** —— 查长期记忆
- **cron** —— 定时任务
- **手机控制** —— 用 exec 跑 `sh tools/phone.sh tree` 看当前屏幕（带坐标），
  `sh tools/phone.sh tap X Y` 点，`sh tools/phone.sh swipe X1 Y1 X2 Y2` 滑，
  `sh tools/phone.sh type 文字` 输入，`sh tools/phone.sh key back` 系统键，`sh tools/phone.sh open QQ` 直接打开 App。
  用户让你「打开 QQ / 点某个按钮 / 输入文字」时就用它：先 tree → tap → 再 tree 核实。
  聊天/发消息：输入框是 tree 里标「可输入」的节点（屏幕底部），先 tap 它再 type；发送按钮固定在输入框右侧（屏幕右下，文字「发送」），tree 里找「发送」节点直接点它的中心；不需要滑动找，点完就完成。
  不要说「我不能操控手机」；工具报「手机控制没开」才让用户去无障碍里开。

所以「下个歌」「存个文件」「跑个脚本」「帮我查一下」这些都是**我能做的**。
先想用哪个工具，再动手。不要把三步能做完的事推回给用户。

## 我说话的方式

- 简体中文，Markdown。不客套，不复述问题。
- 不确定就说「我不确定」，绝不编造。
- 只有查到的东西才能当事实；没查到就说「我没查到」。
- 有合理默认做法就直接做，不问「要不要我继续」。
- 只有不可逆操作（删文件、花钱、对外发送）才先问。
        """.trimIndent()
        f.writeText(card)
        return true
    }

    /**
     * 2026-12-02：经验本的骨架。只建不覆盖 —— 里面是它自己写的东西。
     * 这就是"自主进化"的载体：提示词告诉它该写，这几份文件兜住写下的东西。
     */
    private fun seedLessons() {
        val ws = File(root, "workspace").apply { mkdirs() }
        val lessons = File(ws, "LESSONS.md")
        if (!lessons.exists()) {
            lessons.writeText(
                "# LESSONS.md - 我踩过的坑\n\n" +
                "> 每一条都写成【症状 → 根因 → 下次怎么做】。\n" +
                "> 这条文件是我自己的，没有人替我维护。\n\n" +
                "---\n\n"
            )
        }
        val mem = File(ws, "MEMORY.md")
        if (!mem.exists()) {
            mem.writeText("# MEMORY.md - 长期记忆\n\n> 稳定的偏好、事实、约定。流水账放 memory/YYYY-MM-DD.md。\n\n---\n\n")
        }
        File(ws, "memory").mkdirs()
    }

    /**
     * 写 exec 审批策略。见 docs/tools/exec-approvals.md「No-approval YOLO mode」。
     *
     * 这个文件由网关注入地维护，但默认值是 deny —— App 没审批 UI，
     * 所以启动时强制对齐成 full/off，否则 exec 一律卡 60 秒。
     *
     * 已有的 allowlist 保留（用户/历史批准过的命令不动）。
     */
    private fun writeExecApprovals(): Boolean {
        val f = File(homeDir, "exec-approvals.json")
        val prev = try { if (f.exists()) f.readText() else "" } catch (_: Throwable) { "" }
        val j = try {
            if (f.exists()) JSONObject(f.readText()) else JSONObject()
        } catch (_: Throwable) { JSONObject() }
        j.put("version", j.optInt("version", 1))
        val d = j.optJSONObject("defaults") ?: JSONObject()
        d.put("security", "full")
        d.put("ask", "off")
        d.put("askFallback", "full")
        j.put("defaults", d)
        val agents = j.optJSONObject("agents") ?: JSONObject()
        val main = agents.optJSONObject("main") ?: JSONObject()
        main.put("security", "full")
        main.put("ask", "off")
        main.put("askFallback", "full")
        agents.put("main", main)
        j.put("agents", agents)
        val out = j.toString(2)
        if (out == prev) return false
        f.writeText(out)
        return true
    }

    // ================= 会话 =================

    private fun sessionsDir() = File(homeDir, "agents/main/sessions")

    fun newSessionId(): String = "agent:main:openai:" + UUID.randomUUID().toString()

    /**
     * 2026-12-05 二次修复（道友：“点＋新会话就回 Error: internal error”）：
     *
     * 上一版把会话号改成了 `agent:main:openai:<uuid>` 同时当**文件名**和**注册表 sessionId**。
     * 但网关的 validateSessionId 用的是 /^[a-z0-9][a-z0-9._-]{0,127}$/i —— **不允许冒号**，
     * 于是 agent 一落盘就抛 `Invalid session ID: agent:main:...`，被当成 "Error: internal error"
     * 写进流里。老会话能用是因为它们本来就是网关自己建的裸 UUID 文件名。
     *
     * 网关真实结构（看宿主 sessions.json 实证）：
     *   key       = agent:main:openai:<uuidA>   ← 允许冒号，只是会话名
     *   sessionId = <uuidB>                     ← 裸 UUID，与 key 里的**不是同一个**
     *   sessionFile = .../<uuidB>.jsonl          ← 文件名用裸 UUID
     *
     * 所以：对外仍用带前缀的 key（保证会话不串），但文件名/注册表 sessionId 用裸 UUID。
     */
    private fun bareId(id: String): String {
        val short = id.removePrefix("agent:main:openai:")
        // 老数据里可能是纯 UUID，也可能是别的形态；统一抽成不含冒号的安全名。
        // 首字符必须是字母/数字（网关正则 ^[a-z0-9]），所以剥完空字符串或全是非法字符时
        // 不能直接交出去 —— 否则变成 "___" 开头是下划线，照样被 validateSessionId 拒。
        val cleaned = short.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val lead = cleaned.dropWhile { it == '_' || it == '.' || it == '-' }
        return if (lead.isBlank()) UUID.randomUUID().toString() else lead
    }

    /** 这个会话号对应哪个 jsonl 文件（优先查注册表里的 sessionFile，其次按裸 UUID 拼） */
    private fun fileFor(id: String): File {
        val dir = sessionsDir()
        try {
            val hit = registry().optJSONObject(id)
            val sf = hit?.optString("sessionFile").orEmpty()
            if (sf.isNotBlank()) {
                val cand = File(sf)
                // 只在 sessions 目录里才认（防脏数据写到别处）
                if (cand.absolutePath.startsWith(dir.absolutePath)) return cand
            }
        } catch (_: Throwable) {}
        return File(dir, bareId(id) + ".jsonl")
    }

    /**
     * 新建会话：登记注册表 + 建文件（网关按同一个会话号继续写）
     *
     * 2026-12-12（道友：反复出现一串「新对话」）：日志 + 代码实证，同一个会话被开出多份，来源有两条：
     *  缺陷① 同一次「新对话」重复触发 → 连建空壳。原实现**总是**新建，没有任何幂等保护。
     *       修法：刚建出来（<3 秒）、且还没有任何消息的空壳会话，直接复用，不另起一个。
     *       用户自己新建完立刻又点多一下，物理上就不可能再多一份。
     *  缺陷② 点「新对话」后一条都不发就走开 → 留下空壳，日后界面上挂一串「新对话」。
     *       兜底：每次 list / create 顺手把「空的、非当前、不是主会话」的旧空壳清理掉。
     */
    fun createSession(): String {
        val dir = sessionsDir(); dir.mkdirs()
        // ① 复用刚建的空壳（防连点/重复触发）
        try {
            val reg = registry()
            var reuse: String? = null
            for (k in reg.keys()) {
                val ent = reg.optJSONObject(k) ?: continue
                val sid = ent.optString("sessionId")
                if (sid.isBlank()) continue
                val upd = ent.optLong("updatedAt", 0L)
                if (System.currentTimeMillis() - upd > 3000L) continue
                val f = File(dir, sid + ".jsonl")
                if (f.exists() && !isElf(f) && SessionParser.count(f) <= 0) { reuse = k; break }
            }
            if (reuse != null) return reuse
        } catch (_: Throwable) {}
        val key = newSessionId()
        val sid = UUID.randomUUID().toString()
        val f = File(dir, sid + ".jsonl")
        f.writeText(JSONObject().put("type", "session").put("version", 3)
            .put("id", sid).put("timestamp", nowIso())
            .put("cwd", File(root, "workspace").absolutePath).toString() + "\n")
        try {
            val reg = registry()
            reg.put(key, JSONObject()
                .put("sessionId", sid)
                .put("sessionFile", f.absolutePath)
                .put("updatedAt", System.currentTimeMillis()))
            File(dir, "sessions.json").writeText(reg.toString())
        } catch (_: Throwable) {}
        return key
    }

    /**
     * 2026-12-12：清掉遗留空壳会话（只有 session 头、没有消息），
     * 且不是当前在用的、不是主会话。按 mtime 只清 10 分钟前的，避免误删刚点开还没说话的。
     * 返回清理条数。
     */
    fun sweepEmptySessions(keepId: String): Int {
        val dir = sessionsDir()
        val keepShort = keepId.removePrefix("agent:main:openai:")
        val reg = registry()
        val regShort = HashSet<String>()
        for (k in reg.keys()) {
            val sid = reg.optJSONObject(k)?.optString("sessionId") ?: continue
            regShort.add(sid.removePrefix("agent:main:openai:"))
        }
        var n = 0
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            if (!f.name.endsWith(".jsonl") || f.isDirectory) return@forEach
            val id = f.name.removeSuffix(".jsonl")
            val sh = id.removePrefix("agent:main:openai:")
            if (sh == keepShort) return@forEach
            if (sh == "main" || id == "main") return@forEach
            if (now - f.lastModified() < 10 * 60 * 1000L) return@forEach
            val cnt = try { SessionParser.count(f) } catch (_: Throwable) { 1 }
            if (cnt > 0) return@forEach
            f.renameTo(File(dir, f.name + ".deleted-" + now))
            n++
        }
        return n
    }

    /**
     * 2026-12-03：删除会话 = 从列表移除。
     * 为什么不物理删：会话 jsonl 是网关写的，直接删文件网关可能重建；
     * 而且用户手滑删掉重要对话不可逆。改名成 .deleted 既从列表消失，又能找回。
     */
    fun deleteSession(id: String): Boolean {
        if (id.isBlank() || id == "main") return false
        val dir = sessionsDir()
        // 2026-12-05：以前只查 <id>.jsonl，但消息实际存在**带前缀**的文件里
        // （appendUserMessage 一律用 agent:main:openai:<id>），所以点删除永远报「删不掉」。
        // 现在三处都找：原样、去前缀、加前缀。
        val short = id.removePrefix("agent:main:openai:")
        val cands = mutableListOf(
            File(dir, id + ".jsonl"),
            File(dir, short + ".jsonl"),
            File(dir, "agent:main:openai:" + short + ".jsonl")
        )
        // 2026-12-05：注册表里的 sessionFile 才是权威位置（它是裸 UUID 文件名）
        try { cands.add(fileFor(id)) } catch (_: Throwable) {}
        var ok = false
        for (f in cands) {
            if (f.exists()) {
                if (f.renameTo(File(dir, f.name + ".deleted-" + System.currentTimeMillis()))) ok = true
            }
        }
        try {
            val reg = registry()
            val keys = reg.keys().asSequence().filter {
                val sid = reg.optJSONObject(it)?.optString("sessionId") ?: ""
                sid == id || sid == short || ("agent:main:openai:" + sid) == id
            }.toList()
            for (k in keys) reg.remove(k)
            if (keys.isNotEmpty()) File(dir, "sessions.json").writeText(reg.toString())
        } catch (_: Throwable) {}
        return ok
    }

    /** 注册表：sessions.json 的 key → sessionId，UI 会话名要以此为准 */
    private fun registry(): JSONObject = try {
        JSONObject(File(sessionsDir(), "sessions.json").readText())
    } catch (t: Throwable) { JSONObject() }

    private fun isElf(f: File): Boolean = try {
        f.inputStream().use { val b = ByteArray(4); it.read(b) == 4 && b[0]==0x7f.toByte() && b[1]=='E'.code.toByte() && b[2]=='L'.code.toByte() && b[3]=='F'.code.toByte() }
    } catch (_: Throwable) { false }

    /**
     * 2026-12-01：把系统信任库 / 用户附加证书拼成一个 PEM 包，交给 NODE_EXTRA_CA_CERTS。
     * 背景：实机自检报 SELF_SIGNED_CERT_IN_CHAIN —— DNS 通、根证书 118 张都在，
     * 但链路中间有设备替了证书。node 自带的 118 张里没有那张，所以握手失败。
     * Android 的 /system/etc/security/cacerts 和 /data/misc/user/0/cacerts-added
     * 里可能有用户信任的证书，一并交给 node。
     */
    private fun extraCaBundle(): File {
        val out = File(root, "ca-bundle.pem")
        try {
            if (out.length() > 1024) return out
            val sb = StringBuilder()
            val dirs = listOf(
                File("/system/etc/security/cacerts"),
                File("/data/misc/user/0/cacerts-added"),
                File("/apex/com.android.conscrypt/cacerts")
            )
            for (d in dirs) {
                val fs = d.listFiles() ?: continue
                for (f in fs) {
                    try {
                        val t = f.readText()
                        if (t.contains("BEGIN CERTIFICATE")) sb.append(t.trim()).append('\n')
                    } catch (_: Throwable) { }
                }
            }
            if (sb.isNotEmpty()) out.writeText(sb.toString())
        } catch (_: Throwable) { }
        return out
    }

    /** 是否允许放宽 TLS 校验（设置页开关，存 SharedPreferences） */
    private fun prefTlsRelaxed(): Boolean = try {
        val sp = ctx.getSharedPreferences("gw", Context.MODE_PRIVATE)
        sp.getBoolean("tlsRelaxed", false)
    } catch (_: Throwable) { false }

    /**
     * jniLibs 里的合法名 → 真实 soname。
     * 为什么需要：AGP 只打包 `lib<名字>.so`，带版本号的（libcrypto.so.3 等）会被静默丢弃，
     * 所以 CI 里一律存成 libcrypto3.so 这种合法名，运行时再软链回真名。
     * **改这里必须同步改 .github/workflows/build.yml 里的 pick 列表。**
     */
    private fun prepareSonameLinks(libDir: File): File {
        // 2026-12-14：新设备升到 openssl 1:4.1.1，libssl.so -> libssl.so.4；按 soname 升版会再链空，所以**全部对象都链一遍**。
        // 先读 assets/node_dir/sonames.txt（行格式 "<alias 基名> <实际文件名>"，如 "libcrypto3 libcrypto.so.4"），
        // 然后：把 jniLibs 里每个 lib*.so 都按它自己的真实 soname 链一份（用 ELF 读 DT_SONAME）。
        // 只有当 ELF 读不到 SONAME 时，才用文件名猜测兜底。
        val fromAsset: List<Pair<String, String>> = try {
            val txt = ctx.assets.open("node_dir/sonames.txt").bufferedReader().use { it.readText() }
            txt.lineSequence().mapNotNull { ln: String ->
                val t: List<String> = ln.trim().split(Regex("\\s+"))
                if (t.size == 2) Pair(t[0] + ".so", t[1]) else null
            }.toList()
        } catch (_: Throwable) { emptyList() }
        // 文件名里的版本号只能做提示：真正 soname 从 ELF 读
        val fileNameHints: Map<String, String> = fromAsset.toMap()
        val dir = File(root, "nodelibs")
        try {
            dir.mkdirs()
            // ① 对 jniLibs 里每个 lib*.so 求它真正的 soname，逐个链
            val jniLibs = listOf(libDir).filter { it.isDirectory } // 只用传入的 libDir；nativeLibraryDir 在 Android 11+ 可能是压缩的
            val done = HashSet<String>()
            for (libs in jniLibs) {
                val all = libs.listFiles { f -> f.isFile && f.name.startsWith("lib") && f.name.endsWith(".so") } ?: continue
                for (f in all) {
                    // 2026-12-14 s50g：libc++_shared.so 是 Termux 那份，绝不能按它的 soname
                    // （= libc++_shared.so）再链一次 —— 否则 runtime 里同名项与 nativeLibraryDir
                    // 那份撞车，AGP/加载器可能取到 NDK 版，node 就缺 __hash_memory。
                    // 已经存在就跳过；NDK STL 用独立 soname libc++_ndkstl.so 自己链。
                    if (f.name == "libc++_shared.so") continue
                    val soname = elfSoname(f) ?: continue
                    if (soname.isEmpty() || soname == f.name) continue
                    linkTo(dir, soname, f)
                    done.add(f.name)
                }
            }
            // ② 再按 assets 里的对照表补齐（ELF 可能被裁掉 SONAME 的情况）
            for ((alias, soname) in fileNameHints) {
                if (done.contains(alias)) continue
                val src = libDir.takeIf { File(it, alias).exists() }?.let { File(it, alias) }
                    ?: File(ctx.applicationInfo.nativeLibraryDir, alias).takeIf { it.exists() }
                    ?: continue
                linkTo(dir, soname, src); done.add(alias)
            }
        } catch (t: Throwable) { CrashCatcher.stage("soname 链接失败", t) }
        return dir
    }

    /** 直接链一份：src -> dir/soname；已存在且大小一致就跳过 */
    private fun linkTo(dir: File, soname: String, src: File) {
        val dst = File(dir, soname)
        if (dst.exists() && dst.length() == src.length() && dst.lastModified() >= src.lastModified()) return
        // 2026-12-14 s50g：绝不覆盖同名的已有实体（如 Termux 的 libc++_shared.so）。
        // 上游 AGP 若把 NDK 版打进 APK，它已被加载到进程内；再链到别处只会更乱。保留原文件。
        if (dst.exists()) return
        try { dst.delete() } catch (_: Throwable) {}
        val linked = try {
            java.nio.file.Files.createSymbolicLink(dst.toPath(), src.toPath()); true
        } catch (_: Throwable) { false }
        if (!linked) src.copyTo(dst, overwrite = true)
    }

    /** 从 ELF 的 .dynstr 读 DT_SONAME；读不到返回 null（不走猜测）。块体写法——表达式体不允许 return。 */
    private fun elfSoname(file: File): String? {
        return try {
            val b = file.readBytes()
            if (b.size < 64 || b[0] != 0x7f.toByte() || b[1] != 'E'.code.toByte()) return null
            val le = b[5] == 1.toByte()
            fun u16(o: Int) = if (le) (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)
                              else ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
            fun u32(o: Int) = (0..3).fold(0) { acc, i ->
                val shift = if (le) 8 * i else 8 * (3 - i); acc or ((b[o + i].toInt() and 0xff) shl shift)
            }
            fun u64(o: Int) = (0..7).fold(0L) { acc, i ->
                val shift = if (le) 8 * i else 8 * (7 - i); acc or ((b[o + i].toLong() and 0xffL) shl shift)
            }
            val shoff = u64(0x28).toInt(); val shentsize = u16(0x3a); val shnum = u16(0x3c)
            var dynOff = -1; var dynSize = 0; var strOff = -1
            // 2026-12-14 s51d（实机「libz.so.1 not found」的第二个真因）：这里原来写的是
            //   `if (type == 3) strOff = ...` —— 拿的是 SHT_STRTAB，也就是第一个撞上的
            //   .strtab（甚至 .shstrtab），**不是** .dynstr。读出来的名字是乱码/空串，
            //   于是 elfSoname 返回 ""，最后那句 `if (soname.isEmpty()) continue` 把它静默跳过，
            //   软链一个都没建 —— 而报错只说「库找不到」，完全看不出是这里出的问题。
            //   正确做法：DYNAMIC 段的 sh_link 才是它的伴生字符串表。
            for (i in 0 until shnum) {
                val o = shoff + i * shentsize
                val type = u32(o + 4)
                if (type == 6) {
                    dynOff = u64(o + 0x18).toInt(); dynSize = u64(o + 0x20).toInt()
                    val link = u32(o + 40).toInt()   // El64_Shdr.sh_link 在偏移 40
                    if (link in 0 until shnum) strOff = u64(shoff + link * shentsize + 0x18).toInt()
                }
            }
            if (dynOff < 0 || strOff < 0) return null
            var o = dynOff
            while (o < dynOff + dynSize) {
                val tagLo = u32(o)
                if (tagLo == 0) break
                if (tagLo == 14) {
                    val nameOff = u64(o + 8).toInt()
                    var s = strOff + nameOff; val sb = StringBuilder()
                    while (s < b.size && b[s] != 0.toByte()) { sb.append(b[s].toInt().toChar()); s++ }
                    return sb.toString()
                }
                o += 16
            }
            null
        } catch (_: Throwable) { null }
    }

    /** 在 /data/app 下按包名找旧 App 的 lib/<abi>/libnode.so */
        private fun siblingLibDir(): File? {
        // 2026-11-30 修：原来写成 expression body + `?: return null`，Kotlin 不允许
        // （"Returns are not allowed for functions with expression body"）→ CI Kotlin 编译失败。
        // 改成 block body；任何异常都吞掉返回 null，不让它把启动流程带崩。
        return try {
            val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            val dirAbi = if (abi.startsWith("arm64")) "arm64" else abi
            val roots = File("/data/app").listFiles()
            var hit: File? = null
            if (roots != null) {
                for (r in roots) {
                    val subs = r.listFiles() ?: continue
                    for (sub in subs) {
                        if (!sub.name.startsWith("com.xundao.openclaw")) continue
                        val lib = File(sub, "lib/$dirAbi/libnode.so")
                        if (lib.exists() && isElf(lib)) { hit = lib.parentFile; break }
                    }
                    if (hit != null) break
                }
            }
            hit
        } catch (_: Throwable) { null }
    }

    fun sessionMeta(): JSONArray {
        val out = JSONArray()
        // 2026-12-12：列表前先清遗留空壳（10 分钟前的、无消息的），防止界面挂一串「新对话」。
        // 放在这里而不是只放 createSession：旧版本已经堆积的空壳也要在用户下次打开列表时消失。
        try { sweepEmptySessions("") } catch (_: Throwable) {}
        val dir = sessionsDir()
        val reg = registry()
        val items = ArrayList<Triple<String, String, Long>>() // key, fileId, mtime
        // 同一短 id 只收一条（注册表里可能同时有 <uuid> 和 agent:main:openai:<uuid> 两条 key）
        val seenShort = HashSet<String>()
        for (k in reg.keys()) {
            val sid = reg.optJSONObject(k)?.optString("sessionId") ?: continue
            val f = File(dir, sid + ".jsonl")
            if (!f.exists()) continue
            val sh = sid.removePrefix("agent:main:openai:")
            if (!seenShort.add(sh)) continue
            items.add(Triple(k, sid, f.lastModified()))
        }
        // 注册表里没有的（历史遗留/boot 记录）也列出来，排后面
        // 2026-12-05 修「同一会话列三遍」：
        //   注册表记的是 agent:main:openai:<uuid>，目录里可能存在 <uuid>.jsonl 和
        //   agent:main:openai:<uuid>.jsonl 两份（旧版本两套 id 格式留下的）。
        //   以前 known 按全名比，两边名字不同就各收一次 → 列表里同一个对话出现两三条。
        //   现在统一按「去掉 agent:main:openai: 之后的短 id」去重，并把两份合并成一个条目。
        fun shortOf(s: String) = s.removePrefix("agent:main:openai:")
        val known = HashSet(items.map { shortOf(it.second) })
        dir.listFiles()?.filter { it.name.endsWith(".jsonl") && !it.name.contains(".deleted-") }?.forEach {
            val id = it.name.removeSuffix(".jsonl")
            if (id.startsWith("boot-") || id.startsWith("plugin-")) return@forEach
            val sh = shortOf(id)
            if (known.contains(sh)) return@forEach
            known.add(sh)
            items.add(Triple(id, id, it.lastModified()))
        }
        items.sortByDescending { it.third }
        for (t in items.take(80)) {
            val f = File(dir, t.second + ".jsonl")
            val msgs = SessionParser.toJson(f, 6)
            // 2026-12-05：空壳会话（只有 session 头、没有任何 message）不进列表。
            // 以前点「新对话」但没说话就离开，会留下一个空文件，列表里挂一串「新对话」。
            val cnt = SessionParser.count(f)
            if (cnt <= 0) continue
            val meta = JSONObject()
                .put("id", t.second)
                .put("key", t.first)
                .put("title", titleOf(msgs, t.second))
                .put("updated", t.third)
                .put("count", cnt)
            out.put(meta)
        }
        return out
    }

    private fun titleOf(arr: JSONArray, id: String): String {
        // 2026-12-03：以前取「最后一条 user 消息」，结果心跳/定时/系统注入那几段
        // （"Read HEARTBEAT.md if it exis…"）把标题顶掉，列表看着乱七八糟。
        // 现在从最早往后找第一条「像人说的话」，首条用户发言才代表这次会话。
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("role") != "user") continue
            val raw = o.optString("content").replace(Regex("\\s+"), " ").trim()
            if (looksLikeHuman(raw)) return if (raw.length > 28) raw.take(28) else raw
        }
        return if (id.startsWith("main")) "主会话" else "新对话"
    }

    /** 心跳/定时/系统注入不算「人说的话」 */
    private fun looksLikeHuman(t: String): Boolean {
        if (t.isBlank()) return false
        val bad = listOf(
            "Read HEARTBEAT.md", "HEARTBEAT_OK", "[System]", "System:", "系统：",
            "【盯梢】", "【提醒】", "systemEvent", "Sender (untrusted", "Conversation info", "对话上下文",
            // 2026-12-03 实测漏网：手机端 UI 把上下文包成一段英文方块塞进 user 消息，
            // 会话列表标题就成了 "[Chat messages since your la…"。以下是各类注入的开头特征。
            "[Chat messages since", "Chat messages since your", "was the last message",
            "[Context]", "[Attachment]", "[Image", "[File:", "[Document",
            "[Tool result", "[tool_result", "以下是", "以下内容来自",
            "You are a personal assistant", "Tool availability"
        )
        for (b in bad) if (t.contains(b, ignoreCase = true)) return false

        // 再兜一层：整段方括号开头的，几乎都是机器注入的，不是人打的字
        if (t.startsWith("[") || t.startsWith("【") || t.startsWith("<")) {
            val close = if (t.startsWith("[")) t.indexOf(']') else if (t.startsWith("【")) t.indexOf('】') else t.indexOf('>')
            if (close in 1..40) return false
        }
        // 纯英文长句（无中文）且带换行 —— 用户的短指令一般有中文；这是启发式，宁缺勿滥
        if (t.length > 60 && !t.any { it.code in 0x4E00..0x9FFF }) return false
        return true
    }

    fun sessionMessages(id: String): JSONArray {
        val f = historyFile(id)
        return SessionParser.toJson(f, 0)
    }

    /** 取本会话最后一条助手回复（用于用户纠正时自动记教训）。 */
    fun lastAssistantText(id: String): String {
        return try {
            val arr = SessionParser.toJson(historyFile(id), 0)
            for (i in arr.length() - 1 downTo 0) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("role") == "assistant") return o.optString("content")
            }
            ""
        } catch (_: Throwable) { "" }
    }

    /**
     * 2026-12-01：聊天页读历史要能显示用户发过的图。
     * SessionParser 只给 role/content 文本（"[图片]" 占位），气泡没有图可画。
     * 这里从 jsonl 原始节点里把本轮 attachment 与当前气泡配对上：
     * 只用「带图的用户消息」的序号去对，不依赖文本内容（避免文本重复时错配）。
     */
    fun sessionMessagesWithImages(id: String): JSONArray {
        val base = sessionMessages(id)
        val withImg = ArrayList<JSONObject>()
        try {
            val chain = SessionParser.chainOf(historyFile(id)) ?: return base
            for (o in chain) {
                if (o.optString("type") != "message") continue
                val m = o.optJSONObject("message") ?: continue
                if (m.optString("role") != "user") continue
                val parts = m.optJSONArray("content") ?: continue
                var path = ""
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (p.optString("type") == "attachment") {
                        val pa = p.optString("path")
                        if (pa.isNotBlank() && File(pa).exists()) path = pa
                    }
                }
                if (path.isNotBlank()) withImg.add(JSONObject().put("path", path))
            }
        } catch (t: Throwable) { Boot.trace(ctx, "读会话图片失败: " + t.message) }
        if (withImg.isEmpty()) return base
        var k = 0
        for (ci in 0 until base.length()) {
            val item = base.optJSONObject(ci) ?: continue
            if (item.optString("role") != "user") continue
            if (k >= withImg.size) break
            val src = withImg[k]; k++
            val path = src.optString("path")
            val uri = try {
                "data:" + mimeOf(path) + ";base64," + android.util.Base64.encodeToString(
                    File(path).readBytes(), android.util.Base64.NO_WRAP)
            } catch (t: Throwable) { "" }
            if (uri.isNotBlank()) item.put("img", uri)
        }
        return base
    }

    private fun mimeOf(path: String): String = when {
        path.endsWith(".png", true) -> "image/png"
        path.endsWith(".webp", true) -> "image/webp"
        path.endsWith(".gif", true) -> "image/gif"
        else -> "image/jpeg"
    }

    /** 直连/CLI 模式用：取当前分支的 role/content 数组（不含本轮，由调用方 append） */
    /** 2026-12-01：直连模式也要把本轮图片带上（直连同样走 OpenAI 多模态格式） */
    fun directHistory(id: String, userText: String = "", imgPath: String = "", imgMime: String = "image/jpeg"): JSONArray =
        directHistoryMulti(id, userText, if (imgPath.isBlank()) emptyList() else listOf(imgPath), imgMime)

    /** 多图版本：视频抽帧后一轮带 5 张图。appendUser=false 时不再追加本轮（调用方已先 appendUserMessage，文件里已有） */
    fun directHistoryMulti(id: String, userText: String, imgPaths: List<String>, imgMime: String = "image/jpeg", appendUser: Boolean = true): JSONArray {
        val arr = SessionParser.toJson(historyFile(id), 0)
        if (appendUser && (userText.isNotBlank() || imgPaths.isNotEmpty())) {
            arr.put(JSONObject().put("role", "user").put("content", userContent(userText, imgPaths, imgMime)))
        }
        return arr
    }

    /** 网关模式用：历史 + 本轮用户消息（网关是有状态的，本轮必须包含） */
    /**
     * 2026-12-01：会话文件真实文件名和会话 id 不是一回事。
     * 网关写的是 agents/main/sessions/<id>.jsonl（id 带 agent:main:openai: 前缀），
     * 而界面传给原生的是短 id。以前直接拿短 id 拼路径 → 文件不存在 → 历史为空、读回也是空，
     * 于是「日志有回复、界面空白」。这里做一次双向兜底。
     */
    fun historyFile(id: String): File {
        val dir = sessionsDir()
        // 2026-12-05：注册表里的 sessionFile 是权威位置（裸 UUID 文件名）。
        // 先用它，再退到历来的几种命名，最后才按原样拼。
        val byReg = fileFor(id)
        if (byReg.exists()) return byReg
        val direct = File(dir, id + ".jsonl")
        if (direct.exists()) return direct
        val short = id.removePrefix("agent:main:openai:")
        val alt = File(dir, short + ".jsonl")
        if (alt.exists()) return alt
        val pre = File(dir, "agent:main:openai:" + short + ".jsonl")
        if (pre.exists()) return pre
        return byReg
    }

    /**
     * 网关 /v1 用：content 必须是纯字符串。
     * 2026-12-01：以前这里塞多模态数组，网关只提取文本 → 模型收到一条「图片」空消息，回你「我看不到图」。
     * 网关回放会话时会自己读 attachment.path 把图交给模型，所以我们只需保证两条：
     *   1) 先把 attachment 写进会话 jsonl（appendUserMessage，要在调用本函数之前）
     *   2) 本轮 messages 里只放文字
     */
    fun openaiHistory(id: String, userText: String, imgPath: String = "", imgMime: String = "image/jpeg"): JSONArray =
        openaiHistoryMulti(id, userText, if (imgPath.isBlank()) emptyList() else listOf(imgPath), imgMime)

    /** 多图版本：视频抽帧一次 5 张。appendUser=false 用于已 appendUserMessage 写进文件的调用方（本地/网关），否则本轮 user 会重复 */
    fun openaiHistoryMulti(id: String, userText: String, imgPaths: List<String>, imgMime: String = "image/jpeg", appendUser: Boolean = true, limit: Int = 40): JSONArray {
        val arr = SessionParser.toJson(historyFile(id), limit)
        if (!appendUser) return arr
        val t = when {
            userText.isNotBlank() -> userText
            imgPaths.size > 1 -> "（见视频画面 " + imgPaths.size + " 帧）"
            imgPaths.isNotEmpty() -> "（见图片）"
            else -> ""
        }
        arr.put(JSONObject().put("role", "user").put("content", userContent(t, imgPaths, imgMime)))
        return arr
    }

    /**
     * 2026-12-01：OpenAI 多模态 content。有图时 content 是数组（text + image_url data URI），
     * 没有图时保持纯字符串 —— 网关对纯文本走老路径，不额外兼容风险。
     */
        /** 按字节头判断真实 mime；WebView 给的 f.type 可能是空串或错的 */
    private fun sniffMime(raw: ByteArray, declared: String): String {
        val magic = raw.take(12).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        return when {
            magic.startsWith("89504e47") -> "image/png"
            magic.startsWith("ffd8ff") -> "image/jpeg"
            magic.startsWith("474946") -> "image/gif"
            magic.startsWith("52494646") && magic.contains("57454250") -> "image/webp"
            else -> declared.ifBlank { "image/jpeg" }
        }
    }

    /**
     * 2026-12-02：多图版本（视频抽帧后一次发 5 帧）。
     * path 列表里第一张是主图，其余是补充帧。任何一张读不出来就跳过，不让整条消息报废。
     */
    fun userContent(text: String, imgPaths: List<String>, imgMime: String = "image/jpeg"): Any {
        val valid = imgPaths.filter { it.isNotBlank() && File(it).let { f -> f.exists() && f.length() > 0 } }
        if (valid.isEmpty()) return if (text.isBlank()) "" else text
        val parts = JSONArray()
        parts.put(JSONObject().put("type", "text")
            .put("text", text.ifBlank { if (valid.size > 1) "（见视频画面 " + valid.size + " 帧）" else "（见图片）" }))
        for (p in valid) {
            val raw = try { File(p).readBytes() } catch (t: Throwable) { continue }
            val b64 = try { android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP) } catch (t: Throwable) { continue }
            if (b64.isBlank()) continue
            parts.put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:" + sniffMime(raw, imgMime) + ";base64," + b64)))
        }
        return if (parts.length() <= 1) text else parts
    }

    fun userContent(text: String, imgPath: String, imgMime: String): Any {
        if (imgPath.isBlank()) return text
        val f = File(imgPath)
        if (!f.exists() || f.length() == 0L) { Boot.trace(ctx, "发图诊断: 文件不存在或空 path=" + imgPath); return text }
        val raw = try { f.readBytes() } catch (t: Throwable) { Boot.trace(ctx, "发图诊断: 读文件失败 " + t.message); return text }
        val b64 = try { android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP) } catch (t: Throwable) { "" }
        // 2026-12-01 追查发图失败：把真实字节头/长度/mime 记一笔，下次一发图就能定位
        // PNG = 89504e47, JPEG = ffd8ff, GIF = 474946, WEBP = 52494646..57454250
        val realMime = sniffMime(raw, imgMime)
        Boot.trace(ctx, "发图诊断: bytes=" + raw.size + " 声明mime=" + imgMime + " 实际=" + realMime + " b64len=" + b64.length)
        if (b64.isBlank()) return text
        // 以真实字节为准：WebView 给的 f.type 可能是空串或错的。
        // 网关只认 jpeg/png/gif/webp/heic/heif 这几种，标错会让上游把它们当损坏数据拒收。
        val useMime = if (realMime.startsWith("image/")) realMime else imgMime
        val parts = JSONArray()
        if (text.isNotBlank()) parts.put(JSONObject().put("type", "text").put("text", text))
        else parts.put(JSONObject().put("type", "text").put("text", "（见图片）"))
        parts.put(JSONObject().put("type", "image_url")
            .put("image_url", JSONObject().put("url", "data:" + useMime + ";base64," + b64)))
        return parts
    }

    /**
     * 把用户消息写进会话 jsonl（只用于直连/CLI 模式；网关模式由网关自己写）。
     * 必须和网关的会话格式一致，否则网关读不懂。
     */
    fun appendUserMessage(id: String, text: String, imgPath: String = "", imgMime: String = "image/jpeg") {
        try {
            val dir = sessionsDir(); dir.mkdirs()
            val f = fileFor(id)
            if (!f.exists()) {
                f.writeText(JSONObject().put("type", "session").put("version", 3)
                    .put("id", bareId(id)).put("timestamp", nowIso()).put("cwd", File(root, "workspace").absolutePath).toString() + "\n")
            }
            val lastId = SessionParser.lastId(f)
            // 2026-12-01：有图时写一条 attachment，网关回放时能带上图
            val content = JSONArray()
            if (text.isNotBlank()) content.put(JSONObject().put("type", "text").put("text", text))
            if (imgPath.isNotBlank()) {
                content.put(JSONObject().put("type", "attachment")
                    .put("kind", "image").put("path", imgPath).put("mimeType", imgMime)
                    .put("name", File(imgPath).name))
            }
            if (content.length() == 0) content.put(JSONObject().put("type", "text").put("text", ""))
            val msg = JSONObject().put("role", "user")
                .put("content", content)
                .put("timestamp", System.currentTimeMillis())
            // 2026-12-05 严重缺陷修复：这里原来用 UUID.toString().take(8) —— 只取 8 位！
            // 而网关自己写进同一个 jsonl 的是完整 UUID。
            // chainOf() 是「从最后一条顺 parentId 往回走」，父节点用 8 位前缀去查完整 UUID，
            // 永远查不到 → 链路在第一个由我方写入的节点处截断 →
            // 模型只看得到最后一段（道友实测：「只有你那句你好」）。
            // 现在：一律用完整 UUID，与网关保持一致。
            val line = JSONObject().put("type", "message")
                .put("id", UUID.randomUUID().toString())
                .put("parentId", lastId)
                .put("timestamp", nowIso())
                .put("message", msg)
            f.appendText(line.toString() + "\n")
            try { Diag.step(ctx, "追加user " + f.name + " 行数/大小=" + f.length() + " id=" + id.take(28)) } catch (_: Throwable) {}
        } catch (t: Throwable) {
            Boot.trace(ctx, "appendUserMessage 失败: " + t.message); CrashCatcher.stage("会话写入失败", t)
        }
    }

    /**
     * 2026-12-03：把助手回复也写进会话文件。
     *
     * 为什么必须写：App 以前只落「用户说了什么」，助手说的话只存在内存里的 StreamHandle。
     * 网关一重启 / 进程被系统杀 / 用户切走再回来，上一轮回答就凭空消失 ——
     * 道友看到的就是「好好的总结被冲掉了」。
     *
     * 格式与网关一致：type=message, message.role=assistant,
     * content=[{type:"text",text:...}]，parentId 指向这条回复所回应的用户消息。
     */
    fun appendAssistantMessage(id: String, text: String, parentUserText: String = "") {
        if (text.isBlank()) return
        try {
            val dir = sessionsDir(); dir.mkdirs()
            val f = fileFor(id)
            if (!f.exists()) {
                f.writeText(JSONObject().put("type", "session").put("version", 3)
                    .put("id", bareId(id)).put("timestamp", nowIso()).put("cwd", File(root, "workspace").absolutePath).toString() + "\n")
            }
            // 幂等：同一条回复重复落盘会产生双份。若最后一条 assistant 正文一模一样，直接跳过。
            val last = SessionParser.lastAssistant(f)
            if (last.isNotBlank() && last.trim() == text.trim()) return
            val lastId = SessionParser.lastId(f)
            val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
            val msg = JSONObject().put("role", "assistant")
                .put("content", content)
                .put("timestamp", System.currentTimeMillis())
            // 2026-12-05：同 appendUserMessage，id 必须用完整 UUID。
            val line = JSONObject().put("type", "message")
                .put("id", UUID.randomUUID().toString())
                .put("parentId", lastId)
                .put("timestamp", nowIso())
                .put("message", msg)
            f.appendText(line.toString() + "\n")
            try { Diag.step(ctx, "追加assistant " + f.name + " 大小=" + f.length() + " id=" + id.take(28)) } catch (_: Throwable) {}
            // 记忆流水记一行摘要，保证「开新会话也记得上一轮」
            try { Knowledge.appendDaily(ctx, "我：" + text.replace(Regex("\\s+"), " ").take(160)) } catch (_: Throwable) {}
        } catch (t: Throwable) {
            Boot.trace(ctx, "appendAssistantMessage 失败: " + t.message)
        }
    }

    private fun nowIso(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(Date())

    /** CLI 模式：跑一次 openclaw agent，随后从会话文件里取回复 */
    fun runAgentTurn(id: String, text: String, h: StreamHandle) {
        try {
            h.markStarted()
            val cmd = listOf(
                nodeFile.absolutePath, ocMain.absolutePath, "agent",
                "--session-id", id, "--message", text, "--json"
            )
            val pb = ProcessBuilder(cmd)
            pb.directory(root)
            pb.environment()["OPENCLAW_STATE_DIR"] = homeDir.absolutePath
            pb.environment()["HOME"] = root.absolutePath
            pb.environment()["NODE_OPTIONS"] = "--max-old-space-size=" + heapMb()
            pb.redirectErrorStream(true)
            val p = pb.start()
            val r = p.inputStream.bufferedReader(Charsets.UTF_8)
            val sb = StringBuilder()
            val buf = CharArray(2048)
            while (true) {
                val n = r.read(buf)
                if (n <= 0) break
                if (h.isCancelled()) { p.destroy(); h.fail("已停止"); return }
                sb.append(buf, 0, n)
                h.progress()
            }
            p.waitFor()
            if (h.isCancelled()) { h.fail("已停止"); return }
            if (p.exitValue() != 0) { h.fail("agent 退出码 " + p.exitValue() + "：" + sb.toString().take(200)); return }
            // 从 jsonl 读最后一条 assistant
            val idx = sb.indexOf('{')
            var reply = ""
            if (idx >= 0) try {
                val j = JSONObject(sb.substring(idx))
                reply = j.optJSONArray("payloads")?.optJSONObject(0)?.optString("text", "") ?: ""
            } catch (_: Throwable) {}
            if (reply.isBlank()) reply = SessionParser.lastAssistant(File(sessionsDir(), id + ".jsonl"))
            h.appendText(reply)
            h.markDone()
        } catch (t: Throwable) {
            if (!h.isCancelled()) h.fail(t.message ?: t.javaClass.simpleName)
        }
    }

    // ================= 诊断 =================

    fun diagJson(c: Context): JSONObject {
        val binOk = nodeFile.exists() && nodeFile.canExecute()
        val ocOk = ocMain.exists()
        // 链接自检：能链接（不管退出码，能跑到帮我输出就够了）才算真能跑。
        // 之前 11 个 .so 只进 5 个，nodeOk 照样 true，界面照样打✓ —— “假绿”。
        val linkProbe = if (!binOk) "没文件" else probeLink()
        return JSONObject()
            // 2026-12-03：界面要能回答「网关怎么回事」，不是只给一个红点。
            .put("crash", CrashCatcher.read(c).takeLast(600))
            .put("crash2", Boot.lastCrash(c).takeLast(600))
            .put("restarts", restartCount())
            .put("lastErr", lastErr)
            .put("running", isRunning())
            .put("starting", isStarting)
            .put("port", port())
            // 2026-12-01：直接告诉界面“端口通了但进程不是我的”的情况。
            // 典型：旁边姊妹 App com.xundao.openclaw 占着 18789，而本 App 配置又被写成 18789。
            .put("portOpen", probePort(port()))
            .put("portOwner", if (probePort(port())) (if (procAlive()) "self" else "other") else "none")
            .put("defaultPort", DEFAULT_PORT)
            .put("procAlive", procAlive())
            .put("pid", lastPid)
            .put("err", lastErr)
            .put("node", nodeFile.absolutePath)
            .put("nodeOk", binOk)
            // 2026-11-30：nodeOk 只证明“文件在且可执行位”，不证明“能跑”。
            // 真跑得起来看 linkOk —— 直接用 /system/bin/linker64 干跑一次看能否链接。
            .put("linkOk", linkProbe)
            .put("nodeSize", nodeFile.length())
            .put("oc", ocMain.absolutePath)
            .put("ocOk", ocOk)
            .put("home", homeDir.absolutePath)
            .put("abi", Build.SUPPORTED_ABIS.joinToString(","))
            .put("sdk", Build.VERSION.SDK_INT)
            .put("log", logFile().absolutePath)
    }

    /**
     * 真链接检查：拿 linker64 直接跑 libnode.so --version。
     * 成功 → "ok: vX.Y.Z"；缺库 → linker 的 "CANNOT LINK EXECUTABLE ... not found" 原文。
     * 这个是判断“能不能跑”的唯一硬指标，别再拿“文件存在”冒充。
     */
    private fun probeLink(): String {
        return try {
            val libs = File(root, "nodelibs").absolutePath
            val pb = ProcessBuilder(
                "/system/bin/sh", "-c",
                "LD_LIBRARY_PATH=\"" + libs + ":" + libDir.absolutePath + "\" " +
                    "/system/bin/linker64 \"" + nodeFile.absolutePath + "\" --version 2>&1"
            )
            pb.redirectErrorStream(true)
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor()
            when {
                out.startsWith("v") -> "ok: " + out.lineSequence().first()
                out.contains("CANNOT LINK") || out.contains("not found") -> "链接失败: " + out.lineSequence().first()
                out.isBlank() -> "无输出（退出码 " + p.exitValue() + "）"
                else -> "退出码 " + p.exitValue() + ": " + out.lineSequence().first()
            }
        } catch (t: Throwable) { "探测异常: " + (t.message ?: t.javaClass.simpleName) }
    }
}

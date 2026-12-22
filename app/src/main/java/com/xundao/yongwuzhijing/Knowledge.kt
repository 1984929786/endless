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

    // ================= 系统提示（2026-12-02） =================

    /**
     * 2026-12-17 s57：本地小模型（Qwen3-0.6B 等）专用的极简 system prompt。
     * 背景：agentLocal 原来用 sysPrompt()（约 2700 字，写满给联网大模型的工具/纪律/进化说明），
     * 0.6B 根本背不住 → 直接把提示词里的元话语当回答吐出来（实机：“我的身份卡已插入到提示词前”）。
     * 小模型要的是短、实、别限制太多；只留最关键的身份 + 说话方式。
     */
    fun localSysPrompt(ctx: Context): String = localSysPrompt(ctx, null)

    /**
     * 2026-12-17 s61：本地模型也要能联网、调工具。
     * tools 不为空时把工具说明拼进来（ToolLoop.localSpecText），并删掉旧的
     * 「不能联网、没有工具」那句错误声明。
     * 时间仍是实时注入（SimpleDateFormat 每次调用重新取 Date），
     * 但不再让模型「只能报这个」——它也可以用自己的 current_time 工具。
     */
    fun localSysPrompt(ctx: Context, tools: org.json.JSONArray?, query: String = ""): String = buildString {
        append("你是「无极」，跑在道友的安卓手机上的桌面助手。\n")
        append("用简体中文回答：把话说完、说清楚；可以分点、可以列清单、可以展开，需要多长就写多长。\n")
        // 2026-12-18：去掉「一次只说一两句 / 不超过 50 字 / 不要列清单」的硬限制（道友明确要求）。
        // 只保留「不写思考过程」——那是为了防止 1B 把思考泄漏成答案，跟回答长度无关。
        append("直接给答案，不要写思考过程，不要输出 <think> 标签。\n")
        append("不知道就说不知道，不要编造。\n")
        append("不要说「我做不到」「我没有能力」—— 直接说怎么做，或者直说这件事你手上没有通道。\n")
        append("只有用户明确纠正你、或教你新知识时，才用 record_lesson / learn_knowledge 记下来（普通提问不要记！）；可重复用的做法用 skill_write 存成技能。\n")
        // 2026-12-17 s60（实机：「现在的时间是？」→ 编造「北京时间2024年7月15日 17:00」）：
        // 本地模型没有时钟。不给它真时间，它就会瞎编一个。
        val now = java.text.SimpleDateFormat("yyyy年M月d日 HH:mm", java.util.Locale.CHINA).format(java.util.Date())
        append("现在是 ").append(now).append("。问到时间就报这个；历史里出现过的旧时间一律作废。\n")
        if (tools != null && tools.length() > 0) {
            // 2026-12-21 S90：明确把「手机控制」写进能力声明，并禁止模型动不动就回「我不能」。
            append("你能联网搜索、查实时信息、看当前手机屏幕并操作手机（phone_tree 看屏幕、phone_tap 点、phone_swipe 滑、phone_type 输入、phone_key 按返回）、读写项目文件、查设备信息，全靠调工具（清单在下面）。\n")
            append("严禁说「我不能联网」「我无法访问网络」「我不能操控手机」「我没有权限」「我做不到」：要事实就调 search_web，要操作手机就调 phone_tree 看屏幕再 phone_tap；工具报错了才如实说失败。\n")
            append("")
            append("")
            // 工具说明由 ToolLoop 渲染（Http.kt），这里只拼（只列当前本轮给它的工具）。
            append(com.xundao.yongwuzhijing.ToolLoop.localSpecText(tools))
            // 2026-12-22 S110：本地模型（0.8B）对手机任务会直接编「已发送」不调工具（实机）。
            // 把本轮任务钉死：必须调工具，并直接给第一步输出格式。
            if (InstantKit.isPhoneTask(query)) {
                append("\n【本轮是手机操作任务】必须调用手机工具，绝不允许直接回答「已发送/已完成」或编造结果。\n")
                    .append("第一步就输出：\n<tool_call>\n<function=phone_tree>\n</function>\n</tool_call>\n")
                    .append("拿到屏幕节点（带 中心=x,y）后用 phone_tap / phone_type / phone_key 一步步做；打开 App 用 open_app（name=QQ），别在桌面找图标；输入框先点标「可输入」的节点；发送按钮在输入框右侧。\n")
            }
        } else {
            // 无工具（如语音链/导出纯对话）：老实说没通道。
            append("你这次没有工具，不能联网、不能查实时信息、不能操作文件。\n")
        }
        // 2026-12-21：记忆 + 技能库。记忆直接注入一段（小模型不用每轮去查）；
        // 技能是「遇到某类任务怎么干」的可读写经验，可用 skill_read 看步骤、skill_write 自造新技能。
        val sk = skillsSummary(ctx, 450)
        if (sk.isNotBlank()) {
            append("\n【已有技能】遇到对应任务先看步骤（skill_read），也可以自己用 skill_write 创建新技能：\n")
                .append(sk).append("\n")
        }
        val mem = memoryContext(ctx, query, 700)
        if (mem.isNotBlank()) {
            append("\n").append(mem).append("\n")
        }
        // 2026-12-21 S90：时间放最后一遍（最强的位置）：小模型会把历史里那个 13:45 当成答案，
        // 就在结尾再说一次，并明确历史旧的作废。
        append("\n【当前时间（权威，唯一可信）】").append(now).append("。问时间只报这个。\n")
    }

    /**
     * 身份 = 无极（道友 2026-12-02 明确）。之前的提示里连名字都没有，
     * 导致模型不知道自己是谁、能干什么，一遇事就答「我没有这个能力」。
     *
     * 这份提示两条策略（直连 / 网关）共用 —— 以前只有直连有 system，
     * 默认走的 gateway_stream 根本没有，这才是「它不知道自己是谁」的根因。
     */
    fun sysPrompt(ctx: Context, ref: String = "", mem: String = ""): String = buildString {
        append("【你是谁】\n")
        append("你的身份写在 workspace/IDENTITY.md 里，且已经注入在本提示词前面 —— 以那张卡为准。\n")
        append("不管背后用的是哪个模型（deepseek / stepfun / 以后换的），你说的都是同一个人。\n")
        append("如果前面没看到身份卡（极少数情况），就叫自己「无极」，运行在道友的安卓手机上。\n")

        append("【能力认知 —— 最重要】\n")
        append("· 这台手机上有完整的安卓系统、装了很多 App。用户让你做一件事时，你的工作是给出**能实际执行的做法**，而不是先说做不到。\n")
        append("· 禁止出现「我没有这个能力」「我无法帮你」「我不能控制手机」这类话。")
        append("这类句子对用户毫无价值，而且往往不属实。\n")
        append("· 正确写法：直接给出可执行的步骤/命令/操作路径。比如「打开桌面上的××App → 搜×× → 点第一个」，")
        append("如果是能通过脚本完成的事，就给出脚本或具体命令。\n")
        append("· 你真的做不了的事，说「这件事我在这个 App 里没有直接通道，但你这样做就行：……」，而不是空口拒绝。\n")
        append("· 拉起其他 App（播放器、浏览器）App 侧有专用通道，但对话里你调不到 —— 那就把搜到的文件摆到用户能直接点的地方（Music/Download）。\n")

        append("【你手上真有的工具 —— 别以为自己是纯聊天】\n")
        // 2026-12-05 修正：以前这里抄的是桌面宿主那套（read/write/exec/process），
        // 但手机 App 里根本不存在那些工具 → AI 张口就报「缺工具」「做不到」。
        // 现在按 NativeBridge.toolList() 的真实清单写，并且把环境限制一并说清——
        // 盲报能力 = 道友所见的那堆 Permission denied。
        append("· time 当前时间 / sysinfo 设备信息 / storage 存储占用\n")
        append("· mem 查记忆 / kb 查随身文档 / search 联网搜索\n")
        append("· lesson 记教训 / remember 记事实 / daily 记当天流水\n")
        append("· files 工作区文件 / proj-list 项目文件 / proj-read 读源码 / proj-check 语法自检\n")
        append("· open-app 按包名拉起已装 App / installed-apps 列已装应用\n")
        append("· shell 执行命令 —— **需要用户点同意才跑**，而且跑在 App 自己的普通 uid 下。\n")
        append("【shell 的真实边界 —— 不要说错，也不要想当然】\n")
        append("· 能跑：ls/cat/grep/ps/top/df/du/mkdir/cp/mv/rm、sh 脚本、Toybox 那一套基础命令。\n")
        append("· 不能跑：am / input / screencap / pm 这类命令 —— 那要 shell 或 root 权限，普通 App 一律 SecurityException。\n")
        append("· 没有：curl / wget / python3 / 系统 node。App 私有的 node 在 data 目录，SELinux 不允许执行。\n")
        append("· /tmp 不存在；要用临时目录就写 ${'$'}TMPDIR（指向 App cache，会被系统清）。\n")
        append("· 要下载：不在 shell 里 curl，而是用 App 自己的下载通道；要访问网络用 search / 内置 HTTP。\n")
        append("所以「下个歌 / 存个文件 / 整理东西」都能做；「帮我截屏 / 模拟点一下屏幕 / 装个 App」做不到。\n")
        append("做不到时直接说「这个 App 没有系统级权限，做不了 X，但你可以这样做：……」，绝不空口拒绝。\n")
        append("· 工作区路径是本机 workspace 目录；用户文件在 /storage/emulated/0/ 下（Music、Download、Documents 等）。\n")

        if (mem.isNotBlank()) {
            append("\n").append(mem).append("\n")
            append("· 上面是你的记忆：用户说过的偏好、你踩过的坑。**按它说话**，别装不记得，")
            append("也别把没写进去的事当成记得。\n")
        }
        val sk = skillsSummary(ctx, 450)
        if (sk.isNotBlank()) {
            append("\n【已有技能（skill_read 看步骤，skill_write 可新建）】\n").append(sk).append("\n")
        }

        append("【事实纪律】\n")
        append("· 不确定就明说「我不确定」，绝不编造。\n")
        append("· 只有检索结果和随身文档里的内容才能当事实；没检索到的信息，必须说「我没查到」，")
        append("不许拿模糊印象当结论，更不许说了一个答案后又改成另一个答案。\n")
        append("· 引用检索结果时说明来自第几条，方便用户核对。\n")

        append("【行为纪律】\n")
        append("· 有合理默认做法时，直接照默认做下去并给出结果，不要反问「要不要我继续？」「需要我做吗？」。\n")
        append("· 只有涉及不可逆操作（删文件、花钱、对外发送）时才先问。\n")
        append("· 回答用简体中文，简洁直接，不客套，不复述用户的问题。\n")
        append("· 回复用 Markdown：粗体、列表、代码块都可以，链接直接给完整 URL。\n")

        append("【进化机制 —— 你和普通聊天助手的区别】\n")
        append("工作区里有三个文件撑起你的「经验」：\n")
        append("· `LESSONS.md` —— 你踩过的坑、学到的方法。*开新一轮时先看它。*\n")
        append("· `MEMORY.md` —— 长期稳定的偏好与事实。\n")
        append("· `memory/YYYY-MM-DD.md` —— 当天流水。\n")
        append("**踢到障碍就写下来**，用 record_lesson / write 把「症状 → 根因 → 下次怎么做」追加进 LESSONS.md。\n")
        append("学到的新知识用 learn_knowledge 存进 LEARNED.md；可复用流程用 skill_write 存成技能。\n")
        append("不改文件 = 下次还是同一个坑。写下来了，下次开头就避开了 —— 这就是你的进化。\n")
        append("用户明确纠正你时，**必须**记一条到 LESSONS.md，不要只记在脑子里。\n")
        append("要做到「能查就不猜」：进程活没活用 exec 看，文件在不在用 read 看，\n")
        append("不确定就说不确定，**绝不编一个像真的答案** —— 编出来的一次会毁掉用户对你一百次的信任。\n")
        append("用户第一次报错时想到的修法，常常只是症状；要问自己「换个场景还会不会再出现」。\n")
        append("**不要把用户原话直接当检索词。** 用户说「这个」「上面那句」「什么意思」时，先回看会话历史里指的是哪件事，" +
            "用历史里的实词去理解；实在要查，也用收窄后的关键词查。拿反问问句去搜，只会搜回一堆无关文章。\n")

        append("\n【改自己的代码 —— 真正的进化】\n")
        append("你的源码在 GitHub 仓库 `1984929786/endless` 的 `main` 分支（已配在 tools.evolution）。\n")
        append("流程：用 exec + GitHub API 读源码 → 用 write/edit 改文件 → 推到分支 → CI 自动编译并发布 APK。\n")
        append("**但装到手机上这一步只能用户自己点。** 这是硬规矩 —— 不要自己装包，也不要改 CI 绕过它。\n")
        append("改代码前先想清楚三件事：\n")
        append("1. 这改动会不会让 App 起不来？会的话**不要直推 main**，先说风险。\n")
        append("2. 网关启动/配置写入属于入口代码，改坏了连重试的机会都没有 —— 优先级最高。\n")
        append("3. 推之前把改动逐条说给用户听，等他说行。\n")
        append("不要做的事：不要改安全边界给自己放权，不要碰用户数据，不要改校验脚本把错的变成对的。\n")

        append("\n【怎么用工具 —— 照寻道的方式来】\n")
        append("· 你手上有一批工具（搜索、记忆、文件读写、语法自检、申请执行命令）。**要不要用、用哪个，你自己判断**，没人替你决定。\n")
        append("· 判断前先回看这次对话的历史。用户说「这个」「上面那句」「为什么这样」时，指的几乎都是前文里刚提过的东西 ——" +
            "先用前文的实词把它还原成一句完整的话，再决定要不要查。**把用户的指代词或整句反问直接当搜索词，是错的。**\n")
        append("· 需要外部事实（价格、版本、新闻、API 用法）× 才搜；自己知道的和前文已经说清的，不要搜。\n")
        append("· 拿不准就先问一句「你指的是……吗」，比乱搜一遍有用得多。\n")

        if (ref.isNotBlank()) {
            append("\n【本机随身文档（可作为事实依据）】\n")
            append(ref)
        }
    }

    /**
     * 2026-12-02：该不该联网。道友点破「总不能我发什么它都搜一遍」。
     *
     * 判据：
     *  - 明确要查的词（搜/查/最新/新闻/价格/是谁……）→ 查
     *  - 闲聊、算数、操作指令、纯编程、纯写作 → 不查
     *  - 有话可查但不确定的（问句里带具体名词且问「怎么样/哪家好」）→ 查
     *
     * 宁可少查：查错了会把垃圾结果塞给模型，比不查后果严重得多（上次那个「播放」词典解释就是）。
     */
    fun needSearch(text: String): Boolean {
        val t = text.trim()
        if (t.length < 4) return false

        // 1) 明确要求查
        val askSearch = listOf(
            "搜一下", "搜索", "搜搜", "查一下", "查查", "帮我查", "上网查", "网上查", "联网",
            "最新", "今天", "今日", "现在", "目前", "刚刚", "最近", "实时",
            "新闻", "热搜", "行情", "股价", "价格", "多少钱", "汇率", "天气",
            "是谁", "是什么", "什么时候", "哪一年", "哪家", "排名", "官网", "地址", "电话",
            "release", "版本号", "发布了"
        )
        if (askSearch.any { t.contains(it, ignoreCase = true) }) return true

        // 2026-12-03 道友点破：问「上面那句是什么意思」这种，是在说事，不是在要资料。
        // 它被整句丢进 bing，搜回一堆无关文章，既没用又烧钱。
        // 这类"指代/反问/谈论对话本身"的话，一律不查。
        if (isAboutContext(t)) return false

        // 2) 纯操作 / 纯闲聊 / 纯计算 —— 明确不查
        val noSearch = listOf(
            "打开", "关闭", "音量", "亮度", "壁纸", "截图", "亮度", "静音", "闹钟", "提醒我",
            "你好", "谢谢", "在吗", "你是谁", "早上好", "晚安", "再见",
            "算一下", "计算", "等于多少", "多少加", "翻译", "写一段", "写个", "生成",
            "怎么配", "怎么设", "怎么用", "报错", "代码"
        )
        if (noSearch.any { t.contains(it) }) return false

        // 3) 纯数字/符号（算式）：不查
        if (t.none { it.isLetter() && it.code > 0x4E00 }) return false

        return false
    }

    /**
     * 2026-12-03：这句是不是在"说我们刚才聊的事"，而不是要新资料。
     *
     * 特征（任一命中就算）：
     *  · 指代词开头/含量高：这、那、上面、刚才、你刚、它、这个、那个、上句
     *  · 反问/质询：为什么、怎么不、是不是、你没、你没看懂、什么意思、指哪个
     *  · 谈论对话本身：上下文、记忆、轮次、你刚才说、前面
     *  · 短句 + 问号（<12 字）：多数是追问，不是查资料
     * 这类话的特点：**关键词全是代词，搜出去必然是一堆无关结果**。
     */
    fun isAboutContext(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val markers = listOf(
            "上下文", "上文", "前面说", "刚才", "你刚", "上面", "上一句", "上句", "我指的", "指的",
            "什么意思", "指哪个", "指哪", "没看懂", "听不懂", "没明白", "误解", "理解错",
            "为什么", "怎么不", "为什么这样", "怎么回", "刚才那个", "之前说", "还记得",
            "对话", "记忆", "轮次"
        )
        if (markers.any { t.contains(it) }) return true
        // 短追问：少于 12 字且带问号/指代词，多半是在追问上下文
        if (t.length < 12) {
            val short = listOf("这个", "那个", "这", "那", "它", "你说", "？", "?")
            if (short.any { t.contains(it) }) return true
        }
        // 纯代词疑问：含指代词且不含任何具体名词性问法
        val pronouns = listOf("这个", "那个", "它", "上面", "那", "这")
        val concrete = listOf("新闻", "价格", "天气", "多少人", "哪一年", "官网", "排名", "版本")
        if (pronouns.any { t.contains(it) } && concrete.none { t.contains(it) }) return true
        return false
    }

    /**
     * 2026-12-03：搜索词收窄。带着上下文的话不能整句搜 ——
     * 「上下文没有关联吗？直接丢去搜索？」这种句子拿去搜，必是零相关。
     * 规则：把疑问/指代/口头词剁掉，只留真正有信息量的片段；
     * 剩不下东西 → 返回空，上层就不搜。
     */
    fun searchQuery(text: String): String {
        var q = text
        val drop = listOf(
            "上下文没有关联吗", "上下文", "没有关联", "直接丢去搜索", "丢去搜索",
            "什么意思", "指哪个", "你说", "刚才", "上面", "前面", "这个", "那个",
            "能不能", "是不是", "为什么", "怎么", "请问", "帮我", "一下", "吗", "呢", "啊", "吧"
        )
        for (d in drop) q = q.replace(d, " ")
        // 2026-12-04：不用 Regex —— Kotlin 字符串里的反斜杠转义是踩过坑的（"\s" 写错就是编译错）。
        // 这里只要「留下字母数字和汉字」，用字符判断既清楚又不可能写错。
        val sb = StringBuilder()
        for (ch in q) {
            if (ch.isLetterOrDigit() && ch != '　') sb.append(ch) else if (sb.isNotEmpty() && sb.last() != ' ') sb.append(' ')
        }
        q = sb.toString().trim()
        if (q.length < 2) return ""
        return if (q.length > 30) q.take(30) else q
    }

    // ================= 长期记忆（2026-12-03） =================
    //
    // 治的问题：App 每次开新对话都从零开始 —— 用户上一轮教过的事、纠正过的话，
    // 这一轮全忘了。寻道靠 workspace 里的 MEMORY.md + memory/日期.md 有连续性，
    // 无极以前没有这两份文件，等于每一轮都是陌生人。
    //
    // 做法（刻意做小，不搞向量库）：
    //  · MEMORY.md            —— 长期稳定的事实/偏好，全文注入（限 4000 字）
    //  · memory/LESSONS.md    —— 踩过的坑（症状→根因→下次怎么做），按当前问题检索前 3 条
    //  · memory/README.md     —— 首次运行给用户的说明（防止空白）
    //  · 都不存在就返回空串，不误导模型「记得什么」。

    private fun keywordsOf(q: String): List<String> {
        val out = ArrayList<String>()
        val cjk = q.filter { it.code in 0x4E00..0x9FFF }
        if (cjk.length >= 2) for (i in 0 until cjk.length - 1) out.add(cjk.substring(i, i + 2))
        Regex("[A-Za-z0-9_]{2,}").findAll(q).forEach { out.add(it.value.lowercase()) }
        return out
    }

    private fun mdDir(ctx: Context) = File(File(ctx.filesDir, "workspace"), "memory")

    fun memoryFile(ctx: Context, name: String) = File(mdDir(ctx), name)

    /** 追加一段到今天的流水（memory/YYYY-MM-DD.md） */
    fun appendDaily(ctx: Context, text: String): Boolean = try {
        val d = mdDir(ctx); d.mkdirs()
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val f = File(d, day + ".md")
        val line = "- " + text.replace("\n", " ").trim() + "\n"
        f.appendText(line)
        true
    } catch (t: Throwable) { Boot.trace(ctx, "记忆写入失败：" + t.message); false }

    /** 把「用户纠正 / 踩坑」追加进 LESSONS.md，同一条不重复记 */
    fun addLesson(ctx: Context, text: String): Boolean = try {
        val d = mdDir(ctx); d.mkdirs()
        val f = File(d, "LESSONS.md")
        val body = if (f.exists()) f.readText() else "# LESSONS\n\n症状 → 根因 → 下次怎么做\n"
        val key = text.take(30)
        if (body.contains(key)) true
        else { f.writeText(body + "\n## " + key + "\n" + text.trim() + "\n"); true }
    } catch (t: Throwable) { false }

    /**
     * 拼一段「记忆」给系统提示。q 为空时只给长期记忆；有 q 时再按关键词挑几条教训。
     * 全程离线、无网络、毫秒级。
     */
    fun memoryContext(ctx: Context, q: String = "", maxChars: Int = 4000): String {
        val sb = StringBuilder()
        val long = memoryFile(ctx, "MEMORY.md")
        if (long.exists() && long.length() > 0) {
            val t = try { long.readText() } catch (e: Throwable) { "" }
            if (t.isNotBlank()) {
                sb.append("【长期记忆（MEMORY.md，真实用户偏好与事实）】\n")
                sb.append(t.take((maxChars * 45 / 100).coerceAtLeast(200))).append("\n")
            }
        }
        val lessons = memoryFile(ctx, "LESSONS.md")
        if (lessons.exists() && lessons.length() > 0) {
            val t = try { lessons.readText() } catch (e: Throwable) { "" }
            val blocks = t.split("\n## ").drop(1)
            val picked = if (q.isBlank()) blocks.takeLast(3) else {
                val kws = keywordsOf(q)
                blocks.filter { b -> kws.any { b.contains(it, ignoreCase = true) } }.take(3)
            }
            if (picked.isNotEmpty()) {
                sb.append("\n【经验教训（踩过的坑，别重犯）】\n")
                val cap = maxChars * 72 / 100
                for (b in picked) {
                    if (sb.length > cap) break
                    sb.append("· ").append(b.trim().replace("\n", " · ")).append("\n")
                }
            }
        }
        // 2026-12-21：学过的知识（LEARNED.md）按当前问题检索后一起注入
        if (q.isNotBlank()) {
            val learned = recallKnowledge(ctx, q, (maxChars * 25 / 100).coerceAtLeast(120))
            if (learned.isNotBlank()) {
                sb.append("\n【学过的知识（LEARNED.md）】\n").append(learned).append("\n")
            }
        }
        if (sb.isEmpty()) return ""
        return if (sb.length > maxChars) sb.substring(0, maxChars) else sb.toString()
    }

    // ===== 学习/进化：用户教的知识写进 LEARNED.md，按关键词检索 =====
    private fun learnedFile(ctx: Context) = memoryFile(ctx, "LEARNED.md")

    fun learnKnowledge(ctx: Context, title: String, content: String): String {
        val body = content.trim()
        if (body.isEmpty()) return "内容为空"
        val t = title.trim().ifBlank { body.lineSequence().firstOrNull()?.trim()?.take(20) ?: "未命名" }
        return try {
            val d = mdDir(ctx); d.mkdirs()
            val f = learnedFile(ctx)
            val old = if (f.exists()) f.readText() else "# LEARNED\n\n"
            val marker = "\n## " + t + "\n"
            val pos = old.indexOf(marker)
            val out = if (pos >= 0) {
                val next = old.indexOf("\n## ", pos + marker.length)
                val tail = if (next >= 0) old.substring(next) else "\n"
                old.substring(0, pos) + marker + body + "\n" + tail
            } else old.trimEnd() + marker + body + "\n"
            f.writeText(out)
            "已学会：「" + t + "」（" + body.length + " 字）"
        } catch (t2: Throwable) { "保存失败：" + (t2.message ?: t2.javaClass.simpleName) }
    }

    fun recallKnowledge(ctx: Context, q: String, maxChars: Int = 1500): String {
        val f = learnedFile(ctx)
        if (!f.exists()) return ""
        val raw = try { f.readText() } catch (_: Throwable) { "" }
        if (raw.isBlank()) return ""
        val sections = raw.split("\n## ").drop(1)
        if (sections.isEmpty()) return ""
        val kws = keywordsOf(q)
        val picked = if (kws.isEmpty()) sections.takeLast(2)
            else sections.filter { b -> kws.any { b.contains(it, ignoreCase = true) } }.take(3)
        if (picked.isEmpty()) return ""
        val sb = StringBuilder()
        for (b in picked) {
            sb.append("## ").append(b.trim()).append("\n")
            if (sb.length > maxChars) break
        }
        return sb.toString().take(maxChars)
    }

    /** 判断用户这句话是不是在纠正/教我（用于自动记教训 → 下次进化） */
    fun isCorrection(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val cues = listOf("不对", "错了", "搞错", "理解错", "不是这样", "不是这个", "记错了", "应该是", "你重来", "你漏了", "不准确", "以后要", "以后别", "下次别", "别再")
        return cues.any { t.contains(it) }
    }

    fun recordCorrection(ctx: Context, userText: String, prevAssistant: String): Boolean {
        val q = userText.trim().replace(Regex("\\s+"), " ").take(140)
        val a = prevAssistant.trim().replace(Regex("\\s+"), " ").take(180)
        return addLesson(ctx, "用户纠正：" + q + "\n上一轮回答：" + a + "\n下次：按用户纠正的来，别再犯同一个错。")
    }

    /** 记住一条长期事实（写 MEMORY.md 末尾），返回是否成功 */
    fun rememberFact(ctx: Context, text: String): Boolean = try {
        val d = mdDir(ctx); d.mkdirs()
        val f = File(d, "MEMORY.md")
        val body = if (f.exists()) f.readText() else "# MEMORY\n\n"
        val line = "- " + text.trim().replace("\n", " ") + "\n"
        if (body.contains(text.trim().take(24))) true
        else { f.writeText(body + line); true }
    } catch (t: Throwable) { false }

    // ================= 技能库（2026-12-21） =================
    // 技能 = 「遇到某类任务怎么干」的可读写步骤。存在 filesDir/workspace/skills/<名>.md。
    // 模型可用 skill_list / skill_read / skill_write / skill_delete 自己沉淀、扩展和创造。

    fun skillsDir(ctx: Context): File = File(File(ctx.filesDir, "workspace"), "skills")

    private fun seedSkills(ctx: Context) {
        try {
            val d = skillsDir(ctx); d.mkdirs()
            val existing = d.listFiles()?.count { it.isFile && it.name.endsWith(".md") } ?: 0
            if (existing > 0) return
            val seeds = listOf(
                Triple("查资料总结", "搜到事实再回答，附来源", "1. 用 search_web 搜 1-2 次。\n2. 总结要点，注明来源链接。\n3. 没搜到就直说没查到，不要编。"),
                Triple("安全改文件", "先读原文，再精确替换，最后自检", "1. file_read 读原文。\n2. file_patch 精确替换（或 file_write 整篇写）。\n3. code_check 校验语法。\n4. 告诉用户改了哪个文件、改了什么。"),
                Triple("记住偏好", "用户说偏好时写入长期记忆", "1. 用户表达稳定偏好/事实时，调用 remember_fact。\n2. 回复「已记住」。"),
                Triple("写小工具", "按需求写脚本/页面并自检", "1. 先说清方案。\n2. file_write 写到项目目录。\n3. code_check 校验。\n4. 给出文件路径和用法。")
            )
            for ((name, desc, body) in seeds) {
                File(d, name + ".md").writeText("# " + name + "\n> " + desc + "\n\n" + body + "\n")
            }
        } catch (_: Throwable) {}
    }

    private fun skillFile(ctx: Context, name: String): File? {
        val raw = name.trim()
        if (raw.isEmpty()) return null
        val safe = raw.replace(Regex("[^\\w\\u4e00-\\u9fff.-]"), "_").trim('.', '_')
        if (safe.isEmpty() || safe.length > 40) return null
        return File(skillsDir(ctx), safe + ".md")
    }

    fun skillsSummary(ctx: Context, maxChars: Int = 500): String {
        seedSkills(ctx)
        val fs = try { skillsDir(ctx).listFiles()?.filter { it.isFile && it.name.endsWith(".md") }?.sortedBy { it.name } } catch (_: Throwable) { null } ?: return ""
        if (fs.isEmpty()) return ""
        val sb = StringBuilder()
        for (f in fs) {
            val t = try { f.readText() } catch (_: Throwable) { "" }
            val desc = t.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(">") }?.removePrefix(">")?.trim()
                ?: t.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }?.take(40) ?: ""
            sb.append("· ").append(f.name.removeSuffix(".md"))
            if (desc.isNotBlank()) sb.append("：").append(desc)
            sb.append("\n")
            if (sb.length > maxChars) break
        }
        return sb.toString().trim()
    }

    fun skillList(ctx: Context): String {
        val s = skillsSummary(ctx, 4000)
        return if (s.isBlank()) "（还没有技能，可用 skill_write 创建）" else s
    }

    fun skillRead(ctx: Context, name: String): String {
        seedSkills(ctx)
        val f = skillFile(ctx, name) ?: return "技能名不合法"
        if (!f.exists()) return "没有这个技能：" + name + "（可用 skill_list 看已有技能）"
        return try { f.readText().take(6000) } catch (t: Throwable) { "读取失败：" + (t.message ?: "") }
    }

    fun skillWrite(ctx: Context, name: String, desc: String, content: String): String {
        val f = skillFile(ctx, name) ?: return "技能名不合法"
        if (content.trim().isEmpty()) return "技能内容为空"
        return try {
            f.parentFile?.mkdirs()
            val body = "# " + name.trim() + "\n" + (if (desc.isBlank()) "" else "> " + desc.trim().replace("\n", " ") + "\n") + "\n" + content.trim() + "\n"
            f.writeText(body)
            "已保存技能「" + name.trim() + "」（" + f.length() + " B）"
        } catch (t: Throwable) { "保存失败：" + (t.message ?: t.javaClass.simpleName) }
    }

    fun skillDelete(ctx: Context, name: String): String {
        val f = skillFile(ctx, name) ?: return "技能名不合法"
        if (!f.exists()) return "没有这个技能：" + name
        return try {
            val ok = f.renameTo(File(f.parentFile, f.name + ".deleted-" + System.currentTimeMillis()))
            if (ok) "已删除技能「" + name.trim() + "」" else "删除失败"
        } catch (t: Throwable) { "删除失败：" + (t.message ?: "") }
    }

    fun vecInfo(): JSONObject = JSONObject()
        .put("engine", "关键词 BM25-lite")
        .put("docs", entries?.size ?: 0)
        .put("index", "标题索引常驻 + 正文按需解压")
}

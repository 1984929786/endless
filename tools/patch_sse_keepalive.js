#!/usr/bin/env node
/**
 * 给开放助手运行时的 oc.zip 打「SSE 保活 + 工具进度」补丁。
 *
 * 用法：
 *   node tools/patch_sse_keepalive.js <oc.zip>            # 打补丁
 *   node tools/patch_sse_keepalive.js <oc.zip> --check    # 只校验，未生效退出码 1
 *
 * 也能直接指向解构包的目录（<包里>/dist/gateway-cli-*.js 存在即可），方便本地红→绿对照。
 *
 * ── 治的病 ─────────────────────────────────────────────────────────────
 * /v1/chat/completions 的 SSE 通道，在「模型调工具 → 工具跑很久 → 模型再说」这段
 * 时间里一个字节都不写。客户端（App）读到的是彻底的空。看门狗到点就断连，
 * 用户看到的是「转了半天，然后没了」。
 *
 * 这不是超时设得短，是链路上真的没有任何字节。把超时改成 10 分钟只会让人多等十分钟。
 *
 * ── 怎么治 ─────────────────────────────────────────────────────────────
 * 1. 保活：每 OPENCLAW_SSE_KEEPALIVE_MS（默认 5000）毫秒写一行 `: keep-alive`
 *    这是 SSE 标准的注释帧，客户端会忽略内容，但字节流动起来了，连接不会被判死。
 * 2. 进度：tool 事件 phase=start 时先吐一行「（正在执行：xxx）」，让用户知道在跑什么。
 *    phase=update 不报 —— 每个 partial 结果都来一次会把界面刷爆。
 * 3. 收尾：真模型正文到达前先补一个换行，不跟进度行粘成一行。
 * 4. 清理：正常结束 / 连接断开 / 抛异常，三条路都清掉定时器（否则定时器往已关闭的
 *    响应写，Node 里会抛 ERR_STREAM_WRITE_AFTER_END）。
 *
 * ── 可配 ───────────────────────────────────────────────────────────────
 * OPENCLAW_SSE_KEEPALIVE_MS   保活间隔毫秒；<=0 关闭保活
 * OPENCLAW_SSE_TOOL_PROGRESS  设为 0 关掉进度行
 *
 * ── 为什么校验这么啰嗦 ─────────────────────────────────────────────────
 * 这个补丁以前出过三次「看着打上了，其实语法坏了」：
 *   · A_HEAD 只吞了一行，残留三个局部声明 → 重复监听器 → 括号失衡
 *   · R_TOOL 漏了 if 开头 → assistant 分支孤立
 *   · stopKeepAlive() 落到 (async)() 体外
 * 教训写在 SOUL 里：错误不能只变成记忆，要变成断言。
 * 所以这里做三件事：
 *   1) 目标片段必须**唯一命中**，命中 0 次或多次都直接失败（不猜）
 *   2) acorn 解析整文件（找不到 acorn 就 FAIL，不静默跳过）
 *   3) 8 项行为断言，外加一条反向断言（原本的 resolveAgentResponseText( 必须还在，
 *      防止把整段逻辑替换没了却语法仍然合法）
 */
'use strict';

const fs = require('fs');
const path = require('path');
const os = require('os');
const zlib = require('zlib');

// ───────────────────────── 目标定位 ─────────────────────────

/** dist 里 gateway-cli 的文件名带 hash，每次上游升级都会变，所以按前缀找 */
const GW_RE = /^gateway-cli-[A-Za-z0-9_-]+\.js$/;

function findGatewayJs(distDir) {
  if (!fs.existsSync(distDir)) return null;
  const hit = fs.readdirSync(distDir).filter((f) => GW_RE.test(f));
  if (hit.length === 0) return null;
  if (hit.length > 1) {
    // 多于一个说明这份包里混了两次构建产物，选哪个都可能错 → 直接报错
    throw new Error('dist 里有多于一个 gateway-cli-*.js：' + hit.join(', '));
  }
  return path.join(distDir, hit[0]);
}

// ───────────────────────── 补丁正文 ─────────────────────────
//
// 下面每个片段都是「在原始文件里必须恰好出现一次」的锚点。
// 原文片段请对照 npm 官方包 openclaw-2026.4.2 的 dist/gateway-cli 核对过。

/**
 * A: 头部 —— 在 setSseHeaders(res) 之后、注册 onAgentEvent 之前，插入保活与进度基础设施。
 *
 * 注意 A_HEAD 必须一直吞到 `if (evt.stream === "assistant") {` 之前，
 * 否则残留的 let 声明会和新代码重复。
 */
const A_HEAD_OLD = `\tsetSseHeaders(res);
\tlet wroteRole = false;
\tlet sawAssistantDelta = false;
\tlet closed = false;
\tconst unsubscribe = onAgentEvent((evt) => {
\t\tif (evt.runId !== runId) return;
\t\tif (closed) return;
`;

/** B: tool 分支的真正锚点（同一文件里 lifecycle 出现两次，必须连上下文才唯一） */
const B_TOOL_ANCHOR_OLD = `\t\t\t\twroteRole = true;
\t\t\t\twriteAssistantRoleChunk(res, {
\t\t\t\t\trunId,
\t\t\t\t\tmodel
\t\t\t\t});
\t\t\t}
\t\t\tsawAssistantDelta = true;
\t\t\twriteAssistantContentChunk(res, {
\t\t\t\trunId,
\t\t\t\tmodel,
\t\t\t\tcontent,
\t\t\t\tfinishReason: null
\t\t\t});
\t\t\treturn;
\t\t}
\t\tif (evt.stream === "lifecycle") {
`;

const B_TOOL_ANCHOR_NEW = `\t\t\t\twroteRole = true;
\t\t\t\twriteAssistantRoleChunk(res, {
\t\t\t\t\trunId,
\t\t\t\t\tmodel
\t\t\t\t});
\t\t\t}
\t\t\tsawAssistantDelta = true;
\t\t\twriteAssistantContentChunk(res, {
\t\t\t\trunId,
\t\t\t\tmodel,
\t\t\t\tcontent,
\t\t\t\tfinishReason: null
\t\t\t});
\t\t\treturn;
\t\t}
\t\tif (evt.stream === "tool") {
\t\t\tif (!toolProgressEnabled) return;
\t\t\t// 2026-12-03：不再往正文里塞中文句子，改发结构化标记。
\t\t\t// App 侧解析后渲染成工具卡片（像 Control UI 的「⚡ 1 tool exec」）。
\t\t\t// 老客户端不认识标记 → 纯文本显示，不影响可用。
\t\t\t// update 太密（每个 partial 结果都来一次），只报 start / end。
\t\t\tconst tph = evt.data?.phase;
\t\t\tconst tn = typeof evt.data?.name === "string" ? evt.data.name : "";
\t\t\tif (!tn || tn === "webchat_deliver") return;
\t\t\tif (tph === "start") {
\t\t\t\temitProgress("<<WZJ:tool|" + tn + ">>");
\t\t\t\treturn;
\t\t\t}
\t\t\tif (tph === "end" || tph === "error" || tph === "done") {
\t\t\t\temitProgress("<<WZJ:tool_done|" + tn + ">>");
\t\t\t\treturn;
\t\t\t}
\t\t\treturn;
\t\t}
\t\tif (evt.stream === "lifecycle") {
`;

const A_HEAD_NEW = `\tsetSseHeaders(res);
\tlet wroteRole = false;
\tlet sawAssistantDelta = false;
\tlet closed = false;
\t// ---- SSE 保活（打补丁加入）----
\t// 工具执行期间上游一个字节都不写，客户端会把连接判死。
\t// 这里定时写 SSE 注释帧，保住连接，同时让界面知道「还在跑」。
\tconst keepAliveRaw = Number(process.env.OPENCLAW_SSE_KEEPALIVE_MS);
\tconst keepAliveMs = Number.isFinite(keepAliveRaw) ? keepAliveRaw : 5000;
\tconst toolProgressEnabled = process.env.OPENCLAW_SSE_TOOL_PROGRESS !== "0";
\tlet keepAliveTimer = null;
\tconst stopKeepAlive = () => {
\t\tif (keepAliveTimer) {
\t\t\tclearInterval(keepAliveTimer);
\t\t\tkeepAliveTimer = null;
\t\t}
\t};
\tconst startKeepAlive = () => {
\t\tif (keepAliveTimer || closed || keepAliveMs <= 0) return;
\t\tkeepAliveTimer = setInterval(() => {
\t\t\tif (closed) {
\t\t\t\tstopKeepAlive();
\t\t\t\treturn;
\t\t\t}
\t\t\ttry {
\t\t\t\tres.write(": keep-alive\\n\\n");
\t\t\t} catch (_) {
\t\t\t\tstopKeepAlive();
\t\t\t}
\t\t}, keepAliveMs);
\t\tif (typeof keepAliveTimer.unref === "function") keepAliveTimer.unref();
\t};
\t// 进度行：先写 role，再写正文，前端才能把它当助手消息渲染
\tlet lastProgressText = "";
\t// 2026-12-05：本轮是否已发过「切到正文」分隔符。用它而不是 lastProgressText，
\t//   否则每个 delta 都会重发一次标记（实测：每字前面插一条）。
\tlet sentTextMarker = false;
\tconst ensureRole = () => {
\t\tif (wroteRole) return;
\t\twroteRole = true;
\t\ttry {
\t\t\tres.write(
\t\t\t\t"sse: " +
\t\t\t\t\tJSON.stringify({
\t\t\t\t\t\tchoices: [{ delta: { role: "assistant" }, index: 0 }]
\t\t\t\t\t}) +
\t\t\t\t\t"\\n\\n"
\t\t\t);
\t\t} catch (_) {}
\t};
\tconst emitProgress = (text) => {
\t\tif (!text || closed) return;
\t\tensureRole();
\t\t// 2026-12-05：<<WZJ:text>> 是分隔符，不是「有进度待清」的状态。
\t\t//   以前它也写进 lastProgressText，导致每个字都重新满足 if(lastProgressText)，
\t\t//   于是每个字前面都插一条标记（实测：工作 / 标记 / 区 / 标记 / 里有）。
\t\tlastProgressText = text === "<<WZJ:text>>" ? "" : text;
\t\tsawAssistantDelta = true;
\t\ttry {
\t\t\tres.write(
\t\t\t\t"sse: " +
\t\t\t\t\tJSON.stringify({
\t\t\t\t\t\tchoices: [{ delta: { content: text }, index: 0 }]
\t\t\t\t\t}) +
\t\t\t\t\t"\\n\\n"
\t\t\t);
\t\t} catch (_) {}
\t};
\tconst unsubscribe = onAgentEvent((evt) => {
\t\tif (evt.runId !== runId) return;
\t\tif (closed) return;
\t\tstartKeepAlive();
`;

/**
 * B: tool 分支 —— 在生命周期分支之前插入。
 */


/**
 * C: 正文换行收尾 —— assistant 分支里，真正文来之前把进度行断行。
 */
const C_NL_OLD = `\t\tif (evt.stream === "assistant") {
\t\t\tconst content = resolveAssistantStreamDeltaText(evt) ?? "";
\t\t\tif (!content) return;
\t\t\tif (!wroteRole) {
`;

const C_NL_NEW = `\t\tif (evt.stream === "assistant") {
\t\t\t// 2026-12-03：真正文到了，发一个「切到正文」标记。
\t\t\t// 不再写换行——换成结构化切分，App 从这里开始把后续当正文渲染。
\t\t\t// 2026-12-05 寻道修（道友实测：每个字都被标记撕开）：
\t\t\t//   旧写法用 lastProgressText 当开关，而 emitProgress 又把 text 写回 lastProgressText，
\t\t\t//   于是每吐一个字都满足 if(lastProgressText) → 再发一次标记。
\t\t\t//   实测日志：工作 / <<WZJ:text>> / 区 / <<WZJ:text>> / 里有 …
\t\t\t//   改用独立布尔，发过就不再发；且不再把分隔符记进 lastProgressText。
\t\t\tif (!sentTextMarker) {
\t\t\t\tsentTextMarker = true;
\t\t\t\tlastProgressText = "";
\t\t\t\ttry {
\t\t\t\t\tres.write(
\t\t\t\t\t\t"sse: " +
\t\t\t\t\t\t\tJSON.stringify({
\t\t\t\t\t\t\t\tchoices: [{ delta: { content: "<<WZJ:text>>" }, index: 0 }]
\t\t\t\t\t\t\t}) +
\t\t\t\t\t\t\t"\\n\\n"
\t\t\t\t\t);
\t\t\t\t} catch (_) {}
\t\t\t}
\t\t\tconst content = resolveAssistantStreamDeltaText(evt) ?? "";
\t\t\tif (!content) return;
\t\t\tif (!wroteRole) {
`;

/**
 * D: 收尾清理 —— 主流程 finally 里停定时器。
 */
const D_FIN_OLD = `\t\t} finally {
\t\t\tif (!closed) {
\t\t\t\tclosed = true;
\t\t\t\tunsubscribe();
\t\t\t\twriteDone(res);
\t\t\t\tres.end();
\t\t\t}
\t\t}
\t})();
\treturn true;
`;

const D_FIN_NEW = `\t\t} finally {
\t\t\t// 无论正常结束/异常/断开，定时器必须停：
\t\t\t// 往已 end 的响应里写会抛 ERR_STREAM_WRITE_AFTER_END。
\t\t\tstopKeepAlive();
\t\t\tif (!closed) {
\t\t\t\tclosed = true;
\t\t\t\tunsubscribe();
\t\t\t\twriteDone(res);
\t\t\t\tres.end();
\t\t\t}
\t\t}
\t})();
\treturn true;
`;

/** 断开也要停（否则定时器往死连接写） */
const E_CLOSE_OLD = `\t\t\t\tres.end();
\t\t\t}
\t\t}
\t});
\treq.on("close", () => {
\t\tclosed = true;
\t\tunsubscribe();
\t});
`;

const E_CLOSE_NEW = `\t\t\t\tres.end();
\t\t\t}
\t\t}
\t});
\treq.on("close", () => {
\t\t// 客户端断了：定时器必须停，否则往已关闭的 res 写会抛 ERR_STREAM_WRITE_AFTER_END
\t\tclosed = true;
\t\tstopKeepAlive();
\t\tunsubscribe();
\t});
`;

/** 8 项行为断言 + 1 条反向断言 */
const ASSERTS = [
  ['保活帧写入', (s) => s.includes('res.write(": keep-alive\\n\\n")')],
  ['保活定时器', (s) => s.includes('keepAliveTimer = setInterval(')],
  ['保活间隔可配', (s) => s.includes('OPENCLAW_SSE_KEEPALIVE_MS')],
  ['工具进度可关', (s) => s.includes('OPENCLAW_SSE_TOOL_PROGRESS')],
  ['tool 只报始末两相', (s) => s.includes('tph === "start"') && s.includes('tph === "end"')],
  ['工具开始标记', (s) => s.includes('<<WZJ:tool|')],
  ['工具结束标记', (s) => s.includes('<<WZJ:tool_done|')],
  ['正文切分标记', (s) => s.includes('<<WZJ:text>>')],
  ['进度状态有载体', (s) => s.includes('lastProgressText')],
  // 2026-12-05 寻道（道友实测：正文被切碎）：
  //   旧写法用 lastProgressText 当「该发分隔符了」的开关，而 emitProgress 又把 text
  //   写回 lastProgressText，于是每吐一个字都再发一次 <<WZJ:text>>。
  //   实测日志：工作 / 标记 / 区 / 标记 / 里有 —— 正文彻底被礁碎。
  //   用独立布尔 + 不把分隔符记回状态，才是真修好。
  ['分隔符只发一次（独立开关）', (s) => s.includes('sentTextMarker')],
  ['分隔符不复写进度状态', (s) => s.includes('text === "<<WZJ:text>>" ? "" : text')],
  ['结束清理定时器', (s) => s.includes('stopKeepAlive();')],
];

const MUST_KEEP = 'resolveAgentResponseText(';

// ───────────────────────── 实现 ─────────────────────────

function loadAcorn() {
  const cands = [
    path.join(__dirname, 'node_modules', 'acorn'),
    path.join(__dirname, '..', 'node_modules', 'acorn'),
    // 本机（安卓 OpenClaw 运行时）路径，方便离线自测
    '/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn',
  ];
  for (const c of cands) {
    try {
      return require(c);
    } catch (_) {}
  }
  return null;
}

function replaceOnce(src, oldText, newText, label) {
  const first = src.indexOf(oldText);
  if (first < 0) throw new Error('锚点未命中：' + label);
  const second = src.indexOf(oldText, first + 1);
  if (second >= 0) throw new Error('锚点命中多次（应唯一）：' + label);
  return src.slice(0, first) + newText + src.slice(first + oldText.length);
}

/** 应用补丁；已打过的返回 null */
function applyPatch(src) {
  if (src.includes('keepAliveTimer')) return null; // 已打过
  let out = src;
  out = replaceOnce(out, A_HEAD_OLD, A_HEAD_NEW, 'A 头部（setSseHeaders 之后）');
  out = replaceOnce(out, C_NL_OLD, C_NL_NEW, 'C assistant 换行收尾');
  out = replaceOnce(out, B_TOOL_ANCHOR_OLD, B_TOOL_ANCHOR_NEW, 'B tool 进度分支');
  out = replaceOnce(out, D_FIN_OLD, D_FIN_NEW, 'D finally 清理');
  out = replaceOnce(out, E_CLOSE_OLD, E_CLOSE_NEW, 'E req.close 清理');
  return out;
}

function verify(src) {
  const errs = [];
  for (const [name, fn] of ASSERTS) {
    if (!fn(src)) errs.push('缺：' + name);
  }
  if (!src.includes(MUST_KEEP)) errs.push('反向断言失败：原有 ' + MUST_KEEP + ' 不见了');
  const acorn = loadAcorn();
  if (!acorn) {
    errs.push('找不到 acorn（已试：tools/node_modules、仓库 node_modules、运行时 node_modules）');
  } else {
    try {
      acorn.parse(src, { ecmaVersion: 'latest', sourceType: 'module' });
    } catch (e) {
      errs.push('语法错误：' + e.message);
    }
  }
  return errs;
}

// ───────────────────────── zip 读写 ─────────────────────────
//
// 只做「整包重写」这一种操作：读中央目录 → 换掉目标条目 → 重新打包。
// 不玩原地补丁（F29：只补尾会让中央目录偏移全错）。
//
// ── 这个大包的特殊性（2026-12-02 逐字段核对出来的，不是猜的）──
// 1. 条目数 85793 > 65535，所以它是 zip64：
//    · EOCD 的 count 字段是 65535 封顶
//    · 真正的条数在 zip64 EOCD 记录里（PK\x06\x06，紧挨 locator 之前）
//    · 本地头 version needed = 20，csz/usz 写的是**真实值**（不是占位符）
//    · 本地头不带 extra，中央目录 extra 也是空
// 2. 里面有**嵌套 zip**（自举包的 node_modules 里就有 .zip），
//    所以绝不能靠扫 "PK\x05\x06" 找 EOCD —— 会命中内层。一律从文件尾部定位 + locator 指向。
//
// 这套实现就是照着上面这些事实写的：保留原格式（zip64 when needed），
// 只改内容，不改变条目的组织方式。

const SIG_LFH = 0x04034b50;
const SIG_CD = 0x02014b50;
const SIG_EOCD = 0x06054b50;
const SIG_Z64_EOCD = 0x06064b50;
const SIG_Z64_LOC = 0x07064b50;

/**
 * 读 zip。
 * 定位方式：文件尾 22 字节找 EOCD → 若有 locator 则跟随读 zip64 EOCD 取真实条数。
 * 不信 EOCD 的 count 字段（大包会被封顶成 65535）。
 */
function readZip(buf) {
  let eocd = -1;
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 65557); i--) {
    if (buf.readUInt32LE(i) === SIG_EOCD) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) throw new Error('不是 zip：找不到 EOCD');

  let count = buf.readUInt16LE(eocd + 10);
  let cdOff = buf.readUInt32LE(eocd + 16);
  let cdSize = buf.readUInt32LE(eocd + 12);

  // 有 zip64 locator 就以 zip64 EOCD 为准
  if (eocd >= 20 && buf.readUInt32LE(eocd - 20) === SIG_Z64_LOC) {
    const z64Off = Number(buf.readBigUInt64LE(eocd - 20 + 8));
    if (z64Off + 56 <= buf.length && buf.readUInt32LE(z64Off) === SIG_Z64_EOCD) {
      count = Number(buf.readBigUInt64LE(z64Off + 32));
      cdSize = Number(buf.readBigUInt64LE(z64Off + 40));
      cdOff = Number(buf.readBigUInt64LE(z64Off + 48));
    }
  }

  const entries = [];
  let p = cdOff;
  while (p + 46 <= buf.length && buf.readUInt32LE(p) === SIG_CD) {
    const flags = buf.readUInt16LE(p + 8);
    const method = buf.readUInt16LE(p + 10);
    const dostime = buf.readUInt16LE(p + 12);
    const dosdate = buf.readUInt16LE(p + 14);
    const crc = buf.readUInt32LE(p + 16);
    const csz = buf.readUInt32LE(p + 20);
    const usz = buf.readUInt32LE(p + 24);
    const nlen = buf.readUInt16LE(p + 28);
    const elen = buf.readUInt16LE(p + 30);
    const clen = buf.readUInt16LE(p + 32);
    const lho = buf.readUInt32LE(p + 42);
    const name = buf.toString('utf8', p + 46, p + 46 + nlen);
    const extra = buf.slice(p + 46 + nlen, p + 46 + nlen + elen);
    const comment = buf.slice(p + 46 + nlen + elen, p + 46 + nlen + elen + clen);

    // 本地头定位：lho 可能是 zip64 占位，真值在中央目录 extra 的 0x0001 里
    let realLho = lho;
    if (lho === 0xffffffff) {
      const z = findZip64(extra);
      if (!z) throw new Error('lho 是 zip64 占位但 extra 里没有 zip64：' + name);
      let r = 0;
      if (usz === 0xffffffff) r += 8;
      if (csz === 0xffffffff) r += 8;
      if (r + 8 <= z.payload.length) realLho = Number(z.payload.readBigUInt64LE(r));
    }
    const lnlen = buf.readUInt16LE(realLho + 26);
    const lelen = buf.readUInt16LE(realLho + 28);
    const dataOff = realLho + 30 + lnlen + lelen;

    entries.push({
      name,
      flags,
      method,
      dostime,
      dosdate,
      crc,
      csz,
      usz,
      extra,
      comment,
      data: buf.slice(dataOff, dataOff + csz),
    });
    p += 46 + nlen + elen + clen;
  }

  if (entries.length !== count) {
    throw new Error('中央目录条目数不符：记录 ' + count + '，实际走到 ' + entries.length);
  }
  return { entries };
}

/** 找出 extra 里的 zip64（0x0001）；残缺或没有就返回 null */
function findZip64(extra) {
  let q = 0;
  while (q + 4 <= extra.length) {
    const id = extra.readUInt16LE(q);
    const sz = extra.readUInt16LE(q + 2);
    const end = q + 4 + sz;
    if (end > extra.length) return null;
    if (id === 0x0001) return { payload: extra.slice(q + 4, end) };
    q = end;
  }
  return null;
}

/** 剔除 0x0001（zip64），其余字段原样保留 */
function stripZip64(extra) {
  const out = [];
  let q = 0;
  while (q + 4 <= extra.length) {
    const id = extra.readUInt16LE(q);
    const sz = extra.readUInt16LE(q + 2);
    const end = q + 4 + sz;
    if (end > extra.length) break;
    if (id !== 0x0001) out.push(extra.slice(q, end));
    q = end;
  }
  return Buffer.concat(out);
}

/**
 * 重写 zip。
 *
 * 策略：保持原包的格式特征 ——
 *   · 单条目数据 < 4G 时，本地头/中央目录写真实 csz/usz，extra 不带 zip64
 *     （原包就是这么写的，Android 侧的 Java 解压器也认这个格式）
 *   · 条目数 > 65535 时，EOCD 的 count 写 65535，并补 zip64 EOCD + locator
 *   · 只有真超过 4G 的条目才走 zip64 占位 + extra（本包没有，但留着以防万一）
 */
function writeZip(entries) {
  const chunks = [];
  const central = [];
  let offset = 0;

  for (const e of entries) {
    const nameBuf = Buffer.from(e.name, 'utf8');
    const needZ64 = e.csz >= 0xffffffff || e.usz >= 0xffffffff;
    const lextra = needZ64 ? zip64Extra(e) : Buffer.alloc(0);

    const lh = Buffer.alloc(30);
    lh.writeUInt32LE(SIG_LFH, 0);
    lh.writeUInt16LE(needZ64 ? 45 : 20, 4); // version needed to extract
    lh.writeUInt16LE(e.flags, 6);
    lh.writeUInt16LE(e.method, 8);
    lh.writeUInt16LE(e.dostime, 10);
    lh.writeUInt16LE(e.dosdate, 12);
    lh.writeUInt32LE(e.crc, 14);
    lh.writeUInt32LE(needZ64 ? 0xffffffff : e.csz, 18);
    lh.writeUInt32LE(needZ64 ? 0xffffffff : e.usz, 22);
    lh.writeUInt16LE(nameBuf.length, 26);
    lh.writeUInt16LE(lextra.length, 28);
    chunks.push(lh, nameBuf, lextra, e.data);

    const cextra = needZ64
      ? Buffer.concat([e.extraNoZ64 || Buffer.alloc(0), zip64Extra(e)])
      : e.extraNoZ64 || Buffer.alloc(0);

    const ch = Buffer.alloc(46);
    ch.writeUInt32LE(SIG_CD, 0);
    ch.writeUInt16LE(needZ64 ? 45 : 20, 4); // version made by
    ch.writeUInt16LE(needZ64 ? 45 : 20, 6); // version needed
    ch.writeUInt16LE(e.flags, 8);
    ch.writeUInt16LE(e.method, 10);
    ch.writeUInt16LE(e.dostime, 12);
    ch.writeUInt16LE(e.dosdate, 14);
    ch.writeUInt32LE(e.crc, 16);
    ch.writeUInt32LE(needZ64 ? 0xffffffff : e.csz, 20);
    ch.writeUInt32LE(needZ64 ? 0xffffffff : e.usz, 24);
    ch.writeUInt16LE(nameBuf.length, 28);
    ch.writeUInt16LE(cextra.length, 30);
    ch.writeUInt16LE(e.comment.length, 32);
    ch.writeUInt16LE(0, 34); // disk number start
    ch.writeUInt16LE(0, 36); // internal attrs
    ch.writeUInt32LE(0, 38); // external attrs
    ch.writeUInt32LE(offset, 42); // 64 位偏移由 zip64 兜底；本包 < 4G 直接写
    central.push(ch, nameBuf, cextra, e.comment);

    offset += lh.length + nameBuf.length + lextra.length + e.data.length;
  }

  const cdBuf = Buffer.concat(central);
  const n = entries.length;
  const out = [...chunks, cdBuf];

  if (n > 0xffff || offset >= 0xffffffff) {
    // zip64 EOCD 记录（56 字节：4 sig + 8 size + 2+2 ver + 4+4 disk + 8+8 cnt + 8 cdSize + 8 cdOff）
    const z = Buffer.alloc(56);
    z.writeUInt32LE(SIG_Z64_EOCD, 0);
    z.writeBigUInt64LE(44n, 4); // 本记录剩余字节数
    z.writeUInt16LE(45, 12);
    z.writeUInt16LE(45, 14);
    z.writeUInt32LE(0, 16);
    z.writeUInt32LE(0, 20);
    z.writeBigUInt64LE(BigInt(n), 24);
    z.writeBigUInt64LE(BigInt(n), 32);
    z.writeBigUInt64LE(BigInt(cdBuf.length), 40);
    z.writeBigUInt64LE(BigInt(offset), 48);
    out.push(z);

    // zip64 locator（20 字节）
    const loc = Buffer.alloc(20);
    loc.writeUInt32LE(SIG_Z64_LOC, 0);
    loc.writeUInt32LE(0, 4);
    loc.writeBigUInt64LE(BigInt(offset + cdBuf.length), 8);
    loc.writeUInt32LE(1, 16);
    out.push(loc);
  }

  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(SIG_EOCD, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(Math.min(n, 0xffff), 8);
  eocd.writeUInt16LE(Math.min(n, 0xffff), 10);
  eocd.writeUInt32LE(Math.min(cdBuf.length, 0xffffffff), 12);
  eocd.writeUInt32LE(Math.min(offset, 0xffffffff), 16);
  eocd.writeUInt16LE(0, 20);
  out.push(eocd);

  return Buffer.concat(out);
}

/** 只在条目真超 4G 时才用 */
function zip64Extra(e) {
  const b = Buffer.alloc(20);
  b.writeUInt16LE(0x0001, 0);
  b.writeUInt16LE(16, 2);
  b.writeBigUInt64LE(BigInt(e.usz), 4);
  b.writeBigUInt64LE(BigInt(e.csz), 12);
  return b;
}

/** 重新压缩一个条目 */
function reencode(entry, text) {
  const raw = Buffer.from(text, 'utf8');
  entry.crc = crc32(raw);
  entry.usz = raw.length;
  if (entry.method === 8) {
    const c = zlib.deflateRawSync(raw, { level: 9 });
    entry.data = c;
    entry.csz = c.length;
  } else {
    entry.data = raw;
    entry.csz = raw.length;
    entry.method = 0;
  }
  return entry;
}

let CRC_TABLE = null;
function crc32(buf) {
  if (!CRC_TABLE) {
    CRC_TABLE = new Int32Array(256);
    for (let n = 0; n < 256; n++) {
      let c = n;
      for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
      CRC_TABLE[n] = c;
    }
  }
  let c = -1;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ -1) >>> 0;
}

// ───────────────────────── 主流程 ─────────────────────────

/**
 * 只做语法检查。导出给 selftest_keepalive.js 用：
 * 它需要验证「替身文件本身合法」，但 acorn 在仓库里没有 node_modules，
 * 必须走 loadAcorn() 的候选路径，不能自己 require。
 * 找不到 acorn 直接抛错 —— 和 verify 一个口径，不允许静默跳过。
 */
function parseCheck(src) {
  const acorn = loadAcorn();
  if (!acorn) throw new Error('找不到 acorn（候选路径均不可用）');
  return acorn.parse(src, { ecmaVersion: 'latest', sourceType: 'script' });
}

function isZip(p) {
  const fd = fs.openSync(p, 'r');
  const b = Buffer.alloc(4);
  fs.readSync(fd, b, 0, 4, 0);
  fs.closeSync(fd);
  return b.readUInt32LE(0) === 0x04034b50;
}

function doZip(target, checkOnly) {
  const buf = fs.readFileSync(target);
  const z = readZip(buf);
  const idx = z.entries.findIndex((e) => GW_RE.test(path.basename(e.name)) && e.name.startsWith('dist/'));
  if (idx < 0) throw new Error('oc.zip 里没有 dist/gateway-cli-*.js');
  const e = z.entries[idx];
  const src = (e.method === 8 ? zlib.inflateRawSync(e.data) : e.data).toString('utf8');

  if (checkOnly) {
    const errs = verify(src);
    if (errs.length) {
      console.error('✗ SSE 保活补丁校验失败：' + target + '  [' + e.name + ']');
      errs.forEach((x) => console.error('  - ' + x));
      process.exit(1);
    }
    console.log('✓ SSE 保活补丁已就位并通过全部校验：' + e.name);
    return;
  }

  const out = applyPatch(src);
  if (out === null) {
    console.log('= 已打过，跳过：' + e.name);
    return;
  }
  const errs = verify(out);
  if (errs.length) {
    console.error('✗ 打补丁后自检不通过，未写回：');
    errs.forEach((x) => console.error('  - ' + x));
    process.exit(1);
  }
  z.entries[idx] = reencode(e, out);
  const before = buf.length;
  const nb = writeZip(z.entries);
  // 回读校验：条目数一致、目标条目内容可读且含新代码
  const back = readZip(nb);
  if (back.entries.length !== z.entries.length) throw new Error('回读条目数不一致');
  const be = back.entries.find((x) => x.name === e.name);
  const bsrc = (be.method === 8 ? zlib.inflateRawSync(be.data) : be.data).toString('utf8');
  if (!bsrc.includes('keepAliveTimer')) throw new Error('回读内容不含补丁');
  fs.writeFileSync(target + '.tmp', nb);
  fs.renameSync(target + '.tmp', target);
  console.log('✓ 已打补丁：' + target + '  [' + e.name + ']');
  console.log('  zip ' + before + ' → ' + nb.length + ' 字节，条目 ' + back.entries.length);
}

function main() {
  const args = process.argv.slice(2);
  const checkOnly = args.includes('--check');
  const target = args.find((a) => !a.startsWith('--'));
  if (!target) {
    console.error('用法：node tools/patch_sse_keepalive.js <oc.zip|包目录> [--check]');
    process.exit(2);
  }
  if (!fs.existsSync(target)) {
    console.error('目标不存在：' + target);
    process.exit(2);
  }
  try {
    if (fs.statSync(target).isDirectory()) {
      const gw = findGatewayJs(path.join(target, 'dist'));
      if (!gw) throw new Error(target + '/dist 里没有 gateway-cli-*.js');
      const src = fs.readFileSync(gw, 'utf8');
      if (checkOnly) {
        const errs = verify(src);
        if (errs.length) {
          console.error('✗ SSE 保活补丁校验失败：' + gw);
          errs.forEach((x) => console.error('  - ' + x));
          process.exit(1);
        }
        console.log('✓ SSE 保活补丁已就位并通过全部校验：' + path.basename(gw));
        return;
      }
      const out = applyPatch(src);
      if (out === null) {
        console.log('= 已打过，跳过：' + path.basename(gw));
        return;
      }
      const errs = verify(out);
      if (errs.length) {
        console.error('✗ 打补丁后自检不通过，未写回：');
        errs.forEach((x) => console.error('  - ' + x));
        process.exit(1);
      }
      fs.writeFileSync(gw, out);
      console.log('✓ 已打补丁：' + gw);
    } else if (isZip(target)) {
      doZip(target, checkOnly);
    } else {
      throw new Error('既不是 zip 也不是目录：' + target);
    }
  } catch (e) {
    console.error('✗ ' + e.message);
    process.exit(1);
  }
}

if (require.main === module) main();
module.exports = { applyPatch, verify, parseCheck, readZip, writeZip, findGatewayJs };

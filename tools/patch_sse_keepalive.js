#!/usr/bin/env node
/**
 * patch_sse_keepalive.js —— 给内嵌 openclaw 运行时的 OpenAI 兼容流式接口加「保活 + 工具进度」
 *
 * 为什么要有这个补丁（2026-12-02，道友定的方向）：
 *   1004 版之前，长任务（工具跑几十秒到几分钟）期间 /v1/chat/completions 这条流
 *   一个字节都不发。手机侧连接被运营商/系统掐掉，界面只能干等，看起来就是「无响应」。
 *   做法不是把超时放宽，而是让这条流「会说话」：
 *     1) 每 10 秒一条 SSE 注释保活帧 `: keep-alive`（客户端规范里天然忽略，但能保住连接）
 *     2) 工具开始执行时，往同一条流里推一行 `（正在执行：xxx）`，用户全程看得到在干什么
 *
 * 用法：
 *   node tools/patch_sse_keepalive.js <runtime 目录>            # 打补丁（默认路径 assets/openclaw/runtime）
 *   node tools/patch_sse_keepalive.js <runtime 目录> --check    # 只校验是否已打好（CI 用，未打=失败）
 *
 * 幂等：已打过（含 MARK）直接跳过并报 PASS。
 * 判据不是「字符串被替换了」而是 acorn 能解析 + 关键行为断言全过（见 verify()）。
 */
const fs = require("fs");
const path = require("path");

const MARK = "OPENCLAW_SSE_KEEPALIVE_MS"; // 补丁指纹，出现即视为已打过
const FILE_HINT = /^gateway-cli-.*\.js$/;

function findGatewayCli(runtimeDir) {
  const dist = path.join(runtimeDir, "dist");
  if (!fs.existsSync(dist)) throw new Error("找不到 dist 目录：" + dist);
  const hits = fs.readdirSync(dist).filter((f) => FILE_HINT.test(f));
  if (hits.length !== 1) {
    throw new Error(
      "dist 下 gateway-cli-*.js 数量异常：" + hits.length + " 个（" + hits.join(",") + "）"
    );
  }
  return path.join(dist, hits[0]);
}

// ---- 补丁锚点（必须唯一，出现 0 或 >1 次都报错，绝不模糊替换） ----
const A_HEAD =
  "\tsetSseHeaders(res);\n\tlet wroteRole = false;\n\tlet sawAssistantDelta = false;\n" +
  "\tlet closed = false;\n\tconst unsubscribe = onAgentEvent((evt) => {\n" +
  "\t\tif (evt.runId !== runId) return;\n\t\tif (closed) return;\n" +
  '\t\tif (evt.stream === "assistant") {';
const A_END =
  '\t\t\tif (phase === "end" || phase === "error") {\n\t\t\t\tclosed = true;\n\t\t\t\tunsubscribe();';
const A_FINALLY =
  "\t\t} finally {\n\t\t\tif (!closed) {\n\t\t\t\tclosed = true;\n\t\t\t\tunsubscribe();\n\t\t\t\twriteDone(res);";
const A_ASSIST =
  '\t\tif (evt.stream === "assistant") {\n\t\t\tconst content = resolveAssistantStreamDeltaText';

const R_HEAD =
  "\tsetSseHeaders(res);\n\tlet wroteRole = false;\n\tlet sawAssistantDelta = false;\n\tlet closed = false;\n" +
  "\t// [寻道 2026-12-02] 长任务期间这条流原本零字节 → 连接被掐、界面干等。\n" +
  "\t// 现在做两件事：每 10 秒一条 SSE 注释保活帧；工具开始执行时推一行可读进度。\n" +
  '\t// OPENCLAW_SSE_KEEPALIVE_MS（默认 10000，0=关闭）  OPENCLAW_SSE_TOOL_PROGRESS=0（关闭进度行）\n' +
  "\tconst keepAliveRaw = Number(process.env.OPENCLAW_SSE_KEEPALIVE_MS ?? 10000);\n" +
  "\tconst keepAliveMs = Number.isFinite(keepAliveRaw) ? keepAliveRaw : 10000;\n" +
  '\tconst toolProgressEnabled = process.env.OPENCLAW_SSE_TOOL_PROGRESS !== "0";\n' +
  "\tlet keepAliveTimer = null;\n" +
  "\tconst stopKeepAlive = () => {\n" +
  "\t\tif (!keepAliveTimer) return;\n" +
  "\t\tclearInterval(keepAliveTimer);\n" +
  "\t\tkeepAliveTimer = null;\n" +
  "\t};\n" +
  "\tconst startKeepAlive = () => {\n" +
  "\t\tif (keepAliveTimer || !(keepAliveMs > 0)) return;\n" +
  "\t\tkeepAliveTimer = setInterval(() => {\n" +
  "\t\t\tif (closed) {\n" +
  "\t\t\t\tstopKeepAlive();\n" +
  "\t\t\t\treturn;\n" +
  "\t\t\t}\n" +
  "\t\t\ttry {\n" +
  '\t\t\t\tres.write(": keep-alive\\n\\n");\n' +
  "\t\t\t} catch (_) {}\n" +
  "\t\t}, keepAliveMs);\n" +
  "\t\tkeepAliveTimer.unref?.();\n" +
  "\t};\n" +
  "\tlet lastProgressText = \"\";\n" +
  "\tconst ensureRole = () => {\n" +
  "\t\tif (wroteRole) return;\n" +
  "\t\twroteRole = true;\n" +
  "\t\twriteAssistantRoleChunk(res, {\n" +
  "\t\t\trunId,\n" +
  "\t\t\tmodel\n" +
  "\t\t});\n" +
  "\t};\n" +
  "\tconst emitProgress = (text) => {\n" +
  "\t\tif (closed || !text || text === lastProgressText) return;\n" +
  "\t\tlastProgressText = text;\n" +
  "\t\tensureRole();\n" +
  "\t\tsawAssistantDelta = true;\n" +
  "\t\ttry {\n" +
  "\t\t\twriteAssistantContentChunk(res, {\n" +
  "\t\t\t\trunId,\n" +
  "\t\t\t\tmodel,\n" +
  "\t\t\t\tcontent: text,\n" +
  "\t\t\t\tfinishReason: null\n" +
  "\t\t\t});\n" +
  "\t\t} catch (_) {}\n" +
  "\t};\n" +
  "\tconst unsubscribe = onAgentEvent((evt) => {\n" +
  "\t\tif (evt.runId !== runId) return;\n" +
  "\t\tif (closed) return;\n" +
  "\t\tstartKeepAlive();\n" +
  '\t\tif (evt.stream === "tool") {\n' +
  "\t\t\tif (!toolProgressEnabled) return;\n" +
  "\t\t\t// 只报 start：update 太密（每个 partial 结果都来一次），会把界面刷爆\n" +
  '\t\t\tif (evt.data?.phase !== "start") return;\n' +
  '\t\t\tconst tn = typeof evt.data?.name === "string" ? evt.data.name : "";\n' +
  '\t\t\tif (!tn || tn === "webchat_deliver") return;\n' +
  '\t\t\temitProgress("（正在执行：" + tn + "）\\n");\n' +
  "\t\t\treturn;\n" +
  "\t\t}\n" +
  '\t\tif (evt.stream === "assistant") {';

const R_END =
  '\t\t\tif (phase === "end" || phase === "error") {\n\t\t\t\tclosed = true;\n\t\t\t\tunsubscribe();\n' +
  "\t\t\t\tstopKeepAlive();";

const R_FINALLY =
  "\t\t} finally {\n\t\t\tif (!closed) {\n\t\t\t\tclosed = true;\n\t\t\t\tunsubscribe();\n\t\t\t\twriteDone(res);";

const R_ASSIST =
  '\t\tif (evt.stream === "assistant") {\n\t\t\tconst content = resolveAssistantStreamDeltaText';

// assistant 分支里补：进度行先换行收尾 + 复用 ensureRole
const A_ROLE_BLOCK =
  "\t\t\tif (!wroteRole) {\n" +
  "\t\t\t\twroteRole = true;\n" +
  "\t\t\t\twriteAssistantRoleChunk(res, {\n" +
  "\t\t\t\t\trunId,\n" +
  "\t\t\t\t\tmodel\n" +
  "\t\t\t\t});\n" +
  "\t\t\t}\n" +
  "\t\t\tsawAssistantDelta = true;";

const R_ROLE_BLOCK =
  "\t\t\t// 真模型文字到了：进度行先换行收尾，不跟正文粘成一行\n" +
  '\t\t\tif (lastProgressText) {\n' +
  "\t\t\t\tlastProgressText = \"\";\n" +
  "\t\t\t\ttry {\n" +
  "\t\t\t\t\twriteAssistantContentChunk(res, {\n" +
  "\t\t\t\t\t\trunId,\n" +
  "\t\t\t\t\t\tmodel,\n" +
  '\t\t\t\t\t\tcontent: "\\n",\n' +
  "\t\t\t\t\t\tfinishReason: null\n" +
  "\t\t\t\t\t});\n" +
  "\t\t\t\t} catch (_) {}\n" +
  "\t\t\t}\n" +
  "\t\t\tensureRole();\n" +
  "\t\t\tsawAssistantDelta = true;";

function countOf(src, needle) {
  return src.split(needle).length - 1;
}

function mustOne(src, needle, name) {
  const c = countOf(src, needle);
  if (c !== 1) throw new Error("锚点「" + name + "」出现 " + c + " 次（必须 1 次），拒绝打补丁");
}

function applyPatch(runtimeDir) {
  const file = findGatewayCli(runtimeDir);
  let src = fs.readFileSync(file, "utf8");
  if (src.includes(MARK)) return { file, status: "already" };

  mustOne(src, A_HEAD, "SSE 分支头");
  mustOne(src, A_END, "结束分支");
  mustOne(src, A_FINALLY, "finally 分支");
  mustOne(src, A_ASSIST, "assistant 分支");
  mustOne(src, A_ROLE_BLOCK, "wroteRole 初始化块");

  src = src.replace(A_HEAD, R_HEAD);
  src = src.replace(A_ROLE_BLOCK, R_ROLE_BLOCK);
  src = src.replace(A_END, R_END);

  // finally 分支：必须在 `if (!closed) {` 内收尾。
  // 【踩过的坑】直接往 finally 整块后面追一行 stopKeepAlive()，会把换行跟到 `\t\t}` 之后，
  // 变成 `\t\tstopKeepAlive();`，属�� (async)() 体 → 语法炸在下一行。
  // 现在改为精确替换 finally 内部三行，并在 if 块后补上。
  const FIN_OLD =
    "\t\t\t\tunsubscribe();\n\t\t\t\twriteDone(res);\n\t\t\t\tres.end();\n\t\t\t}\n\t\t}\n\t})();";
  const FIN_NEW =
    "\t\t\t\tunsubscribe();\n\t\t\t\twriteDone(res);\n\t\t\t\tres.end();\n\t\t\t}\n\t\t}\n\t\tstopKeepAlive();\n\t})();";
  mustOne(src, FIN_OLD, "finally 块收尾");
  src = src.replace(FIN_OLD, FIN_NEW);

  fs.writeFileSync(file, src);
  return { file, status: "patched" };
}

/** 校验：语法 + 行为断言。任何一条不过就 return false */
function verify(runtimeDir) {
  const file = findGatewayCli(runtimeDir);
  const src = fs.readFileSync(file, "utf8");
  const problems = [];

  // 1) 语法必须能解析。
  // 【CI 事实 2026-12-05 修正】内嵌 runtime 的 node_modules 里 **没有** acorn：
  // openclaw@2026.4.2 的 deps/devDeps 都不含它（已在 build.yml 注释里核实过）。
  // 上一版把 runtimeDir/node_modules/acorn 当第一候选，加上 openclaw@ 没有 acorn、
  // 手机本地路径在 CI 也不存在，于是 candidates 全落空 → 每次都在这一步判 FAIL，
  // 构建直接挂。这是「修好了源码、校验器却硬要找不存在的东西」的典型假红。
  // 正确做法：与 ununderscore/selfcheck 一致，用仓库自带的 tools/vendor_acorn.cjs（MIT，原样搬运）。
  let acorn = null;
  const acornCandidates = [
    path.join(__dirname, "vendor_acorn.cjs"),
    path.join(runtimeDir, "node_modules", "acorn"),
    "/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn",
  ];
  for (const c of acornCandidates) {
    if (!fs.existsSync(c)) continue;
    try {
      acorn = require(c);
      break;
    } catch (e) {}
  }
  if (!acorn) {
    problems.push(
      "找不到 acorn（试过：" + acornCandidates.join(" | ") + "）—— 不做语法校验就不算通过"
    );
  } else {
    try {
      acorn.parse(src, { ecmaVersion: "latest", sourceType: "module" });
    } catch (e) {
      const loc = e.loc ? "（第 " + e.loc.line + " 行第 " + e.loc.column + " 列）" : "";
      problems.push("语法解析失败" + loc + "：" + e.message);
    }
  }

  const checks = [
    ["保活帧写入", /res\.write\(": keep-alive\\n\\n"\)/],
    ["保活定时器", /keepAliveTimer = setInterval\(/],
    ["保活间隔可配", /OPENCLAW_SSE_KEEPALIVE_MS/],
    ["工具进度可关", /OPENCLAW_SSE_TOOL_PROGRESS/],
    ["tool start 才报", /phase !== "start"/],
    ["进度行文案", /（正在执行：/],
    ["正文前换行收尾", /content: "\\n"/],
    ["结束清理定时器", /stopKeepAlive\(\);/],
  ];
  for (const [name, re] of checks) if (!re.test(src)) problems.push("缺：" + name);

  // 反向断言：原有非流式兜底不能被破坏
  if (!/resolveAgentResponseText\(/.test(src)) problems.push("原有结果兜底逻辑不见了");

  return { ok: problems.length === 0, problems, file };
}

function main() {
  const args = process.argv.slice(2);
  const checkOnly = args.includes("--check");
  const dirArg = args.filter((a) => !a.startsWith("--"))[0];
  const runtimeDir = path.resolve(
    dirArg || path.join(__dirname, "..", "app", "app", "src", "main", "assets", "openclaw", "runtime")
  );

  if (checkOnly) {
    const r = verify(runtimeDir);
    if (!r.ok) {
      console.log("✗ SSE 保活补丁校验失败：" + r.file);
      r.problems.forEach((p) => console.log("  - " + p));
      process.exit(1);
    }
    console.log("✓ SSE 保活补丁已就位并通过全部校验：" + path.basename(r.file));
    return;
  }

  const res = applyPatch(runtimeDir);
  console.log((res.status === "already" ? "= 已打过，跳过" : "✓ 已打补丁") + "：" + res.file);
  const v = verify(runtimeDir);
  if (!v.ok) {
    console.log("✗ 打完后校验失败：");
    v.problems.forEach((p) => console.log("  - " + p));
    process.exit(1);
  }
  console.log("✓ 校验通过（语法 + " + "8 项行为断言）");
}

if (require.main === module) main();
module.exports = { applyPatch, verify, findGatewayCli };

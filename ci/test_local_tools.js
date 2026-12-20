// ci/test_local_tools.js —— 本地模型工具能力必须对齐 API 模型
//
// 2026-12-21 道友要求：内置模型能联网、搜索、调工具、能读能写，达到和 API 模型一样能力效果。
// 守三件事：
//   1) localSpec() 的工具集覆盖 spec()（不能只放 search_web/current_time）
//   2) 本地循环用 MAX_ROUNDS、不再白名单过滤工具、工具结果长度与 API 一致(8000)
//   3) 解析器认 Qwen 原生 <tool_call> JSON + XML function 变体，展示前剥掉所有标签
const fs = require('fs');
const path = require('path');

let pass = 0, fail = 0;
function ok(name, cond, d) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (d ? '  → ' + d : '')); }
}
const BASE = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
function stripComments(s) {
  return s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
}
const http = stripComments(fs.readFileSync(path.join(BASE, 'Http.kt'), 'utf8'));
const nb = stripComments(fs.readFileSync(path.join(BASE, 'NativeBridge.kt'), 'utf8'));
const know = stripComments(fs.readFileSync(path.join(BASE, 'Knowledge.kt'), 'utf8'));

function toolNames(fnName) {
  const at = http.indexOf('fun ' + fnName + '()');
  if (at < 0) return [];
  const end = http.indexOf('\n    }', at);
  const seg = http.slice(at, end < 0 ? at + 6000 : end);
  const names = [];
  const re = /\badd\("([\w]+)"/g;
  let m;
  while ((m = re.exec(seg))) names.push(m[1]);
  return names;
}

// ---- 1) 工具集覆盖 API ----
const apiTools = toolNames('spec');
const localTools = toolNames('localSpec');
ok('读到 API 工具清单', apiTools.length >= 10, 'api=' + apiTools.length);
ok('读到本地工具清单', localTools.length >= 10, 'local=' + localTools.length);
const missing = apiTools.filter(t => !localTools.includes(t));
ok('本地工具集覆盖 API 全部工具', missing.length === 0, '缺: ' + missing.join(','));
for (const need of ['search_web', 'recall_memory', 'current_time', 'file_list', 'file_read', 'file_write', 'file_patch', 'code_check', 'device_info', 'remember_fact', 'search_docs', 'record_lesson', 'file_delete', 'run_shell', 'skill_list', 'skill_read', 'skill_write', 'skill_delete', 'learn_knowledge', 'recall_knowledge']) {
  ok('本地有工具 ' + need, localTools.includes(need));
}

// ---- 2) 本地循环与 API 对齐 ----
ok('本地循环使用 ToolLoop.MAX_ROUNDS', /while \(round < ToolLoop\.MAX_ROUNDS\)/.test(nb));
ok('本地循环不再只放行 search_web/current_time', !/name != "search_web" && name != "current_time"/.test(nb));
ok('本地工具结果上限与 API 一致（8000）', /outStr\.take\(8000\)/.test(nb));
ok('本地展示前仍会清洗（presentLocal）', /fun presentLocal\(t: String\): String/.test(nb));
ok('本地系统提示说明能读写项目文件', /读写项目文件/.test(know));
ok('本地系统提示注入记忆（memoryContext）', /memoryContext\(ctx,\s*query/.test(know));
ok('本地系统提示注入技能清单（skillsSummary）', /skillsSummary\(ctx/.test(know));
ok('调用 localSysPrompt 时传入本轮问题作为记忆检索词', /localSysPrompt\(context,\s*localTools,\s*lastUserText\)/.test(nb));
ok('技能库支持创建/读取/列表/删除', /fun skillWrite|fun skillRead|fun skillList|fun skillDelete/.test(know));
ok('学习：知识库写入/检索', /fun learnKnowledge/.test(know) && /fun recallKnowledge/.test(know));
ok('学习：memoryContext 会注入 LEARNED.md', /LEARNED\.md/.test(know) && /recallKnowledge\(ctx, q/.test(know));
ok('进化：用户纠正自动记教训', /fun isCorrection/.test(know) && /fun recordCorrection/.test(know) && /Knowledge\.isCorrection\(text\)/.test(nb));
ok('提示词要求模型主动学习/沉淀技能', /learn_knowledge/.test(know) && /skill_write/.test(know));
ok('本地系统提示说明文件路径相对项目目录', /相对项目目录/.test(http));
ok('工具名白名单拦截：正文 JSON 不会误当工具调用', /LOCAL_TOOL_NAMES/.test(http) && /name !in LOCAL_TOOL_NAMES/.test(http));
ok('同样调用连着重复就不再空转', /sig == lastSig/.test(nb));
ok('本地推理期间每秒刷心跳（不被看门狗误杀）', /now - lastKick > 1000L/.test(nb) && /h\.progress\(\)/.test(nb));
ok('收尾把「推理中…」步骤标完成', /finishStepContaining\("推理中"\)/.test(nb));
ok('本地历史预算单独收紧（limit=16）', /openaiHistoryMulti\(sessionId, userText, imgPaths, imgMime, appendUser = false, limit = 16\)/.test(nb));

// ---- 3) 解析器：工具名覆盖 + 格式覆盖 ----
const atP = http.indexOf('fun parseLocalCalls');
const parseSeg = atP >= 0 ? http.slice(atP, atP + 9000) : '';
function grabRegex(name) {
  if (!parseSeg) return null;
  const re = new RegExp('val\\s+' + name + '\\s*=\\s*Regex\\("((?:[^"\\\\]|\\\\.)*)"\\)');
  const m = parseSeg.match(re);
  if (!m) return null;
  return new RegExp(m[1].replace(/\\\\/g, '\\'));
}

const fnRe = grabRegex('fnRe');
const openRe = grabRegex('openRe');
const tcRe = grabRegex('tcRe');
ok('提取 fnRe', !!fnRe);
ok('提取 openRe', !!openRe);
ok('提取 tcRe（<tool_call> JSON）', !!tcRe);

if (fnRe) {
  const m = fnRe.exec('<function name="file_write"><param name="path">a.md</param><param name="content">hi</param></function>');
  ok('fnRe 解析 file_write', !!m && m[1] === 'file_write', m ? m[1] : 'no');
}
if (openRe) {
  const m = openRe.exec('<function file_read><param name="path">a.md</param>');
  ok('openRe 解析未闭合 file_read', !!m && m[3] === 'file_read', m ? JSON.stringify(m.slice(1, 4)) : 'no');
}
if (tcRe) {
  const m = tcRe.exec('<tool_call>{"name":"search_web","arguments":{"q":"成都天气"}}</tool_call>');
  ok('tcRe 捕获 <tool_call> JSON', !!m && /search_web/.test(m[1]), m ? m[1] : 'no');
  if (m) {
    const o = JSON.parse(m[1]);
    ok('tool_call JSON 能解析出工具名和参数', o.name === 'search_web' && o.arguments.q === '成都天气');
  }
}
// 裸 JSON 兜底：用括号配对解析（arguments 可嵌套），源码里必须保留该分支
ok('裸 JSON 兜底按括号配对，能处理嵌套 arguments', parseSeg.includes("text.indexOf('{', i)") && parseSeg.includes('var depth = 0') && parseSeg.includes('o.opt("arguments")'));

// Qwen3.5 原生格式：<function=..><parameter=..>值</parameter></function>
{
  const m = fnRe ? fnRe.exec('<function=search_web>\n<parameter=q>\n成都\n</parameter>\n</function>') : null;
  ok('fnRe 解析 Qwen3.5 <function=name>', !!m && m[2] === 'search_web', m ? JSON.stringify(m.slice(1, 4)) : 'no');
  const pAt = http.indexOf('val pRe = Regex(');
  const pm = pAt >= 0 ? http.slice(pAt).match(/Regex\("((?:[^"\\]|\\.)*)"\)/) : null;
  const pRe = pm ? new RegExp(pm[1].replace(/\\\\/g, '\\')) : null;
  ok('提取 parseParams 正则 pRe', !!pRe);
  if (pRe) {
    const a = pRe.exec('<parameter=q>\n成都天气\n</parameter>');
    const b = pRe.exec('<param name="path">a.md</param>');
    ok('pRe 解析 <parameter=q>', !!a && a[1] === 'q' && a[2].trim() === '成都天气', a ? JSON.stringify(a.slice(1, 3)) : 'no');
    ok('pRe 解析 <param name="path">', !!b && b[1] === 'path' && b[2] === 'a.md', b ? JSON.stringify(b.slice(1, 3)) : 'no');
  }
}

// 展示文本剥离：<tool_call> 和 <function> 都不能漏
const stripAt = http.indexOf('fun stripLocalToolTags');
const stripSeg = stripAt >= 0 ? http.slice(stripAt, stripAt + 800) : '';
ok('stripLocalToolTags 剥 <tool_call>', stripSeg.includes('<tool_call>') && stripSeg.includes('</tool_call>'));
ok('stripLocalToolTags 剥 <function>', /<function/.test(stripSeg));

console.log('\n' + (fail ? 'FAIL' : 'OK') + ' local_tools: pass=' + pass + ' fail=' + fail);
process.exit(fail ? 1 : 0);

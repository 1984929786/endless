// ci/test_history_budget.js —— 会话历史预算截断不能把历史砍成 1 条
//
// 2026-12-21 实机（s66c）：每轮 Diag 都显示 `hist=1 末条=user:在不`，
// 模型永远只看到第一句，后面无论问什么都答第一句。
//
// 根因：Android org.json 的 JSONArray.put(int, Object) 是「设置第 index 位」，
// 不是「插入」。旧代码 `trimmed.put(0, o)` 每步都覆盖 index 0，
// 循环结束只剩 out[0]（最早那一句）→ 历史永远 1 条。
// 修复：用 ArrayList.add(0, o) 做真正的头部插入，再拷回 JSONArray。
const fs = require('fs');
const path = require('path');

let pass = 0, fail = 0;
function ok(name, cond, d) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (d ? '  → ' + d : '')); }
}

const SRC = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'SessionParser.kt');
function stripComments(s) {
  return s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
}
const src = stripComments(fs.readFileSync(SRC, 'utf8'));

// ---- 1. 模拟 Android JSONArray.put(index, value) 的「设置」语义 ----
function setPut(arr, index, value) {
  if (index < arr.length) arr[index] = value;
  else { while (arr.length < index) arr.push(null); arr.push(value); }
}

// 旧算法（红）：put(0) 覆盖 → 永远只剩最早一条
function oldTrim(out) {
  const trimmed = [];
  let used = 0, budget = 24000;
  for (let i = out.length - 1; i >= 0; i--) {
    const len = out[i].length;
    if (used + len > budget && trimmed.length > 0) break;
    used += len;
    setPut(trimmed, 0, out[i]);
  }
  return trimmed;
}
// 新算法（绿）：add(0) 插入
function newTrim(out, budget) {
  const kept = [];
  let used = 0;
  budget = budget || 24000;
  for (let i = out.length - 1; i >= 0; i--) {
    const len = out[i].length;
    if (used + len > budget && kept.length > 0) break;
    used += len;
    kept.unshift(out[i]);
  }
  return kept;
}

// ---- 1b. 端到端复现：真实 append 结构 → chainOf → toJson 预算 -  ----
{
  const header = { type: 'session', version: 3, id: 'main', timestamp: 't', cwd: '/x' };
  const objs = [header];
  let lastId = 'main';
  const texts = [['user', '在不'], ['assistant', '我在'], ['user', '你有什么能力'], ['assistant', '我能聊天']];
  texts.forEach(([role, text], i) => {
    const id = 'id-' + i;
    objs.push({ type: 'message', id, parentId: lastId, timestamp: 't',
      message: { role, content: [{ type: 'text', text }] } });
    lastId = id;
  });
  // chainOf 等效：从末条按 parentId 回溯；分支则退为物理顺序
  const byId = {}; objs.forEach(o => { if (o.id) byId[o.id] = o; });
  let cur = [...objs].reverse().find(o => o.id); const chain = []; const seen = new Set();
  while (cur && cur.id && !seen.has(cur.id)) { seen.add(cur.id); chain.push(cur); cur = cur.parentId ? byId[cur.parentId] : null; }
  chain.reverse();
  const msgCount = objs.filter(o => o.type === 'message').length;
  const inChain = chain.filter(o => o.type === 'message').length;
  const walked = (msgCount > 0 && inChain < msgCount) ? objs : chain;
  const flat = walked.filter(o => o.type === 'message').map(o => o.message.content[0].text);
  const old = oldTrim(flat);
  const neo = newTrim(flat);
  ok('端到端：旧截断只返回第一句「在不」', old.length === 1 && old[0] === '在不', JSON.stringify(old));
  ok('端到端：新截断返回全部 4 条', neo.length === 4 && neo[0] === '在不' && neo[3] === '我能聊天', JSON.stringify(neo));
}

const sample = ['在不', '……助手回复……', '你有什么能力', '……回答……'];
ok('旧算法确实只剩 1 条（复现 hist=1）', oldTrim(sample).length === 1 && oldTrim(sample)[0] === '在不', JSON.stringify(oldTrim(sample)));
ok('新算法保留全部 4 条且顺序不变', JSON.stringify(newTrim(sample)) === JSON.stringify(sample), JSON.stringify(newTrim(sample)));

// 预算仍生效：预算=6 时保留尾部，直到装不下（至少 1 条）
{
  const small = newTrim(['一二三', '四五六', '七八九'], 6);
  ok('预算截断保留尾部而不是头部', small.length === 2 && small[0] === '四五六' && small[1] === '七八九', JSON.stringify(small));
}

// ---- 2. 源码守卫：不能再出现 put(0) 当插入用 ----
ok('SessionParser 没有 trimmed.put(0, o)', !/trimmed\.put\(0,\s*o\)/.test(src));
ok('SessionParser 使用 ArrayList.add(0, o) 头部插入', /kept\.add\(0,\s*o\)/.test(src));
ok('SessionParser 把 kept 按顺序装回 JSONArray', /for\s*\(o in kept\)\s*trimmed\.put\(o\)/.test(src));
ok('整个 Kotlin 源码不再有 .put(0, ...) 当插入用', !/\.put\(0,\s*[A-Za-z_]/.test(
  fs.readdirSync(path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing'))
    .filter(f => f.endsWith('.kt'))
    .map(f => stripComments(fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', f), 'utf8')))
    .join('\n')));

// ---- 3. 工具调用解析：Qwen3.5 实际输出的 <function search_web> 要能认 ----
const http = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'Http.kt'), 'utf8');
function kotlinRegex(source, fnName) {
  const at = source.indexOf('fun ' + fnName);
  if (at < 0) return null;
  const seg = source.slice(at, at + 400);
  const m = seg.match(/Regex\("((?:[^"\\]|\\.)*)"\)/);
  if (!m) return null;
  // Kotlin 字符串字面量里的 \\s → 正则里的 \s
  return new RegExp(m[1].replace(/\\\\/g, '\\'));
}
const fnRe = kotlinRegex(http, 'parseLocalCalls');
ok('能提取 parseLocalCalls 的正则', !!fnRe);
if (fnRe) {
  const cases = [
    ['<function name="search_web"><param name="q">天气</param></function>', 'search_web'],
    ['<function=current_time></function>', 'current_time'],
    ['<function search_web><param name="q">天气</param></function>', 'search_web'],
  ];
  for (const [text, want] of cases) {
    const m = fnRe.exec(text);
    const got = m ? (m[1] || m[2] || m[3] || '').trim() : '';
    ok('解析工具调用: ' + text.slice(0, 40), got === want, 'got=' + JSON.stringify(got));
  }
  ok('普通文本不会被误判成工具调用', !fnRe.test('今天天气不错'));
  // 未闭合的调用：复用 parseLocalCalls 里的 openRe
  const openAt = http.indexOf('val openRe = Regex(');
  const om = openAt >= 0 ? http.slice(openAt).match(/Regex\("((?:[^"\\]|\\.)*)"\)/) : null;
  const openRe = om ? new RegExp(om[1].replace(/\\\\/g, '\\')) : null;
  ok('能提取未闭合调用正则', !!openRe);
  if (openRe) {
    const m2 = openRe.exec('<function search_web><param name="q">2026-12-21</param>');
    ok('未闭合的 <function search_web> 能解析出名字', !!m2 && (m2[1] || m2[2] || m2[3]) === 'search_web', m2 ? JSON.stringify(m2.slice(1, 4)) : 'no match');
  }
}

const stripRe = kotlinRegex(http, 'stripLocalToolTags');
ok('能提取 stripLocalToolTags 的正则', !!stripRe);
if (stripRe) {
  const s = '答案在这里<function search_web><param name="q">x</param></function>尾巴';
  ok('工具标签能从展示文本剥掉', s.replace(stripRe, '') === '答案在这里尾巴', s.replace(stripRe, ''));
}

// ---- 4. 思考段清洗：两种标签都要处理 ----
const cleanAt = http.indexOf('fun cleanText()');
const cleanSeg = cleanAt >= 0 ? http.slice(cleanAt, cleanAt + 900) : '';
ok('cleanText 处理只有 </think> 的情况', /lastIndexOf\("<\/think>"\)/.test(cleanSeg) && /substring\(close \+ 8\)/.test(cleanSeg));
ok('cleanText 处理只有 <think> 未闭合的情况', /lastIndexOf\("<think>"\)/.test(cleanSeg) && /substring\(0,\s*open\)/.test(cleanSeg));

// ---- 5. agentLocal 展示前必须经过清洗 ----
const nb = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'NativeBridge.kt'), 'utf8');
ok('agentLocal 有 presentLocal 清洗函数', /fun presentLocal\(t: String\): String/.test(nb));
ok('agentLocal 最终文本走 presentLocal（不再直接 finalText = raw）', !/finalText = raw\b/.test(nb));

console.log('\n' + (fail ? 'FAIL' : 'OK') + ' history_budget: pass=' + pass + ' fail=' + fail);
process.exit(fail ? 1 : 0);

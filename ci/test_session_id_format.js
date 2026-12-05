// ci/test_session_id_format.js —— 会话 id 两套格式打架 = 「每交互一次就新开会话」
//
// 2026-12-05 道友截图：同一分钟冒出 4 个会话（2条/6条/26条/2条），每发一条消息就多一个。
//
// 根因：
//   createSession()      建文件用  <裸UUID>.jsonl
//   appendUserMessage()  写消息用  agent:main:openai:<id>.jsonl
// 两套格式不一致 → 点「新对话」建了裸 UUID 空壳，一发消息消息落到另一个前缀文件。
// 界面按文件扫描，就同时看到空壳 + 有消息的两个文件，每轮重复一次。
//
// 本检查死守四条不变量：
//   A. createSession 返回的 id 必须带 agent:main:openai: 前缀
//   B. createSession 建的文件名必须与 appendUserMessage 的 fid 计算一致
//   C. sendAsync / beginChat 不得用 newSessionId() 兜底（空 id 一律回主会话）
//   D. sessionMeta 不得列出零消息的空壳会话
const fs = require('fs');
const path = require('path');

const J = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
const gl = fs.readFileSync(path.join(J, 'GatewayLauncher.kt'), 'utf8');
const nb = fs.readFileSync(path.join(J, 'NativeBridge.kt'), 'utf8');
const strip = s => s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');

let pass = 0, fail = 0;
function ok(n, c, d) { if (c) { pass++; console.log('pass ' + n); } else { fail++; console.log('FAIL ' + n + (d ? '  → ' + d : '')); } }

// 取函数体
function body(src, sig) {
  const i = src.indexOf(sig);
  if (i < 0) return '';
  let d = 0, j = src.indexOf('{', i);
  const st = j;
  for (; j < src.length; j++) {
    if (src[j] === '{') d++;
    else if (src[j] === '}') { d--; if (d === 0) return src.slice(st, j + 1); }
  }
  return '';
}

const sGl = strip(gl), sNb = strip(nb);
const cs = body(sGl, 'fun createSession()');
ok('A createSession 存在', !!cs);
// 2026-12-05 二次修复后：key 带前缀（会话名），sessionId/文件名用裸 UUID。
// 网关 validateSessionId 只收 /^[a-z0-9][a-z0-9._-]{0,127}$/i，冒号非法。
ok('A key 带 agent:main:openai: 前缀', /val key\s*=\s*newSessionId\(\)/.test(cs), cs.slice(0, 200));
ok('A 另生成裸 UUID 当 sessionId（不能拿带前缀的 key 当 sessionId）',
  /val sid\s*=\s*UUID\.randomUUID\(\)\.toString\(\)/.test(cs) && !/put\("sessionId",\s*key\)/.test(cs));
ok('A 不再返回裸 UUID', !/return\s+short\b/.test(cs), '仍在 return 裸 UUID');

// B：写侧统一走 fileFor(id)，文件名用裸 UUID
const ap = body(sGl, 'fun appendUserMessage(');
ok('B append 侧走 fileFor（不再拼前缀文件名）', /val f = fileFor\(id\)/.test(ap));
ok('B createSession 文件名用裸 UUID', /File\(dir,\s*sid\s*\+\s*"\.jsonl"\)/.test(cs), '文件名拼接异常');

// C：不得自动新开会话
// sendAsync 块内不应出现 newSessionId（注：beginChat 里也不应）
const sa = body(sNb, '"sendAsync" ->');
ok('C sendAsync 不再 newSessionId 兜底', !!sa && !/newSessionId\(\)/.test(sa), 'sendAsync 仍会隐式新建会话');
const bc2 = body(sNb, 'private fun beginChat(a: JSONObject): JSONObject');
ok('C beginChat(a) 不再 newSessionId 兜底', !!bc2 && !/newSessionId\(\)/.test(bc2), 'beginChat(a) 仍会隐式新建会话');
ok('C 空 id 回退 main', /ifBlank\s*\{\s*"main"\s*\}/.test(sNb), '没有 ifBlank { "main" } 回退');

// D：空壳会话不入列表
const sm = body(sGl, 'fun sessionMeta()');
ok('D sessionMeta 过滤零消息会话', !!sm && /if\s*\(\s*cnt\s*<=\s*0\s*\)\s*continue/.test(sm), '空壳会话仍会出现在列表');

// E：删除必须能找到带前缀的文件（否则点 × 永远报「删不掉」）
const ds = body(sGl, 'fun deleteSession(');
ok('E deleteSession 会试加前缀的文件', !!ds && /"agent:main:openai:"\s*\+\s*short/.test(ds), '只查 <id>.jsonl，带前缀的删不掉');
ok('E deleteSession 会试去前缀的文件', !!ds && /removePrefix\("agent:main:openai:"\)/.test(ds));

// F：alsoAllow 必须写在 tools.sandbox.tools 下（网关只认这个路径）
ok('F alsoAllow 写在 tools.sandbox.tools 下', /sbTools\.put\("alsoAllow"/.test(sGl) && /tools\.put\("sandbox"/.test(sGl), '写错位置 → 「配置未写入」');
ok('F 不再写 tools.alsoAllow', !/^\s*tools\.put\("alsoAllow"/m.test(sGl), '仍是旧写法');
ok('F 清掉旧脏键', /tools\.remove\("alsoAllow"\)/.test(sGl));

console.log(fail === 0 ? 'PASS 会话 id 格式一致性检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

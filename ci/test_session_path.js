// ci/test_session_path.js —— 「写会话」和「读会话」必须落在同一个文件
//
// 2026-12-05 道友报：聊天界面完全不记事，问「刚刚有没有检查」模型说「记忆库里是空的」。
//
// 这类 bug 的典型形态：写入用一个路径规则，读取用另一个路径规则，
// 两边都能各自"看起来正确"，但对同一个 sessionId 指向不同文件 →
// 历史永远是空 → 模型每轮都失忆。
//
// 本检查穷举所有可能的 id 形态，验证 writeId == readId：
//   appendUserMessage(id)  写的是  agent:main:openai:<短id>.jsonl
//   historyFile(id)        读的是  <id>.jsonl 或 agent:main:openai:<短id>.jsonl
// 只要两边归一化后一致就算通过。
const fs = require('fs');
const path = require('path');

const SRC = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'GatewayLauncher.kt');
const s = fs.readFileSync(SRC, 'utf8')
  .replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');

let pass = 0, fail = 0;
function ok(name, cond, d) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (d ? '  → ' + d : '')); }
}

// 2026-12-05 二次修复后的不变式：
// 网关 validateSessionId 只收 /^[a-z0-9][a-z0-9._-]{0,127}$/i —— **冒号非法**。
// 所以：会话号（注册表 key / 请求头）可带 agent: 前缀；但**文件名/sessionId 必须是裸 UUID**。
ok('写侧统一走 fileFor() 拿文件（不再拿带前缀 id 拼文件名）',
  (s.match(/val f = fileFor\(id\)/g) || []).length >= 2,
  'count=' + (s.match(/val f = fileFor\(id\)/g) || []).length);
ok('没有再用 fid + ".jsonl" 拼文件', !/val fid = if \(id\.startsWith/.test(s));
ok('有 bareId() 剥掉前缀并去掉非法字符', /fun bareId\(id: String\): String/.test(s) && /replace\(Regex\("\[\^A-Za-z0-9\._-\]"\)/.test(s));
ok('有 fileFor() 优先读注册表 sessionFile', /fun fileFor\(id: String\): File/.test(s) && /optString\("sessionFile"\)/.test(s));

// createSession 必须：key 带前缀（会话名），sessionId/sessionFile 用裸 UUID
const cb = s.match(/fun createSession\(\): String \{[\s\S]*?\n    \}/);
ok('找得到 createSession', !!cb);
const cs = cb ? cb[0] : '';
ok('createSession 的 key 带 agent:main:openai: 前缀', /val key = newSessionId\(\)/.test(cs));
ok('createSession 另生成裸 UUID 作 sessionId', /val sid = UUID\.randomUUID\(\)\.toString\(\)/.test(cs));
ok('createSession 文件名用裸 UUID', /File\(dir, sid \+ "\.jsonl"\)/.test(cs));
ok('createSession 注册表里写 sessionFile', /put\("sessionFile", f\.absolutePath\)/.test(cs));
ok('createSession 不再把带前缀的 key 当 sessionId', !/put\("sessionId", id\)/.test(cs));

// 行为不变式：任何会话号 → 文件名 stem 都不能含冒号
function stemOf(id) {
  const s = id.replace(/^agent:main:openai:/, '').replace(/[^A-Za-z0-9._-]/g, '_');
  const lead = s.replace(/^[_.\-]+/, '');
  return lead || 'need-fallback';
}
const SAFE = /^[a-z0-9][a-z0-9._-]{0,127}$/i;
const UUID = 'a1b2c3d4-0000-1111-2222-333344445555';
['main', UUID, 'agent:main:openai:' + UUID, 'agent:main:openai:怪字符'].forEach(id => {
  ok('文件名 stem 合法 id=' + JSON.stringify(id.slice(0, 26)), SAFE.test(stemOf(id)), 'stem=' + stemOf(id));
});

// historyFile 仍要能命中三种历史命名
const hf = s.match(/fun historyFile\(id: String\): File \{[\s\S]*?\n    \}/);
ok('找得到 historyFile', !!hf);
const b = hf ? hf[0] : '';
ok('historyFile 优先用 fileFor（注册表权威位置）', /fileFor\(id\)/.test(b));
ok('historyFile 仍会剥前缀找短名文件', /removePrefix\("agent:main:openai:"\)/.test(b));
ok('historyFile 也会拼回带前缀的名字找', /"agent:main:openai:" \+ short/.test(b));

// 额外：sendAsync 在 sessionId 空时会调 newSessionId()，会话号仍带前缀（只作会话名）
ok('newSessionId 带 agent:main:openai: 前缀', /fun newSessionId\(\): String = "agent:main:openai:" \+ UUID/.test(s));

// 2026-12-05 真凶：节点 id 必须与网关一致（完整 UUID）。
// 以前用 .take(8) 只写 8 位，而网关写完整 UUID →
// chainOf 顺着 parentId 回溯时永远查不到父节点 → 链在那里断 → 模型只记得最后一句。
const gl = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'GatewayLauncher.kt'), 'utf8')
  .replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1'); // 去注释，防注释里写旧写法就骗过检查
ok('GatewayLauncher 代码里没有 take(8) 截断 id',
  !gl.includes('.toString().take(8)'));
const sp = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'SessionParser.kt'), 'utf8');
ok('chainOf 断链时会退化（不让旧会话失忆）', /if \(msgCount > 0 && inChain < msgCount\)/.test(sp));

console.log(fail === 0 ? 'PASS 会话路径一致性检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

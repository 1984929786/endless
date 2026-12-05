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

// 抽出写入侧的归一化表达式
const writeFid = /val fid = if \(id\.startsWith\("agent:main:openai:"\)\) id else "agent:main:openai:" \+ id/;
ok('appendUserMessage 有归一化（带前缀就不重复加）', writeFid.test(s));
ok('appendAssistantMessage 用同一规则', (s.match(/val fid = if \(id\.startsWith\("agent:main:openai:"\)\) id else/g) || []).length >= 2,
  'count=' + (s.match(/val fid = if \(id\.startsWith\("agent:main:openai:"\)\) id else/g) || []).length);

// historyFile 必须能命中带前缀的文件
const hf = s.match(/fun historyFile\(id: String\): File \{[\s\S]*?\n    \}/);
ok('找得到 historyFile', !!hf);
const b = hf ? hf[0] : '';
ok('historyFile 会剥掉 agent:main:openai: 前缀找短名文件', /removePrefix\("agent:main:openai:"\)/.test(b));
ok('historyFile 也会拼回带前缀的名字找', /"agent:main:openai:" \+ short/.test(b));

// 关键不变式：对四种 id 形态，写侧 fid 与读侧最终文件名必须一致
function writeName(id) { return (id.startsWith('agent:main:openai:') ? id : 'agent:main:openai:' + id) + '.jsonl'; }
const UUID = 'a1b2c3d4-0000-1111-2222-333344445555';
function readCandidates(id) {
  const short = id.replace(/^agent:main:openai:/, '');
  return [id + '.jsonl', short + '.jsonl', 'agent:main:openai:' + short + '.jsonl'];
}
['main', UUID, 'agent:main:openai:' + UUID, 's' + UUID].forEach(id => {
  const w = writeName(id);
  const r = readCandidates(id);
  ok('id=' + JSON.stringify(id.slice(0, 28)) + ' 写入与读取能对上', r.includes(w), 'write=' + w + ' read=' + JSON.stringify(r));
});

// 额外：sendAsync 在 sessionId 空时会调 newSessionId()，必须带前缀，否则写读虽然仍一致但会与网关命名不符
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

// ci/test_stream_close.js —— 「流句柄必须收尾」守卫
//
// 2026-12-05 道友实测的三个现象，其实同一个病：
//   ① 回复已经完整了，却白等 60 秒才报「超时，网关/模型卡了」
//   ② 输出极慢，一秒才几个字
//   ③ 体验上像卡住
//
// 根因：NativeBridge 的工具循环里
//     if (calls.isEmpty()) return        // ← 正常收尾，但没调 h.markDone()
//   StreamHandle.done 永远是 false →
//     · 看门狗计时器不取消，60 秒后触发 fail("超时…")
//     · 前端以为还在跑，持续轮询 + 打字机限速 → 逐字蹦
//
// 这个检查守两条不变量：
//   A. 任何 `h.stream*` 请求后的提前 return，必须先 markDone（或 fail）
//   B. StreamHandle 的看门狗只在 done 后才不触发 —— 即 markDone 必须真的取消计时器
const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
const nb = fs.readFileSync(path.join(ROOT, 'NativeBridge.kt'), 'utf8');
const http = fs.readFileSync(path.join(ROOT, 'Http.kt'), 'utf8');

function strip(s) {
  return s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
}
const nbCode = strip(nb), httpCode = strip(http);

let pass = 0, fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (detail ? '  → ' + detail : '')); }
}

// ---- A. 工具循环里的提前退场必须收尾 ----
// 找所有 "calls.isEmpty()" 分支
const emptyBranches = [...nbCode.matchAll(/if\s*\(\s*calls\.isEmpty\(\)\s*\)\s*\{([^}]*)\}/g)].map(m => m[1]);
ok('找到了 calls.isEmpty() 分支（至少 2 处：direct + gateway）', emptyBranches.length >= 2, 'count=' + emptyBranches.length);
const badBranches = emptyBranches.filter(b => !/h\.(markDone|fail)\(/.test(b));
ok('每个 calls.isEmpty() 分支都调了 markDone/fail（不再裸 return）',
  badBranches.length === 0, badBranches.length + ' 处裸 return');

// 工具轮次用尽后也要收尾
const capIdx = nbCode.indexOf('工具调用达到上限');
if (capIdx >= 0) {
  const tail = nbCode.slice(capIdx, capIdx + 400);
  ok('「达到上限」之后有 markDone（不会挂着等 60 秒）', /h\.markDone\(\)/.test(tail));
}

// ---- B. 看门狗只在未收尾时触发 ----
ok('kick() 开头有 done/cancelled 短路', /fun kick[\s\S]{0,200}if\s*\(\s*done\s*\|\|\s*cancelled\s*\)\s*return/.test(httpCode));
// 2026-12-21 s65：看门狗从 Timer 改成共享 ScheduledExecutor（cancelWatchdog()）。
// 两条路径都算取消了看门狗。
ok('markDone() 真的取消了看门狗', /fun markDone\(\)\s*\{[\s\S]{0,200}(watchdog\?\.cancel\(\)|cancelWatchdog\(\))/.test(httpCode));

// ---- C. 打字机不能把流式拖慢 ----
const chat = strip(fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'ui', 'modules', 'chat.js'), 'utf8'));
ok('打字机有「落后很多就一帧追平」的快路径', /remain\s*>\s*200[\s\S]{0,80}step\s*=\s*remain/.test(chat));

console.log(fail === 0 ? 'PASS 流句柄收尾/打字机检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

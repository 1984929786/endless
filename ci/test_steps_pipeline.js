// ci/test_steps_pipeline.js —— 过程可见的**全链路**检查
//
// 2026-12-05 道友第 N 次说「执行任务时还是没有展示过程给我看」。
// 这一条不能再靠猜：数据必须从头到尾四个环节都在，缺一个就整条断掉，而界面只会静默空白。
//
// 四个环节（缺一不可）：
//   ① 产生：Http.kt / NativeBridge.kt 有 h.step / upsertStep 调用
//   ② 快照：StreamHandle.snapshot() 把 steps 装进 JSON
//   ③ 送出：NativeBridge 的 streamRead 返回 snapshot（不是自己拼一个漏字段的）
//   ④ 渲染：chat.js 读 r.steps 并 stepsHtml 画出来
//
// 另外守一条**回归**：
//   ⑤ chat.js 里不得把 m.steps 整个覆盖（曾是 splitSteps 覆盖原生步骤，导致过程消失）
const fs = require('fs');
const path = require('path');

const J = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
const U = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'ui', 'modules');

const http = fs.readFileSync(path.join(J, 'Http.kt'), 'utf8');
const nb = fs.readFileSync(path.join(J, 'NativeBridge.kt'), 'utf8');
const chat = fs.readFileSync(path.join(U, 'chat.js'), 'utf8');

let pass = 0, fail = 0;
function ok(name, cond, d) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (d ? '  → ' + d : '')); }
}

// ① 产生
ok('① StreamHandle 有 step() 方法', /fun step\(msg: String/.test(http));
ok('① StreamHandle 有 upsertStep()（刷新同阶段，不堆行）', /fun upsertStep\(/.test(http));
const stepCalls = (http.match(/h\.step\(/g) || []).length + (nb.match(/h\.step\(/g) || []).length;
ok('① 至少 3 处 h.step 调用（直连/网关/工具循环）', stepCalls >= 3, 'count=' + stepCalls);
ok('① 工具循环步骤带轮次与工具名', /第" \+ \(round \+ 1\) \+ "轮 · 调/.test(nb));
ok('① 工具参数被压成一行（shortArgs）', /ToolLoop\.shortArgs\(/.test(nb));

// ② 快照
ok('② snapshot() 里有 steps 字段', /\.put\("steps", JSONArray\(\)\.also/.test(http));

// ③ 送出
const sr = nb.match(/"streamRead" -> \{[\s\S]*?\n        \}/);
ok('③ streamRead 存在', !!sr);
ok('③ streamRead 返回 snapshot（不是自拼漏字段）', !!sr && /ok\(h\.snapshot\(\)\)/.test(sr[0]));

// ④ 渲染
ok('④ chat.js 有 stepsHtml()', /function stepsHtml\(/.test(chat));
ok('④ poll 里读 r.steps 并判变化', /var stepsSig = \(r\.steps \|\| \[\]\)/.test(chat));
ok('④ 步骤变化立即 patchLast（不等打字机）', /if \(stepsChanged\) patchLast\(\);/.test(chat));

// ⑤ 回归：不许**无条件**覆盖原生步骤。
// 允许「原生没有时才采用正文剥出的」（if (!hadNative) 分支），
// 禁止的是裸赋值 m.steps = sp.steps; 直接盖掉。
const lines5 = chat.split('\n');
let bareOverwrite = false;
for (let i = 0; i < lines5.length; i++) {
  const L = lines5[i];
  if (!/m\.steps\s*=\s*sp\.steps\s*;/.test(L)) continue;
  // 往上找 6 行，如果在 if (!hadNative) 分支里就算安全
  const ctx = lines5.slice(Math.max(0, i - 6), i).join('\n');
  if (!/if\s*\(\s*!hadNative\s*\)/.test(ctx)) bareOverwrite = true;
}
ok('⑤ 正文剥出的步骤不得无条件覆盖原生步骤', !bareOverwrite,
  'chat.js 里有无条件 m.steps = sp.steps');

console.log(fail === 0 ? 'PASS 过程可见全链路检查通过（产生→快照→送出→渲染）' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

// ci/test_process_ui.js —— 「聊天界面必须看得见过程」守卫
//
// 2026-12-05 道友原话：
//   「永无止境APP的聊天界面完全没有展示工作过程，没有捕获到每一个过程，
//     只会最后的文字结论，这导致了很多的问题。」
//
// 旧实现的问题：ToolLoop 里只在「调工具前/后」各点一次 h.step，
// 其余真正耗时的阶段全是静默：
//   · 点发送 → 首字节之间（最长 300 秒）一片空白
//   · 模型在思考（reasoning_content）—— 收到了却只存在句柄里，界面不显示
//   · 生成正文过程中 —— 没有任何过程感
// 结果：用户看到的只有「卡住」和「最后一段结论」，无从判断它在不在干活。
//
// 这个检查守四条：
//   A. 发请求时必须有「等模型回应」这类步骤
//   B. 推理内容必须上屏（upsertStep）
//   C. 工具调用步骤必须带参数摘要，不能只有工具名
//   D. 前端必须能渲染 steps（stepsHtml + 实时重绘）
const fs = require('fs');
const path = require('path');

const J = (...p) => path.join(__dirname, '..', 'app', 'src', 'main', ...p);
const http = fs.readFileSync(J('java', 'com', 'xundao', 'yongwuzhijing', 'Http.kt'), 'utf8')
  .replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
const nb = fs.readFileSync(J('java', 'com', 'xundao', 'yongwuzhijing', 'NativeBridge.kt'), 'utf8')
  .replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
const chat = fs.readFileSync(J('assets', 'ui', 'modules', 'chat.js'), 'utf8');

let pass = 0, fail = 0;
function ok(name, cond, d) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (d ? '  → ' + d : '')); }
}

// A. 两条路径都要有「等回应」步骤
ok('直连路径有「等模型回应」步骤', /h\.step\(\s*"已发出，等模型回应/.test(http));
ok('网关路径有「等网关回应」步骤', /h\.step\(\s*"已交给网关/.test(http));

// B. 推理内容必须变成步骤上屏
ok('有 upsertStep（刷新同一阶段，不堆废话行）', /fun upsertStep\(/.test(http));
ok('推理内容会写成「思考中」步骤', /upsertStep\(\s*"思考中/.test(http));

// C. 工具步骤必须带参数摘要
ok('有 shortArgs（把参数压成一行）', /fun shortArgs\(/.test(http));
ok('有 shortArgs（把参数压成一行）', /fun shortArgs\(/.test(http));
// 2026-12-05：参数现在在流式阶段就实时上屏了，两处循环改用它自带的截断（takeLast / shortArgs）。
//   判据从“都调 shortArgs”改成“都不能把完整参数直接糊出去”——否则改了显示方式就红。
const _nbTrunc = (nb.match(/takeLast\(48\)/g) || []).length + (http.match(/takeLast\(48\)/g) || []).length + (nb.match(/ToolLoop\.shortArgs\(/g) || []).length;
ok('工具参数上屏前都做了截断', _nbTrunc >= 2, 'count=' + _nbTrunc);
ok('工具步骤标出轮次（第N轮）', /"第"\s*\+\s*\(round \+ 1\)/.test(nb));

// D. 前端能渲染
ok('前端有 stepsHtml', /function stepsHtml\(/.test(chat));
ok('steps 变化会立即重绘（不等打字机）', /if \(stepsChanged\) patchLast\(\)/.test(chat));
ok('推理内容有独立渲染区块', /data-rsn/.test(chat));

console.log(fail === 0 ? 'PASS 过程可见性检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

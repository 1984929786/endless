// ci/test_stream_progress.js —— 网关流式必须有过程反馈
//
// 2026-12-05 道友原话：「模型工作过程没有实时显示，导致我只能一直空等到他工作完总结给我看。」
//
// 根因：gateway_stream（默认路径）以前整段执行只压一行「已交给网关，等模型回应…」，
// 之后几十秒里 process/思考/输出一概不上屏 —— 界面死屏。
// DirectClient 那条路有 upsertStep，网关这条没有。
//
// 死守四条：
//   A. 首字节到达时要把过程行改成「收到回应」
//   B. 输出中要周期刷新「已 N 字」
//   C. 等首字节期间要报「已等 Ns」
//   D. 这三个状态都必须走 upsertStep（不能 step 压一堆）
const fs = require('fs');
const path = require('path');
const J = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
const src = fs.readFileSync(path.join(J, 'Http.kt'), 'utf8');
const strip = s => s.replace(/\/\*[\s\S]*?\*\//g, '');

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

let pass = 0, fail = 0;
const ok = (n, c, d) => { if (c) { pass++; console.log('pass ' + n); } else { fail++; console.log('FAIL ' + n + (d ? '  → ' + d : '')); } };

const st2 = strip(src); const i2 = st2.indexOf('fun streamWithTools('); const fn = i2 >= 0 ? st2.slice(i2, i2 + 12000) : '';
ok('A gateway_stream 首字节上报', /upsertStep\("收到回应/.test(fn), '首字节到了但界面没说');
ok('B 输出中报字数', /upsertStep\("正在输出… 已 "\s*\+\s*chars/.test(fn), '长输出时界面死屏');
ok('C 等首字节报秒数', /upsertStep\("模型思考中… 已等 "/.test(fn), '模型思考时界面死屏');
// 2026-12-05 道友追加：不要只显示「思考中」，要全过程细节
ok('D 工具调用实时上屏（带工具名+参数）', /upsertStep\("第"\s*\+\s*\(round \+ 1\)\s*\+\s*"轮 · "\s*\+\s*showName/.test(fn), '等结束了才知道它调了什么工具');
ok('E 推理内容实时上屏', /upsertStep\("思考："\s*\+\s*rsn/.test(fn), '模型的思路看不见');
ok('F 推理内容进句柄（不只刷一行）', /appendReasoning\(rsn\)/.test(fn), '推理只显示不保存');
ok('G 工具收尾用 upsert（不重复压行）', /upsertStep\(\x22完成 \x22\s*\+\s*name/.test(strip(fs.readFileSync(path.join(J, 'NativeBridge.kt'), 'utf8'))), '工具完成时又压一行，列表涨成废话');
ok('A/B/C 都走 upsertStep', (fn.match(/upsertStep\(/g) || []).length >= 4, '压了一堆 step 行而不是刷新同一行');
ok('心跳节流（不是每帧都改）', /nowMs - lastBeat >/.test(fn), '每收到一个字就改过程行，会把网络流量变成重绘流量');
ok('保留 keep-alive 刷看门狗', /h\.progress\(\)/.test(fn), '跑工具几十秒无 data: 会被误判无响应');

console.log(fail === 0 ? 'PASS 流式过程反馈检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

// ci/test_chat_error.js —— 「失败原因不能被改写成『网关未运行』」
//
// 2026-12-05 道友实测发现的假死：
//   消息发出去 → 模型确实回了（网关日志 08:18:20 有完整回复）→ 界面却报「网关未运行」。
//   两个 bug 叠在一起：
//     ① chat.js 的 poll() 从不读原生返回的 r.error —— 真实原因（超时/401/4xx/工具抛错）
//        被完全丢掉；所有失败都被 ② 的兜底分支统一解释成「网关没起来」。
//     ② 那个兜底分支判得太早（3 次轮询 ≈1.5 秒）且判据弱（只看 running，不看 procAlive），
//        模型还在想的时候就被判死。
//
// 这个检查守的三件事：
//   A. poll() 里必须读 r.error，并原样展示（不是替换成别的文案）
//   B. 「网关未运行」的判据必须同时要求 procAlive === false，且要等够冷却（>=8 次轮询）
//   C. 判死前必须有一次确认（不能单次抖动就杀掉正在跑的请求）

const fs = require('fs');
const path = require('path');

const p = process.argv[2] || 'app/src/main/assets/ui/modules/chat.js';
const src = fs.readFileSync(p, 'utf8');
const BASE = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
const httpKt = fs.readFileSync(path.join(BASE, 'Http.kt'), 'utf8');
const nbKt = fs.readFileSync(path.join(BASE, 'NativeBridge.kt'), 'utf8');
const diagKt = fs.readFileSync(path.join(BASE, 'InternalDiag.kt'), 'utf8');
const glKt = fs.readFileSync(path.join(BASE, 'GatewayLauncher.kt'), 'utf8');

function stripComments(s) {
  // 去掉 // 行注释和 /* */ 块注释，避免注释里的文字骗过检查
  return s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
}
const code = stripComments(src);

let pass = 0, fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (detail ? '  → ' + detail : '')); }
}

// 只取 poll 函数体
const pollStart = code.indexOf('function poll(');
ok('找得到 poll()'  , pollStart >= 0);
const pollBody = pollStart >= 0 ? code.slice(pollStart, pollStart + 4000) : '';

// A. 必须读 r.error
ok('poll() 里读了 r.error（原生真实错误不再被吞）',
  /\bif\s*\(\s*r\.error\s*\)/.test(pollBody));

// 读到的错误必须交给 finish 展示，而不是被改写
ok('r.error 原样交给 finish 展示',
  /r\.error\s*\)\s*\{\s*finish\(\s*m\s*,\s*String\(\s*r\.error\s*\)\s*\)/.test(pollBody));

// B. 「网关未运行」判据要更严
const deadIdx = pollBody.indexOf('网关未运行');
ok('「网关未运行」文案还在（这条兜底没被整段删掉）', deadIdx >= 0);
const deadGuard = pollBody.slice(Math.max(0, deadIdx - 600), deadIdx);
ok('判死条件包含 procAlive === false（进程真没了，不是端口探活抖动）',
  /procAlive\s*===\s*false/.test(deadGuard));
ok('判死前有冷却（n >= 8 或 12000ms），不是 3 次轮询就杀',
  /n\s*>=\s*8/.test(deadGuard) || /12000/.test(deadGuard));

// C. 判死前要有二次确认
ok('判死前有一次确认（_confirmDead）', /_confirmDead/.test(deadGuard));

// D. 2026-12-05（道友实测：新会话回「Error: internal error」，看不出真因）：
//   网关流式分支抛异常时会把 "Error: internal error" 当正文写进流里。
//   App 必须识别它、去网关日志里找真实异常、把真因展示出来。
//   以前直接当普通文字渲染 → 道友只能看到一句没头没尾的报错。
ok('识别流里的 internal error 伪正文', /contains\(\s*"internal error"\s*\)/.test(httpKt));
ok('有 InternalDiag.diagnose 去查真因', /fun diagnose\(/.test(diagKt));
ok('真因来自网关日志', /Tail\.read\(/.test(diagKt));
ok('GatewayLauncher/NativeBridge 注入了日志路径', /InternalDiag\.logFile\s*=/.test(glKt) || /InternalDiag\.attach\(/.test(nbKt));
console.log(fail === 0 ? 'PASS 聊天错误透传/假死检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

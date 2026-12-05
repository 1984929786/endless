// ci/test_session_key_header.js —— 网关无状态接口必须带 x-openclaw-session-key
//
// 2026-12-05 实机证明（道友截图 + 网关源码）：
//   网关 /v1/chat/completions 是**无状态**的。读 dist/gateway-cli-*.js：
//     function resolveSessionKey(params) {
//       const explicit = getHeader(params.req, "x-openclaw-session-key")?.trim();
//       if (explicit) return explicit;
//       const mainKey = user ? `${prefix}-user:${user}` : `${prefix}:${randomUUID()}`;
//       ...
//     }
//   → 不带这个头，网关每条消息造一个一次性会话（截图里 bb3228e7…、8ab7eddf…）。
//   旧代码 streamWithTools 只发 model/stream/messages，从没带过会话键。
//
// 死守：
//   A. streamWithTools 必须写 x-openclaw-session-key
//   B. 值必须来自 h.sessionId（App 自己的会话 id），不能是常量
//   C. 不能又不判空直接拼（blank 会污染头）
//   D. 写进请求头（headers[...]），不是 body
const fs = require('fs');
const path = require('path');
const J = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing');
const src = fs.readFileSync(path.join(J, 'Http.kt'), 'utf8');
const strip = s => s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
const s = strip(src);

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

const fn = body(s, 'fun streamWithTools(');
ok('A streamWithTools 存在', !!fn);
ok('A 请求带 x-openclaw-session-key', /headers\["x-openclaw-session-key"\]\s*=/.test(fn), '没带会话键 → 网关每秒造一次性会话');
ok('B 值取自 h.sessionId', /headers\["x-openclaw-session-key"\]\s*=\s*h\.sessionId/.test(fn), '值不是会话 id');
ok('C 有空值保护', /if\s*\(\s*h\.sessionId\.isNotBlank\(\)\s*\)/.test(fn) || /if\s*\(h\.sessionId\.isNotEmpty\(\)\)/.test(fn), '空白会话号会污染头');
ok('D 写进 headers 不是 body', !/body\.put\(\s*"x-openclaw-session-key"/.test(fn));

// 源码层：StreamHandle 必须有 sessionId 字段（否则上面的取值编译不通过）
const m = strip(src).match(/class StreamHandle\([^)]*\)/);
ok('E StreamHandle 有 sessionId', !!m && /val sessionId\s*:\s*String/.test(m[0]), 'h.sessionId 不存在');

console.log(fail === 0 ? 'PASS 会话键请求头检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

/**
 * test_watchdog.js —— 看门狗策略的守卫
 *
 * 2026-12-03 起因：道友截图「超过 60 秒无响应，已停止」连续三次。
 * 根因：StreamHandle.kick() 只有一个 60 秒预算，**首字节之前也算在内**；
 *      而网关跑工具时几十秒不发任何 SSE 帧 → 被误杀。
 *
 * 这个测试不跑 Kotlin，只断言源码里那几条不变量还在。改坏了立刻红。
 */
const fs = require('fs');
const path = require('path');

const SRC = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'Http.kt');
const s = fs.readFileSync(SRC, 'utf8');

let pass = 0, fail = 0;
function chk(name, cond) {
  if (cond) { pass++; } else { fail++; console.log('  ✗ ' + name); }
}

// 1. 首字节预算必须 >= 120 秒（跑工具的现实耗时）
chk('存在 FIRST_BYTE_MS 常量', /FIRST_BYTE_MS\s*=/.test(s));
const fb = s.match(/FIRST_BYTE_MS\s*=\s*([\d_]+)L/);
chk('FIRST_BYTE_MS >= 120s', fb && parseInt(fb[1].replace(/_/g, ''), 10) >= 120_000);

// 2. 空闲预算仍然是 60 秒左右（卡死要能救，不能无限等）
const idle = s.match(/IDLE_MS\s*=\s*([\d_]+)L/);
chk('IDLE_MS 存在且 <= 120s', idle && parseInt(idle[1].replace(/_/g, ''), 10) <= 120_000);

// 3. kick 默认值必须按「有没有正文」分档
chk('kick 默认值按 text.isEmpty() 分档',
  /fun kick\(idleMs: Long = if \(text\.isEmpty\(\)\) FIRST_BYTE_MS else IDLE_MS\)/.test(s));

// 4. 非 data: 行必须刷新看门狗（网关的 `: keep-alive` 注释帧）
// 2026-12-05：原来这里把整行格式都钉死了（`{ h.progress(); return@streamSse }`），
//   我加了过程行心跳、把块改成多行，行为没变却报 FAIL。
//   判据只该管「这个分支里有没有 progress()」，不该管排版 —— 否则每次改动都得改测试。
// 2026-12-05 第二次：上面那个宽松版仍按「字符窗口 800」找，加完过程心跳后
//   return@streamSse 落在窗口外 → 又误报。根因还是判据靠排版猜测。
//   改成正经花括号配平取 if 块体，只看块体内有没有 h.progress()。
function blockBody(src, idx) {
  const b = src.indexOf('{', idx);
  if (b < 0) return '';
  let d = 0;
  for (let j = b; j < src.length; j++) {
    if (src[j] === '{') d++;
    else if (src[j] === '}') { d--; if (d === 0) return src.slice(b, j + 1); }
  }
  return '';
}
const _key = 'if (!line.startsWith("data:"))';
let _ok = false; let _p = s.indexOf(_key);
while (_p >= 0) {
  if (blockBody(s, _p + _key.length).includes('h.progress()')) { _ok = true; break; }
  _p = s.indexOf(_key, _p + 1);
}
chk('非 data: 行也调用 progress()', _ok);
// 5. 不能再有写死的 "60 秒无响应" 文案冒充失败原因
chk('没有旧的 60 秒硬文案', !/超过 " \+ \(idleMs \/ 1000\) \+ " 秒无响应/.test(s));

console.log(`---- ${pass} pass / ${fail} fail ----`);
process.exit(fail ? 1 : 0);

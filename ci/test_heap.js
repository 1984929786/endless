// ci/test_heap.js —— 网关堆上限必须「按剩余可用内存」且不许太小、不许太大
//
// 2026-12-05 三轮事故，值得完整记录：
//
//   第一版：写死 --max-old-space-size=320。
//           → 错在「常数」，但 320 本身来自 2026-12-03 实测（能跑完一轮长回答），不离谱。
//
//   第二版：按 totalMem / 4 算。
//           → 道友截图：总内存 7.4G，已用 7.2G，只剩 240M。
//             7.4G/4 ≈ 1024MB，而实际只剩 240M → 网关被 LMK 一枪爆头
//             → 端口掉线 → 工具循环抛 EOFException → 回答半截断。
//           → 错在「按总量算，不看余量」。
//
//   第三版：按 availMem * 40%，下限 96MB。
//           → 只剩 240M 时算出 96MB，**太小**。
//             node 跑 openclaw 网关（含向量检索/会话解析）96MB 堆根本不够，
//             V8 自己就会 OOM 退出 → 道友看到的「网关灯频繁重启」有一部分是这个。
//           → 错在「下限压得太低」。
//
//   现行：以 320MB 为基线，只在剩余内存不够时降，且有硬下限 192MB。
//
// 本检查守四条不变量：
//   A. 必须读 availMem（不是只读 totalMem，也不是没有依据的常数）
//   B. 下限 >= 192MB（低于这个值网关起不来/自己 OOM）
//   C. 上限 <= 512MB（实测 238MB 就够干活，不该要大堆）
//   D. 必须留余量给系统：不能把 availMem 全占
const fs = require('fs');
const path = require('path');

const SRC = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'GatewayLauncher.kt');
const s = fs.readFileSync(SRC, 'utf8')
  .replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');

let pass = 0, fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (detail ? '  → ' + detail : '')); }
}

const m = s.match(/private fun heapMb\(\)[\s\S]*?\n    \}/);
ok('找得到 heapMb()', !!m);
const body = m ? m[0] : '';

// A. 必须按可用内存算
ok('读了 availMem（剩余可用内存）', /availMem/.test(body));
ok('没有用 totalMem 当堆预算依据', !/totalMb\s*\/\s*4/.test(body) && !/totalMem\s*\)\s*\/\s*\(1024/.test(body));

// B/C. 有硬边界
const clamp = body.match(/coerceIn\(\s*(\w+)\s*,\s*(\w+)\s*\)/);
ok('堆上限有 coerceIn 夹逼区间', !!clamp);
// 常量可能定义成 val floor = 192 / val base = 320
const num = (name) => {
  const r = body.match(new RegExp('val\\s+' + name + '\\s*=\\s*(\\d+)'));
  return r ? parseInt(r[1], 10) : 0;
};
if (clamp) {
  const loRaw = clamp[1], hiRaw = clamp[2];
  const lo = /^\d+$/.test(loRaw) ? parseInt(loRaw, 10) : num(loRaw);
  const hi = /^\d+$/.test(hiRaw) ? parseInt(hiRaw, 10) : num(hiRaw);
  ok('下限 >= 192MB（低于此值网关自己会 OOM）', lo >= 192, 'lo=' + lo);
  ok('上限 <= 512MB（实测 238MB 就够）', hi > 0 && hi <= 512, 'hi=' + hi);
  ok('区间有序', hi > lo, lo + '..' + hi);
}

// D. 留余量
const hasSlack = /availMb\s*-\s*\d+/.test(body) || /availMb\s*\/\s*2/.test(body) ||
  (body.match(/\*\s*(\d+)\s*\/\s*100/) && parseInt(body.match(/\*\s*(\d+)\s*\/\s*100/)[1], 10) < 70);
ok('给系统留了余量（取一半 / 减固定值 / <70%）', !!hasSlack);

console.log(fail === 0 ? 'PASS 网关堆上限检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

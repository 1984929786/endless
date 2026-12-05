// ci/test_heap.js —— 网关堆上限必须按「剩余可用内存」算
//
// 2026-12-05 事故（道友实测 0917）：
//   网关和端口频繁掉线重启，工具循环抛 EOFException，回答半截断。
//   截图里模型自己读出来的数据：总内存 7.4G，已用 7.2G，**只剩 240M 空闲**。
//
//   而我上一版 heapMb() 用 `totalMem / 4` 算堆 → 7.4G/4 ≈ 1024MB，
//   然后 clamp 到最少 512MB。手机只剩 240M，网关拿着 512~1024MB 的预算去申请，
//   必然超了系统实际余量 → LMK 一枪爆头 → 掉线 → 请求 EOFException。
//
//   这是「按总量算，不看余量」的典型错。写死常数是错，按总量算也是错。
//
// 守三条不变量：
//   A. 必须读 availMem（MemoryInfo.availMem），不能只读 totalMem
//   B. 下限不能是「半 GB」这种大数 —— 内存紧张时要允许很小
//   C. 必须 clamp（有上界，不能拿到可用内存的 100% 全占）
const fs = require('fs');
const path = require('path');

const SRC = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'GatewayLauncher.kt');
const s = fs.readFileSync(SRC, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');

let pass = 0, fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('pass ' + name); }
  else { fail++; console.log('FAIL ' + name + (detail ? '  → ' + detail : '')); }
}

const m = s.match(/private fun heapMb\(\)[\s\S]*?\n    \}/);
ok('找得到 heapMb()', !!m);
const body = m ? m[0] : '';

// A. 必须按可用内存算
ok('按 availMem（剩余可用）算，而不是 totalMem（总量）', /availMem/.test(body));
ok('没有用 totalMem 当堆预算依据', !/totalMb\s*\/\s*4/.test(body) && !/totalMem\s*\)\s*\/\s*\(1024/.test(body));

// B/C. 必须 clamp，且下限要小（内存紧张时要能缩）
const clamp = body.match(/coerceIn\(\s*(\d+)\s*,\s*(\w+)\s*\)/);
ok('堆上限有 coerceIn 夹逼区间', !!clamp);
let hiNum = 0;
if (clamp) {
  const lo = parseInt(clamp[1], 10);
  ok('下限 <= 256MB（内存紧张时允许很小）', lo <= 256, 'lo=' + lo);
  const hiRaw = clamp[2];
  hiNum = /^\d+$/.test(hiRaw) ? parseInt(hiRaw, 10)
    : parseInt((body.match(/val\s+cap\s*=\s*(\d+)/) || [])[1] || '0', 10);
  ok('上限 <= 1024MB（不能把整机内存都吃掉）', hiNum > 0 && hiNum <= 1024, 'hi=' + hiNum);
  // 2026-12-05 实测：宿主网关 RSS 238MB。永无止境没理由要更大的堆。
  ok('上限 <= 512MB（实测 238MB 就够干活，不该要大堆）', hiNum > 0 && hiNum <= 512, 'hi=' + hiNum);
  ok('区间有序', hiNum > lo, lo + '..' + hiNum);
}

// 必须给系统留余量：取可用内存的一半，或按 <70% 比例
const half = /availMb\s*\/\s*2/.test(body);
const pct = body.match(/\*\s*(\d+)\s*\/\s*100/);
ok('按可用内存的一半或 <70% 取，留余量给系统/UI',
  half || !!(pct && parseInt(pct[1], 10) < 70));

console.log(fail === 0 ? 'PASS 网关堆上限检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

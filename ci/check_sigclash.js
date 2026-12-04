// check_sigclash.js — 检 JVM 签名冲突（2026-12-05 加）
//
// 缘起：给 GatewayLauncher 加 `fun isStarting()`，但同类里早就有 `var isStarting`。
// 两者 JVM 签名相同 → compileReleaseKotlin 直接报
//   Platform declaration clash: The following declarations have the same JVM signature (isStarting()Z)
// 本地 13 项检查全绿、CI 跑了 6 分钟才炸。
//
// 教训落成检查：同类里 `var/val isX` 与 `fun isX()` 同名，推送前就必须拦住。
const fs = require('fs'), path = require('path');
const dir = process.argv[2] || 'app/src/main/java';
let bad = 0;
function walk(d) {
  for (const f of fs.readdirSync(d)) {
    const p = path.join(d, f);
    const st = fs.statSync(p);
    if (st.isDirectory()) walk(p);
    else if (f.endsWith('.kt')) check(p);
  }
}
function check(p) {
  const s = fs.readFileSync(p, 'utf8');
  const props = new Set(), funs = new Set();
  for (const m of s.matchAll(/\b(?:var|val)\s+(is[A-Z]\w*)\b/g)) props.add(m[1]);
  for (const m of s.matchAll(/\bfun\s+(is[A-Z]\w*)\s*\(/g)) funs.add(m[1]);
  for (const n of funs) {
    if (props.has(n)) { console.log('CLASH ' + p + ': 属性 ' + n + ' 与 fun ' + n + '() 同签名'); bad++; }
  }
}
walk(dir);
console.log(bad ? ('FAIL ' + bad + ' 处签名冲突') : 'PASS 无签名冲突');
process.exit(bad ? 1 : 0);

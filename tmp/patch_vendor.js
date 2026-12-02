// 把 ununderscore.js 的 loadAcorn 改成「首选用仓库内置 vendor_acorn.cjs」，
// 顺序：ACORN_PATH > tools/vendor_acorn.cjs（内置，必然存在）> 其它候选。
// 这样 CI 永远不会因为「找不到 acorn」而失败，也不会降级。
const fs = require('fs');
const p = '/data/data/com.xundao.openclaw/files/home/.openclaw/workspace/endless/tools/ununderscore.js';
let s = fs.readFileSync(p, 'utf8');

const oldHead = `function loadAcorn() {
  const cands = [];
  if (process.env.ACORN_PATH) cands.push(process.env.ACORN_PATH);`;
const newHead = `function loadAcorn() {
  const cands = [];
  if (process.env.ACORN_PATH) cands.push(process.env.ACORN_PATH);
  // 【2026-11-24 根本修复】仓库内置 acorn（tools/vendor_acorn.cjs，MIT，原样搬运）。
  // CI 里没有 acorn 是既定事实（openclaw@2026.4.2 的 deps/devDeps 都不含它），
  // 而「找不到就降级」正是 3.7.0 把 182 个文件标识符改坏的根因。
  // 内置之后这条路就一定存在，不再依赖任何外部目录布局。
  cands.push(path.join(__dirname, 'vendor_acorn.cjs'));`;
if (!s.includes(oldHead)) throw new Error('没找到 loadAcorn 头');
s = s.replace(oldHead, newHead);

// 内置文件是 .cjs，require 直接可用；原有 for 循环逻辑保持不变。
fs.writeFileSync(p, s);
console.log('loadAcorn 已改为优先内置 vendor_acorn.cjs');

const fs = require('fs');
const p = '/data/data/com.xundao.openclaw/files/home/.openclaw/workspace/endless/tools/ununderscore.js';
let s = fs.readFileSync(p, 'utf8');

// 1) 给 loadAcorn 补 openclaw-runtime 的位置
const oldCand = `  if (process.env.ACORN_PATH) cands.push(process.env.ACORN_PATH);
  cands.push(path.join(root, 'node_modules/acorn'));
  let d = __dirname;`;
const newCand = `  if (process.env.ACORN_PATH) cands.push(process.env.ACORN_PATH);
  cands.push(path.join(root, 'node_modules/acorn'));
  // CI 真实位置：workspace/openclaw-runtime/node_modules/openclaw/node_modules/acorn
  cands.push(path.join(__dirname, '..', 'openclaw-runtime', 'node_modules', 'openclaw', 'node_modules', 'acorn'));
  let d = __dirname;`;
if (!s.includes(oldCand)) throw new Error('cand 没找到');
s = s.replace(oldCand, newCand);

// 2) acorn 缺失时 fail-closed
const oldGuard = `if (!acorn && names.size) {
  console.log('⚠ 自检二（标识符审计）无法用 AST，改用词法区间反推');
}`;
const newGuard = `if (!acorn) {
  // fail-closed：没有精确审计能力就不许改包。
  // 历史事故：这里原本是「悄悄降级」，于是 182 个文件的标识符被改坏，装到手机才曝。
  console.log('✗ 找不到 acorn，无法做标识符审计，拒绝改包。');
  console.log('   设置 ACORN_PATH 指向 acorn 目录后重跑。');
  process.exit(1);
}`;
if (!s.includes(oldGuard)) throw new Error('guard 没找到');
s = s.replace(oldGuard, newGuard);

fs.writeFileSync(p, s);
console.log('已改 ununderscore.js 两处');

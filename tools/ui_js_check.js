// ui_js_check.js —— 推送前的 UI 闸门
//
// 【2026-12-05 重写】原版只认「单文件 app.js」那种结构（acorn 解析 + $('id') 反查），
// 而本仓库 UI 是模块化的：index.html 逐个 <script src="modules/*.js">。
// 结构一变，原脚本就误报「找不到 app.js」—— 判据依赖了错误的假设。
//
// 新判据（跟着真实结构走，不预设）：
//   1. 从 index.html 里读出所有 <script src="...">，逐个断言文件存在
//   2. 每个引用的 .js 用 acorn 真解析
//   3. 收集 HTML 里所有 id="..."，反查每个 modules/*.js 里 $('#xxx') / getElementById('xxx')
//      引用的 id 是否都存在 —— 只查 UI 模块自己的引用（不查 core.js 的内部工具）
//
// 用法：node tools/ui_js_check.js <ui 目录>

const fs = require('fs');
const path = require('path');

const UI = path.resolve(process.argv[2] || '.');
const acorn = (() => {
  for (const c of [path.join(__dirname, 'vendor_acorn.cjs'), 'acorn']) {
    try { return require(c); } catch (_) {}
  }
  throw new Error('acorn 不可用');
})();

let bad = 0;
const fail = (m) => { console.log('✗ ' + m); bad++; };

const idxPath = path.join(UI, 'index.html');
if (!fs.existsSync(idxPath)) { fail('找不到 index.html：' + idxPath); process.exit(1); }
const html = fs.readFileSync(idxPath, 'utf8');

// ---------- 1. 收集 script src ----------
const srcs = [];
const re = /<script[^>]*\bsrc\s*=\s*["']([^"']+)["']/gi;
let m;
while ((m = re.exec(html))) srcs.push(m[1]);
console.log('index.html 引用脚本 ' + srcs.length + ' 个：' + srcs.join(', '));

const idSet = new Set();
const reId = /\bid\s*=\s*["']([^"']+)["']/g;
while ((m = reId.exec(html))) idSet.add(m[1]);

// ---------- 2. 逐个脚本：存在 + 语法 ----------
for (const s of srcs) {
  const p = path.join(UI, s);
  if (!fs.existsSync(p)) { fail('引用的脚本不存在：' + s); continue; }
  const code = fs.readFileSync(p, 'utf8');
  try {
    acorn.parse(code, { ecmaVersion: 2022, sourceType: 'script' });
    console.log('✓ 语法 ' + s + ' (' + code.length + 'B)');
  } catch (e) {
    fail('语法错 ' + s + '：' + e.message);
  }
}

// ---------- 3. id 反查（只查 HTML 里引用的模块） ----------
let refs = 0;
const missing = new Set();
for (const s of srcs) {
  const p = path.join(UI, s);
  if (!fs.existsSync(p)) continue;
  const code = fs.readFileSync(p, 'utf8');
  // $('#id')  和  getElementById('id')
  const r1 = /\$\(\s*['"]#([A-Za-z_][\w-]*)['"]\s*\)/g;
  const r2 = /getElementById\(\s*['"]([A-Za-z_][\w-]*)['"]\s*\)/g;
  for (const r of [r1, r2]) {
    let mm;
    while ((mm = r.exec(code))) {
      refs++;
      if (!idSet.has(mm[1]) && mm[1] !== 'fatalBox') missing.add(mm[1] + '  ← ' + s); // fatalBox 由 app.js 动态创建，天生不在 HTML 里
    }
  }
}

console.log('id 引用 ' + refs + ' 处，HTML 里定义 ' + idSet.size + ' 个');
if (missing.size) {
  for (const x of missing) fail('HTML 里没有这个 id：' + x);
} else {
  console.log('✓ 全部 id 引用都能在 index.html 找到');
}

console.log(bad ? '\n共 ' + bad + ' 处问题' : '\n✓ UI 检查通过');
process.exit(bad ? 1 : 0);

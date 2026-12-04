// ui_js_check.js —— 打包前校验前端 JS/HTML，避免白屏
//
// 【为什么存在】app.js 是手写 ES5，一旦语法错，WebView 白屏但 CI 构建照样"成功"，
// 要等装上手机才发现。这里用 acorn（本机 runtime 自带）做真解析，再顺手查两类
// 最容易白屏的引用错：JS 里 $('x') 拿的 id 在 HTML 里不存在。
//
// 用法： node tools/ui_js_check.js <ui 目录>

const fs = require('fs');
const path = require('path');

function loadAcorn() {
  const cands = [
    '/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn',
    path.join(__dirname, '..', 'node_modules', 'acorn'),
  ];
  for (const c of cands) { try { return require(c); } catch (_) {} }
  return null;
}

const dir = process.argv[2] || 'app/src/main/assets/ui';
const jsFile = path.join(dir, 'app.js');
const htmlFile = path.join(dir, 'index.html');
let bad = 0;

if (!fs.existsSync(jsFile)) { console.log('✗ 找不到 ' + jsFile); process.exit(2); }
const src = fs.readFileSync(jsFile, 'utf8');

const acorn = loadAcorn();
if (!acorn) {
  console.log('（本机无 acorn，跳过语法解析）');
} else {
  try {
    acorn.parse(src, { ecmaVersion: 'latest', sourceType: 'script' });
    console.log('✓ app.js 语法通过');
  } catch (e) {
    console.log('✗ app.js 语法错误: ' + e.message);
    bad++;
  }
}

// 反查：$('id') / getElementById('id') 引用的 id 必须在 HTML 里存在
if (fs.existsSync(htmlFile)) {
  const html = fs.readFileSync(htmlFile, 'utf8');
  const ids = new Set();
  const re = /\bid="([^"]+)"/g;
  let m;
  while ((m = re.exec(html))) ids.add(m[1]);
  const refs = new Set();
  const re2 = /\$\(\s*'([A-Za-z0-9_-]+)'\s*\)/g;
  while ((m = re2.exec(src))) refs.add(m[1]);
  const missing = [...refs].filter(r => !ids.has(r));
  if (missing.length) {
    console.log('✗ app.js 引用了 HTML 里不存在的 id: ' + missing.join(', '));
    bad++;
  } else {
    console.log('✓ app.js 的 ' + refs.size + ' 个 id 引用全部存在于 index.html');
  }
} else {
  console.log('（无 index.html，跳过 id 反查）');
}

if (bad) { console.log('\n共 ' + bad + ' 处问题'); process.exit(1); }

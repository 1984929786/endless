// ununderscore.js 现在改为「优先用仓库内置的 vendor_acorn.mjs」
// 1) loadAcorn() 返回的是 acorn 的 AP 对象；vendor 版是 ESM，需要同步读取 + 动态 import 不现实。
//    改用 require('acorn') 的 CJS 版更省事：从本机 acorn 的 dist/acorn.js 也一起内联？
//    不 —— 更简单：用 node:vm 把 ESM 源码转成 CJS 太脆。
//
//    最终选择：用 acorn 的 CJS 单文件 dist/acorn.js（同样无依赖），
//    以 .cjs 后缀存进仓库，require 即可。同一份代码，同一版本，同一许可。
const fs = require('fs');
const path = require('path');

const SRC = '/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn';
const pkg = JSON.parse(fs.readFileSync(path.join(SRC, 'package.json'), 'utf8'));
const cjs = path.join(SRC, 'dist', 'acorn.js');
if (!fs.existsSync(cjs)) { console.log('✗ 缺 dist/acorn.js'); process.exit(1); }
const src = fs.readFileSync(cjs, 'utf8');

const header = `// ⚠️ 自动生成，勿手改。见 tools/vendor_acorn.js
//
// 来源: acorn@${pkg.version}  https://github.com/acornjs/acorn
// 许可: ${pkg.license} (MIT)。原样搬运，未做任何修改。
//
// 为什么要内置（2026-11-24）：
//   ununderscore.js 需要 acorn 做 token 级标识符审计。
//   CI 里没有 acorn（核实过 openclaw@2026.4.2 的 deps/devDeps 都不含它），
//   而「找不到就降级」正是 3.7.0 把 182 个文件标识符改坏的根因。
//   为一个改名脚本去 npm install = 给构建加新手失败点，所以直接内置 226KB 官方构建。

`;
const out = path.join(__dirname, '..', 'tools', 'vendor_acorn.cjs');
fs.writeFileSync(out, header + src);
console.log('已写入 ' + out + ' (' + (fs.statSync(out).size / 1024).toFixed(0) + 'KB)');

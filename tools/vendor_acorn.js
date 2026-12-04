// 生成 tools/vendor_acorn.js —— 把 acorn 的源码内联成一个单文件，供 CI 使用。
// 动机：CI 里 acorn 不在依赖树里（已核实 openclaw@2026.4.2 的 deps/devDeps 都没有它），
// 我先前依赖「CI 里能 require 到 acorn」是错的。为改名脚本去 npm install = 给构建加新失败点。
// 所以直接把新版 acorn（dist/acorn.mjs，单文件无依赖）打进仓库。
// 这不是「自己写一个解析器」，是把业界标准工具原样搬运。
const fs = require('fs');
const path = require('path');

const SRC = '/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn';
const OUT = path.join(__dirname, '..', 'tools', 'vendor_acorn.mjs');

const pkg = JSON.parse(fs.readFileSync(path.join(SRC, 'package.json'), 'utf8'));
console.log('本机 acorn 版本: ' + pkg.version + ' license: ' + pkg.license);

// dist/acorn.mjs 是完整的单文件 ESM 构建（无外部依赖）
const mjs = path.join(SRC, 'dist', 'acorn.mjs');
if (!fs.existsSync(mjs)) { console.log('✗ 缺 dist/acorn.mjs'); process.exit(1); }
const src = fs.readFileSync(mjs, 'utf8');
console.log('dist/acorn.mjs 大小: ' + (src.length / 1024).toFixed(0) + 'KB');

const header = `// ⚠️ 自动生成，勿手改。见 tools/vendor_acorn.js
//
// 来源: acorn@${pkg.version}  https://github.com/acornjs/acorn
// 许可: ${pkg.license} (MIT)。原样搬运，未做任何修改。
//
// 为什么要内置（2026-11-24）：
//   改名脚本 ununderscore.js 需要 acorn 做「token 级」标识符审计。
//   事发时它写的是「找不到 acorn 就降级」，而 CI 里真的没有 acorn
//   （已核实 openclaw@2026.4.2 的 dependencies / devDependencies 都不含 acorn），
//   于是降级路径把 182 个文件的代码标识符改成了 AAA_xxx，
//   装到手机上才爆 Export 'AAA_instanceof' is not defined。
//   为一个改名脚本去 npm install acorn = 给构建加一个新手失败点，
//   所以把 555KB 的官方构建直接放进仓库。零依赖、零网络。

`;
fs.writeFileSync(OUT, header + src);
console.log('已写入 ' + OUT + ' (' + (fs.statSync(OUT).size / 1024).toFixed(0) + 'KB)');

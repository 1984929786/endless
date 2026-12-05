// CI 里第三条断言（selfcheck/check_aaa_clean）也用内置 acorn，去掉对 ACORN_PATH 的依赖
const fs = require('fs');
const p = '/data/data/com.xundao.openclaw/files/home/.openclaw/workspace/endless/.github/workflows/build.yml';
let s = fs.readFileSync(p, 'utf8');

const old = `          ACORN_PATH="$GITHUB_WORKSPACE/openclaw-runtime/node_modules/openclaw/node_modules/acorn" \\
            node tools/selfcheck.js generate
          ACORN_PATH="$GITHUB_WORKSPACE/openclaw-runtime/node_modules/openclaw/node_modules/acorn" \\
            node tools/selfcheck.js verify
          ACORN_PATH="$GITHUB_WORKSPACE/openclaw-runtime/node_modules/openclaw/node_modules/acorn" \\
            node tools/check_aaa_clean.js "$DEST"`;
const neu = `          # acorn 现在内置在 tools/vendor_acorn.cjs（MIT，原样搬运 226KB），
          # 不依赖 CI 里任何目录布局。之前写死 openclaw-runtime/.../acorn 是错的：
          # 核实 openclaw@2026.4.2 的 deps/devDeps 都不含 acorn。
          node tools/selfcheck.js generate
          node tools/selfcheck.js verify
          node tools/check_aaa_clean.js "$DEST"`;
if (!s.includes(old)) throw new Error('没找到断言段');
s = s.replace(old, neu);
fs.writeFileSync(p, s);
console.log('build.yml: 三条断言改为使用内置 acorn');

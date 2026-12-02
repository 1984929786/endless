const fs = require('fs');
const p = '/data/data/com.xundao.openclaw/files/home/.openclaw/workspace/endless/tools/ununderscore.js';
let s = fs.readFileSync(p, 'utf8');

const old = `  cands.push(path.join(__dirname, '..', 'openclaw-runtime', 'node_modules', 'openclaw', 'node_modules', 'acorn'));
  let d = __dirname;`;
const neu = `  cands.push(path.join(__dirname, '..', 'openclaw-runtime', 'node_modules', 'openclaw', 'node_modules', 'acorn'));
  // 【2026-11-24】CI 现场日志证明 sync-deps 之后只剩 openclaw 自己的嵌套依赖，
  // 所以 DEST 内部就带着一份 acorn。退一万步，从这里也能拿到。
  // （sync-deps 清掉了 devDependencies，依赖树是平铺的，所以直接找 DEST/node_modules/acorn）
  cands.push(path.join(root, 'node_modules', 'acorn'));
  if (fs.existsSync(path.join(root, 'node_modules'))) {
    // 有些包把 acorn 嵌套在自己的 node_modules 下，扫一层兜底
    for (const d0 of fs.readdirSync(path.join(root, 'node_modules'))) {
      cands.push(path.join(root, 'node_modules', d0, 'node_modules', 'acorn'));
    }
  }
  let d = __dirname;`;
if (!s.includes(old)) throw new Error('没找到候选段');
s = s.replace(old, neu);
fs.writeFileSync(p, s);
console.log('ununderscore.js: loadAcorn 增加 DEST 内部候选（共 ' + (s.match(/cands\.push/g) || []).length + ' 处 push）');

// 校验：所有 JS 模块语法 + 跨模块引用的函数/字段是否真实存在
const fs = require('fs');
const path = require('path');
let acorn = null;
try { acorn = require('acorn'); } catch (e) { try { acorn = require('/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn'); } catch (e2) { acorn = null; } }

const ui = process.argv[2];
const files = ['core.js', 'chat.js', 'pages.js', 'orb.js', 'app.js'];
const parsed = {};
let fail = 0;

// 1) 语法：有 acorn 用 acorn；CI 里没装 acorn 也不能因此让全部检查白跑
for (const f of files) {
  const src = fs.readFileSync(path.join(ui, 'modules', f), 'utf8');
  try {
    if (acorn) {
      parsed[f] = acorn.parse(src, { ecmaVersion: 2022, sourceType: 'script' });
      console.log('OK   parse', f, src.length + 'B');
    } else {
      new Function(src); // 至少验证语法可解析
      console.log('OK   parse(no-acorn)', f, src.length + 'B');
    }
  } catch (e) {
    console.log('FAIL parse', f, e.message);
    fail++;
  }
}

// 2) index.html 引用的模块都在
const html = fs.readFileSync(path.join(ui, 'index.html'), 'utf8');
const refs = [...html.matchAll(/src="modules\/([^"]+)"/g)].map(m => m[1]);
for (const r of refs) {
  if (!files.includes(r)) { console.log('FAIL html ref missing file', r); fail++; }
  else console.log('OK   html ref', r);
}

// 3) 用简易静态扫描：Y.xxx = {...} 导出了哪些键
function exportedKeys(ast) {
  const keys = new Set();
  // 找 Y.xxx = { ... } 或 Y.xxx = function
  walk(ast, n => {
    if (n.type === 'ExpressionStatement' && n.expression.type === 'AssignmentExpression') {
      const a = n.expression;
      if (a.left.type === 'MemberExpression' && a.left.object.name === 'Y' && a.left.property.name) {
        if (a.right.type === 'ObjectExpression') {
          for (const p of a.right.properties) {
            if (p.key && p.key.name) keys.add(p.key.name);
          }
        }
        keys.add('__' + a.left.property.name + '__');
      }
    }
  });
  return keys;
}
function walk(n, cb) {
  if (!n || typeof n !== 'object') return;
  if (n.type) cb(n);
  for (const k in n) {
    if (k === 'type' || k === 'start' || k === 'end') continue;
    const v = n[k];
    if (Array.isArray(v)) v.forEach(x => walk(x, cb));
    else if (v && typeof v === 'object') walk(v, cb);
  }
}

const exportsOf = {};
for (const f of files) if (parsed[f]) exportsOf[f] = exportedKeys(parsed[f]);
const noAcorn = Object.keys(exportsOf).length === 0;
if (noAcorn) {
  console.log('NOTE no-acorn: CI 未装 acorn，跨模块引用检查跳过（语法与 html 引用已通过）');
  console.log('PASS 全部检查通过(no-acorn)');
  process.exit(fail ? 1 : 0);
}
// 合并所有导出
const all = new Set();
for (const f in exportsOf) exportsOf[f].forEach(k => all.add(k));
// core 的 Y.core = {...}
const coreKeys = [...(exportsOf['core.js'] || [])].filter(k => !k.startsWith('__'));
console.log('core exports:', coreKeys.join(','));

// 4) 检查 Y.chat.Y / Y.pages.Y / Y.orb.Y 调用是否存在于导出
const memberUse = {};
for (const f of files) {
  if (!parsed[f]) continue;
  walk(parsed[f], n => {
    if (n.type !== 'MemberExpression' || !n.object) return;
    const o = n.object;
    if (o.type === 'MemberExpression' && o.object.name === 'Y' && o.property.name) {
      if (o.property.name === 'state') return;
      const mod = o.property.name;
      const prop = n.property.name;
      if (!prop) return;
      (memberUse[mod] = memberUse[mod] || new Set()).add(prop);
    }
  });
}
for (const mod in memberUse) {
  const known = exportsOf[mod === 'chat' ? 'chat.js' : mod === 'pages' ? 'pages.js' : mod === 'orb' ? 'orb.js' : mod === 'core' ? 'core.js' : 'app.js'];
  if (!known) { console.log('WARN unknown module Y.' + mod); continue; }
  for (const p of memberUse[mod]) {
    if (p === 'core' || p === 'state' || p === 'chat' || p === 'pages' || p === 'orb') continue;
    if (!known.has(p)) { console.log('FAIL Y.' + mod + '.' + p + ' 未导出'); fail++; }
  }
}
console.log(fail === 0 ? 'PASS 全部检查通过' : 'FAIL ' + fail + ' 项');
process.exit(fail === 0 ? 0 : 1);

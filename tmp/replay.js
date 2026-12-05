// 真实事故样本回放：模拟 3.7.0 那批文件，验证改名不再污染标识符
const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

const ROOT = path.join(__dirname, 'ut-redgreen');
fs.rmSync(ROOT, { recursive: true, force: true });
const v = path.join(ROOT, 'node_modules', '_vendor');
fs.mkdirSync(v, { recursive: true });
fs.writeFileSync(path.join(v, 'zod.js'),
  'function _instanceof(a, b) { return a instanceof b; }\nexport { _instanceof as instanceof };\nconst p = require("./_vendor/x.js");\n');
fs.writeFileSync(path.join(v, 'x.js'), 'exports.a = 1;\n');

let out = '', code = 0;
try {
  out = execFileSync(process.execPath, [path.join(__dirname, '..', 'tools', 'ununderscore.js'), ROOT], { encoding: 'utf8' });
} catch (e) { code = e.status || 1; out = (e.stdout || '') + (e.stderr || ''); }
console.log(out.trim().split('\n').slice(-6).join('\n'));
console.log('EXIT=' + code);
const after = fs.readFileSync(path.join(ROOT, 'node_modules', 'AAA_vendor', 'zod.js'), 'utf8');
console.log('--- 处理后 zod.js ---');
console.log(after.trim());
console.log('标识符保住: ' + (after.includes('function _instanceof') && !after.includes('AAA_instanceof') ? '✓' : '✗'));
console.log('路径已改: ' + (after.includes('./AAA_vendor/x.js') ? '✓' : '✗'));

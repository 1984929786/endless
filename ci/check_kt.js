// Kotlin 静态检查：花括号/圆括号平衡、字符串与注释跨行、常见拼写坑
const fs = require('fs');
const path = require('path');
const dir = process.argv[2];
// 2026-12-23 S115c：以前只 readdirSync(dir) 不递归——传上层目录时一个 .kt 都扫不到，
// 还打印 PASS。结果是「本地全过」其实什么都没查（CI 才报一堆 FAIL）。
function walk(dir) {
  const out = [];
  for (const name of fs.readdirSync(dir)) {
    const p = path.join(dir, name);
    if (fs.statSync(p).isDirectory()) out.push(...walk(p));
    else if (name.endsWith('.kt')) out.push(p);
  }
  return out;
}
const files = walk(dir).map(p => path.relative(dir, p));
if (!files.length) { console.log('FAIL 目录里找不到任何 .kt：' + dir); process.exit(1); }
let fail = 0;

function scan(src, name) {
  const issues = [];
  // 2026-12-07 F54：非 lambda 标签的 return@ 非法（return@try/if/for/while/when/catch），
  // 本地扫描以前漏检，真 kotlinc 才报。这里先抓一道，别留到 CI 白跑。
  {
    const re = /return@(try|if|for|while|when|catch)\b/g;
    let m;
    while ((m = re.exec(src)) !== null) {
      const ln = src.slice(0, m.index).split('\n').length;
      issues.push('L' + ln + ' 非法标签 return@' + m[1] + '（try/if/for 等不是 lambda，不能用 return@）');
    }
  }
  // 2026-12-23 S114：编辑时把换行吃掉了 → `}        return x` 同行，本地 check_kt 没抓到，CI kotlinc
  // 报 Unexpected tokens。规则：块结束后同行直接跟新语句关键字（没分号）一律报。
  {
    const re2 = /\}[ \t]+(return|val|var|fun|if|for|while|when|try)\b/g;
    let m2;
    while ((m2 = re2.exec(src)) !== null) {
      const pre = src.slice(Math.max(0, m2.index - 2), m2.index + 1);
      if (pre.includes(';')) continue;
      const ln = src.slice(0, m2.index).split('\n').length;
      issues.push('L' + ln + ' `}` 后同行直接接 ' + m2[1] + '（Kotlin 需换行或分号）');
    }
  }
  let i = 0, depth = 0, depthJs = 0;
  let line = 1;
  // 状态：0 普通, 1 字符串, 2 三引号, 3 行注释, 4 块注释(可嵌套)
  let st = 0, blockDepth = 0;
  let lastCode = '';
  while (i < src.length) {
    const c = src[i], n = src[i + 1];
    if (c === '\n') line++;
    if (st === 0) {
      if (c === '/' && n === '/') { st = 3; i += 2; continue; }
      if (c === '/' && n === '*') { st = 4; blockDepth = 1; i += 2; continue; }
      if (c === '"' && n === '"' && src[i + 2] === '"') { st = 2; i += 3; continue; }
      if (c === '"') { st = 1; i++; continue; }
      if (c === "'") { // 字符字面量（可能有转义）
        i++;
        while (i < src.length && src[i] !== "'") { if (src[i] === '\\') i++; i++; }
        i++; lastCode = "'"; continue;
      }
      if (c === '{') depth++;
      if (c === '}') { depth--; if (depth < 0) issues.push('多余的 } 行 ' + line); }
      if (c === '(') depthJs++;
      if (c === ')') { depthJs--; if (depthJs < 0) issues.push('多余的 ) 行 ' + line); }
      if (!/\s/.test(c)) lastCode = c;
    } else if (st === 1) {
      if (c === '\\') { i += 2; continue; }
      if (c === '"') st = 0;
      if (c === '\n') { issues.push('字符串跨行（未闭合）行 ' + line); st = 0; }
    } else if (st === 2) {
      if (c === '"' && n === '"' && src[i + 2] === '"') { st = 0; i += 3; continue; }
    } else if (st === 3) {
      if (c === '\n') st = 0;
    } else if (st === 4) {
      if (c === '/' && n === '*') { blockDepth++; i += 2; continue; }
      if (c === '*' && n === '/') { blockDepth--; i += 2; if (blockDepth === 0) st = 0; continue; }
    }
    i++;
  }
  if (st === 1) issues.push('文件结束仍在字符串里');
  if (st === 4) issues.push('文件结束仍在块注释里');
  if (depth !== 0) issues.push('花括号不平衡 depth=' + depth);
  if (depthJs !== 0) issues.push('圆括号不平衡 depth=' + depthJs);

  // 常见坑
  if (/Object\.put\(/.test(src)) issues.push('用了 Object.put（应为 JSONObject.put）');
  if (/\bnew JSONObject\(\)\s*\.put\("auth"[^)]*\)\s*$/.test(src)) issues.push('可疑的链式 put');

  // 2026-12-01：不再用文本正则猜“表达式体里有没有 return”——
  // 试了三个版本、反向用例都测不住（假绿），判据本身不可靠。
  // 改用 CI 里的真 Kotlin 编译器做前置检查（build.yml 的 kotlin-precheck 步骤），
  // 编译器报的就是真错。本地这个脚本只负责括号/注释/字面量平衡。
  return issues;
}


for (const f of files) {
  const src = fs.readFileSync(path.join(dir, f), 'utf8');
  const issues = scan(src, f);
  if (issues.length) {
    fail++;
    console.log('FAIL ' + f);
    issues.forEach(x => console.log('   - ' + x));
  } else {
    console.log('OK   ' + f + ' (' + src.length + 'B)');
  }
}
console.log(fail === 0 ? 'PASS 全部通过' : 'FAIL ' + fail + ' 个文件有问题');
process.exit(fail ? 1 : 0);

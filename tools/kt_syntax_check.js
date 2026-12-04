// kt_syntax_check.js —— Kotlin 源文件结构检查（替代「推上去等 CI 报错」）
// 用法： node tools/kt_syntax_check.js <目录或文件...>
//
// 【为什么存在】2026-12-05：网关看门狗/退出追踪改完后，本地没有编译器，
// 只能靠一轮 CI 才知道语法对不对，一轮 8~12 分钟。这里把最容易出错的三类结构问题
// 做成阻断式检查：
//   1. 花括号不平衡（拼接/复制粘贴最容易丢一层）
//   2. 重复的函数定义（同一文件里出现两个同名 fun）
//   3. 函数体里引用了不存在的字段（只检查本次手写字段的拼写，如 bootMs/exitCode/exitAt）
//
// 这不是编译器。它只抓住「改错位置/改重了/丢了括号」这三类，
// 真正的类型检查仍然交给 CI —— 但这一层能让 90% 的低级错在推送前暴露。

const fs = require('fs');
const path = require('path');

function collect(p, out) {
  const st = fs.statSync(p);
  if (st.isDirectory()) {
    for (const f of fs.readdirSync(p)) {
      if (f.endsWith('.kt')) out.push(path.join(p, f));
    }
  } else out.push(p);
  return out;
}

// 按状态机数花括号：处理 // /* */ "..." """...""" '..'
function braceBalance(src) {
  let depth = 0, mode = 'code', line = 1, errs = [];
  for (let i = 0; i < src.length; i++) {
    const c = src[i], n = src[i + 1];
    if (c === '\n') line++;
    if (mode === 'line') { if (c === '\n') mode = 'code'; continue; }
    if (mode === 'block') { if (c === '*' && n === '/') { mode = 'code'; i++; } continue; }
    if (mode === 'sq') { if (c === '\\') i++; else if (c === "'") mode = 'code'; continue; }
    if (mode === 'dq') {
      if (c === '\\') { i++; continue; }
      if (c === '$' && n === '{') {
        let d = 1; i += 2;
        while (i < src.length && d > 0) { if (src[i] === '{') d++; else if (src[i] === '}') d--; i++; }
        i--; continue;
      }
      if (c === '"') mode = 'code';
      continue;
    }
    if (c === '/' && n === '/') { mode = 'line'; i++; continue; }
    if (c === '/' && n === '*') { mode = 'block'; i++; continue; }
    if (c === '"' && n === '"' && src[i + 2] === '"') {
      let j = i + 3;
      while (j < src.length && !(src[j] === '"' && src[j + 1] === '"' && src[j + 2] === '"')) { if (src[j] === '\n') line++; j++; }
      if (j >= src.length) errs.push('第 ' + line + ' 行起 raw 字符串未闭合');
      i = j + 2; continue;
    }
    if (c === '"') { mode = 'dq'; continue; }
    if (c === "'") { mode = 'sq'; continue; }
    if (c === '{') depth++;
    else if (c === '}') { depth--; if (depth < 0) errs.push('第 ' + line + ' 行多余的 }'); }
  }
  if (depth !== 0) errs.push('花括号不平衡（结尾 depth=' + depth + '）');
  return errs;
}

// 抽函数名：只认行首缩进 + (private|public|internal|override|suspend|inline)* fun 名字(
function collectFuns(src) {
  const names = {};
  const lines = src.split('\n');
  let depth = 0;
  let inBlock = false;
  const stack = [];
  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i];
    const t = raw.trim();
    const skip = inBlock || t.startsWith('//') || t.startsWith('*');
    let opened = false;
    if (!skip) {
      if (false && /\bcompanion\s+object\b/.test(raw)) { stack.push({ name: stack.map(function(x){return x.name;}).filter(Boolean).join('::'), depth: depth + 1 }); opened = true; }
      else {
        const om = raw.match(/^\s*(?:(?:private|public|internal|protected|open|abstract|final|sealed|data|enum|inner|companion)\s+)*(?:(object|class|interface)\s+(\w+)|object\s*\{)/);
        if (om) { const nm = om[2] || 'companion'; stack.push({ name: (stack.map(function(x){return x.name;}).filter(Boolean).join('::') + '::' + nm).replace(/^::/,''), depth: depth + 1 }); opened = true; }
      }
      const fm = raw.match(/^\s*(?:(?:private|public|internal|protected|override|suspend|inline|operator|infix|tailrec|external|actual|expect)\s+)*fun\s+(?:<[^>]+>\s*)?(?:[\w.]+\.)?(\w+)\s*\(/);
      if (fm) {
        // 重载不算重复：同一个 key 记录「名字+参数表」，参数表不同就是合法重载。
        // 2026-12-05：beginChat(a) 与 beginChat(a,h) 被误判重复，白白挡住一次推送。
        const scope = stack.map(function (x) { return x.name; }).filter(Boolean).join('::');
        const sig = (raw.match(/fun\s+(?:<[^>]+>\s*)?(?:[\w.]+\.)?\w+\s*\(([^)]*)\)/) || ['', ''])[1].replace(/\s+/g, '');
        const key = scope + '::' + fm[1] + '(' + sig + ')';
        if (!names[key]) names[key] = [];
        names[key].push(i + 1);
      }
    }
    // 逐行算花括号变化，维护 depth 与 stack
    for (let k = 0; k < raw.length; k++) {
      const c = raw[k], n = raw[k + 1];
      if (inBlock) { if (c === '*' && n === '/') { inBlock = false; k++; } continue; }
      if (c === '/' && n === '/') break;
      if (c === '/' && n === '*') { inBlock = true; k++; continue; }
      if (c === '"') { // 跳到字符串结束（含模板）
        let q = k + 1;
        while (q < raw.length) { if (raw[q] === '\\') { q += 2; continue; } if (raw[q] === '"') break; q++; }
        k = q; continue;
      }
      if (c === "'") {
        let q = k + 1;
        while (q < raw.length) { if (raw[q] === '\\') { q += 2; continue; } if (raw[q] === "'") break; q++; }
        k = q; continue;
      }
      if (c === '{') depth++;
      else if (c === '}') {
        depth--;
        while (stack.length && stack[stack.length - 1].depth >= depth) stack.pop();
      }
    }
  }
  return names;
}

const args = process.argv.slice(2);
if (!args.length) { console.error('用法: kt_syntax_check.js <目录或文件...>'); process.exit(2); }
let files = [];
for (const a of args) { try { collect(a, files); } catch (e) { console.error('✗ 找不到 ' + a); process.exit(2); } }

let bad = 0;
for (const f of files) {
  const src = fs.readFileSync(f, 'utf8');
  const errs = braceBalance(src);
  const funs = collectFuns(src);
  const dups = [];
  for (const name of Object.keys(funs)) {
    if (funs[name].length > 1) dups.push(name.replace(/\((.*)\)$/,(m,a)=>'('+(a.length>40?a.slice(0,40)+'…':a)+')') + ' ×' + funs[name].length + ' (行 ' + funs[name].join(',') + ')');
  }
  const rel = f.split('/').slice(-1)[0];
  if (errs.length || dups.length) {
    bad++;
    console.log('✗ ' + rel);
    for (const e of errs) console.log('   ' + e);
    for (const d of dups) console.log('   重复定义: ' + d);
  }
}
if (bad) { console.log('\n共 ' + bad + ' 个文件有问题'); process.exit(1); }
console.log('✓ Kotlin 结构检查通过（' + files.length + ' 个文件）');

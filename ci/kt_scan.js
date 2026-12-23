/**
 * kt_scan.js —— 本地 Kotlin 硬语法扫描器（本地没有编译器时的最后一道闸）
 *
 * 2026-12-02 立：CI 连挂三次，全是我自己写的 Kotlin 语法错：
 *   1) """ 结尾缩进不够（编译器不认）
 *   2) 表达式体函数里写 return（Returns are not allowed for functions with expression body）
 * 这两条都是 100% 确定性的规则，不需要编译器就能查。
 *
 * 判据（只查能确定的，不猜测）：
 *  A. 表达式体函数（fun x() = expr / = try{...} / = when{...}）中，出现在**函数顶层块**
 *     的裸 return —— 报错。（嵌套 lambda / 内嵌 fun 里的 return 不算）
 *  B. 原始字符串 """ 的开/闭配对数为偶数，且闭合行缩进 <= 内容最长行的缩进
 *  C. 花括号 / 圆括号 / 方括号 配平（跳过字符串与注释）
 *
 * 用法：node kt_scan.js <目录或文件...>
 * 退出码：0 = 全通过；1 = 有问题
 */
const fs = require('fs');
const path = require('path');

let fails = 0;
const problems = [];

function stripCode(src) {
  // 返回一份"等长"文本，把字符串/注释内容替换成空格（保留换行与位置），便于括号配平
  const out = src.split('');
  let i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i];
    // 行注释
    if (c === '/' && src[i + 1] === '/') {
      while (i < n && src[i] !== '\n') { out[i] = ' '; i++; }
      continue;
    }
    // 块注释（Kotlin 可嵌套）
    if (c === '/' && src[i + 1] === '*') {
      let depth = 1; out[i] = ' '; out[i + 1] = ' '; i += 2;
      while (i < n && depth > 0) {
        if (src[i] === '/' && src[i + 1] === '*') { depth++; out[i] = ' '; out[i + 1] = ' '; i += 2; continue; }
        if (src[i] === '*' && src[i + 1] === '/') { depth--; out[i] = ' '; out[i + 1] = ' '; i += 2; continue; }
        if (src[i] !== '\n') out[i] = ' ';
        i++;
      }
      continue;
    }
    // 原始字符串 """
    if (c === '"' && src[i + 1] === '"' && src[i + 2] === '"') {
      out[i] = out[i + 1] = out[i + 2] = ' '; i += 3;
      while (i < n) {
        if (src[i] === '"' && src[i + 1] === '"' && src[i + 2] === '"') {
          out[i] = out[i + 1] = out[i + 2] = ' '; i += 3; break;
        }
        if (src[i] !== '\n') out[i] = ' ';
        i++;
      }
      continue;
    }
    // 普通字符串
    if (c === '"') {
      out[i] = ' '; i++;
      while (i < n && src[i] !== '"') {
        if (src[i] === '\\') { out[i] = ' '; if (i + 1 < n && src[i + 1] !== '\n') out[i + 1] = ' '; i += 2; continue; }
        if (src[i] !== '\n') out[i] = ' ';
        i++;
      }
      if (i < n) { out[i] = ' '; i++; }
      continue;
    }
    // 字符字面量（Kotlin: 'a' / '\\n' / '\\''）
    if (c === "'") {
      out[i] = ' '; i++;
      while (i < n && src[i] !== '\n') {
        if (src[i] === '\\') { out[i] = ' '; if (i + 1 < n) out[i + 1] = ' '; i += 2; continue; }
        if (src[i] === "'") { break; }
        out[i] = ' ';
        i++;
      }
      if (i < n && src[i] === "'") { out[i] = ' '; i++; }
      continue;
    }
    i++;
  }
  return out.join('');
}

// 找所有顶层 fun（按列缩进 <=4 视为顶层成员/局部），判断是不是表达式体
function checkExpressionBodyReturn(file, src) {
  const code = stripCode(src);
  const lines = src.split('\n');
  const codeLines = code.split('\n');

  for (let ln = 0; ln < codeLines.length; ln++) {
    const cl = codeLines[ln];
    const m = cl.match(/^(\s*)(?:(?:private|public|internal|protected|inline|suspend|override|operator|open|tailrec)\s+)*fun\s+(?:<[^>]*>\s*)?[\w.]+/);
    if (!m) continue;

    const indent = m[1].length;
    // 逐字符扫描签名：跳过参数表/泛型，找到参数表闭合后的第一个有效 token
    const flat = codeLines.join('\n');
    const lineOffsets = [];
    { let acc = 0; for (const L of codeLines) { lineOffsets.push(acc); acc += L.length + 1; } }
    let pos = lineOffsets[ln] + cl.indexOf('fun');
    let i2 = pos + 3;
    let parenD = 0, angleD = 0, sawParams = false, ended = null;
    while (i2 < flat.length) {
      const ch = flat[i2];
      if (ch === '<') angleD++;
      else if (ch === '>' && !(i2 > 0 && flat[i2 - 1] === '-')) angleD--; // `->` 是函数类型箭头，不是泛型闭角
      else if (ch === '(') { if (angleD <= 0) { parenD++; sawParams = true; } }
      else if (ch === ')') { if (angleD <= 0) parenD--; }
      else if (parenD === 0 && angleD === 0 && sawParams) {
        if (ch === '{') { ended = 'block'; break; }
        if (ch === '=') {
          const nx = flat[i2 + 1];
          if (nx !== '=' && nx !== '>') { ended = 'expr'; break; }
          i2 += 2; continue;
        }
        if (ch === ':') { i2++; continue; } // 返回类型
        if (/[\w<>,?.\[\]\s]/.test(ch)) { i2++; continue; }
        break;
      }
      i2++;
    }
    let bodyStartAbs = i2;
    const bodyStartLine = (() => {
      let lo = 0;
      for (let q = 0; q < lineOffsets.length; q++) if (lineOffsets[q] <= bodyStartAbs) lo = q;
      return lo;
    })();

    if (ended !== 'expr') continue;

    // 函数结尾：从签名行之后，找第一个缩进 <= fun 缩进 的非空行
    let endLn = codeLines.length - 1;
    for (let j = bodyStartLine + 1; j < codeLines.length; j++) {
      const L = codeLines[j];
      if (L.trim() === '') continue;
      const ind = L.match(/^\s*/)[0].length;
      if (ind <= indent) { endLn = j - 1; break; }
    }
    if (!sawParams) continue;
    for (j = bodyStartLine; j <= endLn; j++) {
      const L = codeLines[j];
      if (/\breturn\b(?!@)/.test(L)) {
        problems.push(`${file}:${j + 1}: 表达式体函数里有 return（Kotlin 不允许）\n    ${lines[j].trim()}`);
        fails++;
      }
    }
  }
}

// 原始字符串 """ 配对 + 闭合缩进（字符级状态机，能处理 """ 在行中任意位置）
function checkRawStrings(file, src) {
  const lines = src.split('\n');
  // 逐行扫描，维护 inRaw 状态
  let inRaw = false;
  let openLine = -1;
  const blocks = []; // {open, close}
  for (let i = 0; i < lines.length; i++) {
    const L = lines[i];
    let k = 0;
    while (k < L.length) {
      if (!inRaw && L[k] === '"' && L[k + 1] === '"' && L[k + 2] === '"') {
        inRaw = true; openLine = i; k += 3; continue;
      }
      if (inRaw && L[k] === '"' && L[k + 1] === '"' && L[k + 2] === '"') {
        blocks.push({ open: openLine, close: i });
        inRaw = false; openLine = -1; k += 3; continue;
      }
      // 非 raw 区域跳过普通字符串，避免里面的 """ 误判
      if (!inRaw && (L[k] === '"' || (L[k] === "'" && L[k + 1] !== "'"))) {
        const q = L[k];
        k++;
        while (k < L.length) {
          if (L[k] === '\\') { k += 2; continue; }
          if (L[k] === q) { k++; break; }
          k++;
        }
        continue;
      }
      k++;
    }
    // 行末仍在 inRaw：继续（跨行）
  }
  if (inRaw) {
    problems.push(`${file}: 原始字符串未闭合（开在 ${openLine + 1} 行）`);
    fails++;
    return;
  }

  for (const b of blocks) {
    if (b.open === b.close) continue;
    const closeIndent = lines[b.close].match(/^\s*/)[0].length;
    let minIndent = Infinity;
    for (let k2 = b.open + 1; k2 < b.close; k2++) {
      if (lines[k2].trim() === '') continue;
      minIndent = Math.min(minIndent, lines[k2].match(/^\s*/)[0].length);
    }
    const closeLineText = lines[b.close];
    const usesTrimIndent = /\.trimIndent\(\)/.test(closeLineText) || /\.trimMargin\(/.test(closeLineText);
    if (minIndent !== Infinity && closeIndent > minIndent && !usesTrimIndent) {
      problems.push(
        `${file}:${b.close + 1}: 原始字符串闭合 """ 缩进(${closeIndent}) 超过内容最小缩进(${minIndent})，且没用 .trimIndent()，Kotlin 编译不过`
      );
      fails++;
    }
  }
}

// 括号配平
function checkBrackets(file, src) {
  const code = stripCode(src);
  const stack = [];
  const pair = { ')': '(', ']': '[', '}': '{' };
  let line = 1;
  for (let i = 0; i < code.length; i++) {
    const c = code[i];
    if (c === '\n') line++;
    if (c === '(' || c === '[' || c === '{') stack.push({ c, line });
    else if (c === ')' || c === ']' || c === '}') {
      const top = stack.pop();
      if (!top || top.c !== pair[c]) {
        problems.push(`${file}:${line}: 括号不配平，遇到 '${c}'，栈顶是 '${top ? top.c : '空'}'（开在 ${top ? top.line : '?'} 行）`);
        fails++;
        return;
      }
    }
  }
  if (stack.length) {
    problems.push(`${file}: ${stack.length} 个括号未闭合，最外层开在 ${stack[0].line} 行 '${stack[0].c}'`);
    fails++;
  }
}

function walk(p, out) {
  const st = fs.statSync(p);
  if (st.isDirectory()) {
    for (const e of fs.readdirSync(p)) walk(path.join(p, e), out);
  } else if (p.endsWith('.kt') || p.endsWith('.kts')) out.push(p);
}

const targets = process.argv.slice(2);
if (!targets.length) { console.log('用法: node kt_scan.js <目录或文件...>'); process.exit(2); }
const files = [];
for (const t of targets) walk(t, files);

for (const f of files) {
  const src = fs.readFileSync(f, 'utf8');
  const rel = f.replace(/^.*\/app\//, 'app/');
  checkRawStrings(rel, src);
  checkBrackets(rel, src);
  checkExpressionBodyReturn(rel, src);
}

console.log(`扫描 ${files.length} 个 Kotlin 文件`);
if (fails) {
  console.log(`FAIL ${fails} 处问题：`);
  for (const p of problems) console.log('  ✗ ' + p);
  process.exit(1);
} else {
  console.log('PASS 无确定性问题');
}

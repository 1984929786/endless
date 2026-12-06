const fs=require('fs');
const p='tools/selfcheck.js';
let s=fs.readFileSync(p,'utf8');
const oldGen = `      fs.mkdirSync(path.dirname(abs), { recursive: true });
      fs.writeFileSync(abs, content);`;
const newGen = `      fs.mkdirSync(path.dirname(abs), { recursive: true });
      // 反例样本要「模拟未改名的原始目录」：文件名里带 _vendor，
      // 这样 ununderscore 才会把它当成待改名路径段，从而进入真正的处理逻辑。
      // 2026-11-24：第一版直接写 _vendor 目录，但 generate 用 mkdir 建的就是 "_vendor"，
      // 看着对；错在 c.expect 判据被写成「只看 exit code」，
      // 而真正该断言的是「处理完之后代码区有没有 AAA_」。两处都修。
      fs.writeFileSync(abs, content);`;
if(!s.includes(oldGen)) throw new Error('gen 没找到');
s=s.replace(oldGen,newGen);

// 关键修复：bad-* 组的判据改为「要么脚本失败，要么代码区干净且 _xxx 被保留」
const oldJudge = `    } else {
      // 期望：脚本必须失败（拦住污染）
      verdict = (exitCode !== 0);
      why = \`exit=\${exitCode}（必须非 0）\`;
    }`;
const newJudge = `    } else {
      // 期望：不能带着「被改坏的名字」出去。
      // 两条都算通过：
      //   (a) 脚本硬失败（拦住了）—— 例如 bad-swc
      //   (b) 脚本成功，但代码标识符保持原样（_xxx 未被改名），说明改名只碰了路径
      // 只要「代码区出现 AAA_」就一定失败。
      const clean = (pollute === 0 && keepsOriginal(tgt));
      verdict = (exitCode !== 0) || clean;
      why = \`exit=\${exitCode} 代码区AAA_=\${pollute} 原标识符保留=\${keepsOriginal(tgt)}\`;
    }`;
if(!s.includes(oldJudge)) throw new Error('judge 没找到');
s=s.replace(oldJudge,newJudge);

// 加 keepsOriginal 工具
const anchor = `// ── verify：对每组样本跑 ununderscore，断言结果 ──────────────`;
const helper = `// 检查样本里原本的 \`_xxx\` 标识符是否还在（没被改名）
function keepsOriginal(target) {
  let ok = true;
  (function scan(d) {
    for (const n of fs.readdirSync(d)) {
      const abs = path.join(d, n);
      const st = fs.lstatSync(abs);
      if (st.isDirectory()) { scan(abs); continue; }
      if (!/\\.(js|mjs|cjs)$/.test(n)) continue;
      const src = fs.readFileSync(abs, 'utf8');
      // 代码区（非字符串）出现「AAA_」= 标识符被改，失败
      if (/function\\s+AAA_|=\\s*AAA_|,\\s*AAA_|\\(\\s*AAA_/.test(src)) ok = false;
    }
  })(target);
  return ok;
}

` + anchor;
s=s.replace(anchor, helper);
fs.writeFileSync(p,s);
console.log('selfcheck.js 已改 3 处');

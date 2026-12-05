const fs=require('fs');
const p='tools/ununderscore.js';
let s=fs.readFileSync(p,'utf8');

// 在「引用改写完成」之后、「自检一」之前插入保守否决：
// 未被改名的文件里，如果只要出现 AAA_ 开头 token，就说明名字清单反推不完整（或上游已污染），
// 宁可报错交给人看，也不能让包带着污染出去。
const anchor = `console.log('✓ 引用改写完成：扫描 ' + scanned + ' 个文件，改动 ' + changed + ' 个，替换 ' + replaced + ' 处'`;
if(!s.includes(anchor)) throw new Error('anchor 没找到');

const inject = `
// ── 保守否决：未改名的文件里不该出现 AAA_（2026-11-24）────────────────
// 典型事故面：名字清单来自「目录里以 _ 开头的路径段」。
// 如果某个文件里已经有 AAA_ 而后缀名不在清单里（上游就带、或者上一轮只改了一半），
// 那这个名字就永远改不到，而它可能已经被写进引用 → 运行时找不到。
// 这里直接拒绝，并把位置列出来——让别人（或我下次）一眼能看到是什么。
// 白名单：只放过「字符串内部」的 AAA_，因为那才是改名的合法产物。
(function defensivelyReject() {
  const { stringRanges } = require(path.join(__dirname, 'jsstrings.js'));
  const offenders = [];
  (function walk(d) {
    for (const nm of fs.readdirSync(d)) {
      const abs = path.join(d, nm);
      const st = fs.lstatSync(abs);
      if (st.isDirectory()) { walk(abs); continue; }
      if (!/\\.(js|mjs|cjs)$/.test(nm)) continue;
      if (st.size > 8 * 1024 * 1024) continue;
      let src;
      try { src = fs.readFileSync(abs, 'utf8'); } catch (_) { continue; }
      if (!src.includes(PREFIX + '_')) continue;
      let ranges;
      try { ranges = stringRanges(src); } catch (_) { ranges = []; }
      const re = new RegExp('(^|[^A-Za-z0-9_$])' + PREFIX + '_[A-Za-z0-9_$]*', 'g');
      let m;
      while ((m = re.exec(src)) !== null) {
        const pos = m.index + m[1].length;
        if (ranges.some(r => pos >= r.start && pos < r.end)) continue;
        offenders.push(path.relative(root, abs) + ' :: ' + m[0].slice(m[1].length));
        break;
      }
      if (offenders.length > 20) return;
    }
  })(root);
  if (offenders.length) {
    console.log('✗ 未知来源的 AAA_ 出现在代码区（名字清单里没有对应项，无法还原）:');
    for (const o of offenders.slice(0, 15)) console.log('   ' + o);
    process.exit(1);
  }
})();

`;
s=s.replace(anchor, inject + anchor);
fs.writeFileSync(p,s);
console.log('已插入保守否决');

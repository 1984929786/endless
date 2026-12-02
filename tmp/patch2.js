const fs=require('fs');
const p='tools/selfcheck.js';
let s=fs.readFileSync(p,'utf8');

// 1) 用 stringRanges 排除字符串区间
const oldFn = `      } else {
        const re = /(^|[^\\w$])AAA_[A-Za-z0-9_$]*/g;
        let m;
        while ((m = re.exec(src)) !== null) hits++;
      }
    }
  })(target);
  return hits;
}`;
const newFn = `      } else {
        const re = /(^|[^\\w$])AAA_[A-Za-z0-9_$]*/g;
        let m;
        while ((m = re.exec(src)) !== null) hits++;
      }
    }
  })(target);
  return hits;
}

// 代码区（非字符串）里出现的 AAA_ 才算污染。
// 判据必须与 ununderscore 的改写判据同源：都只认「字符串区间之外」。
// 2026-11-24：ok-basic 的 require("./AAA_vendor/lib/b.js") 在字符串里，
// 第一版把他算成污染 → 样例误报 → 说明判据不对。
function countCodeAAA(target) {
  const { stringRanges } = require(path.join(__dirname, 'jsstrings.js'));
  let hits = 0;
  const fileList = [];
  (function scan(d) {
    for (const n of fs.readdirSync(d)) {
      const abs = path.join(d, n);
      const st = fs.lstatSync(abs);
      if (st.isDirectory()) { scan(abs); continue; }
      if (!/\\.(js|mjs|cjs)$/.test(n)) continue;
      const src = fs.readFileSync(abs, 'utf8');
      if (!src.includes('AAA_')) continue;
      let ranges;
      try { ranges = stringRanges(src); } catch (_) { ranges = []; }
      const inStr = (pos) => ranges.some(r => pos >= r.start && pos < r.end);
      const re = /(^|[^\\w$])AAA_[A-Za-z0-9_$]*/g;
      let m;
      let fh = 0;
      while ((m = re.exec(src)) !== null) {
        const pos = m.index + m[1].length;
        if (!inStr(pos)) { hits++; fh++; }
      }
      if (fh) fileList.push(path.relative(target, abs) + ' x' + fh);
    }
  })(target);
  return { hits, fileList };
}`;
if(!s.includes(oldFn)) throw new Error('fn 段没找到');
s=s.replace(oldFn,newFn);

// 2) verify 里改用 countCodeAAA
const oldUse = `    const pollute = assertAnyAAA(tgt, c.name);`;
const newUse = `    const pr = countCodeAAA(tgt);
    const pollute = pr.hits;`;
if(!s.includes(oldUse)) throw new Error('use 段没找到');
s=s.replace(oldUse,newUse);

// 3) 污染时打印明细
const oldWhy = `      if (output) console.log('   输出尾部: ' + output.trim().split('\\n').slice(-4).join(' | '));`;
const newWhy = `      if (pr && pr.fileList.length) console.log('   代码区命中: ' + pr.fileList.join(', '));
      if (output) console.log('   输出尾部: ' + output.trim().split('\\n').slice(-4).join(' | '));`;
if(!s.includes(oldWhy)) throw new Error('why 段没找到');
s=s.replace(oldWhy,newWhy);

fs.writeFileSync(p,s);
console.log('selfcheck.js 已改 3 处');

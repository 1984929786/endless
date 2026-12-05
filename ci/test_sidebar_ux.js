// 会话侧栏可用性检查（2026-12-05，道友：记录多了不知道哪个是哪个）
// 判据只判行为不变量，不钉死排版/文案。
const fs = require('fs');
const path = require('path');
const ROOT = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'ui');
const pages = fs.readFileSync(path.join(ROOT, 'modules', 'pages.js'), 'utf8');
const core = fs.readFileSync(path.join(ROOT, 'modules', 'core.js'), 'utf8');
const html = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
const css = fs.readFileSync(path.join(ROOT, 'app.css'), 'utf8');

let pass = 0, fail = 0;
function ok(name, cond, extra) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + (extra ? '  <- ' + extra : '')); }
}

// ---- 区分「当前会话」 ----
ok('当前会话有视觉标记类', /\.sitem\.on\s*\{/.test(css));
ok('当前会话有左侧亮条', /box-shadow\s*:\s*inset\s+3px/.test(css));

// ---- 区分「进行中」 ----
ok('进行中标记类存在', /\.sitem\.live\s*\{/.test(css));
ok('进行中用到 S.busy', /S\.busy\s*\?/.test(pages));
ok('进行中有文字标签', /进行中/.test(pages));
ok('进行中有点动画', /@keyframes\s+pulse/.test(css));

// ---- 时间可辨 ----
ok('时间带「今天」', /今天\s*'/.test(core) || /'今天 ' *\+/.test(core));
ok('时间带「昨天」', /昨天/.test(core));
ok('更早有日期', /getFullYear\(\)/.test(core));

// ---- 会话多了能找 ----
ok('有搜索框', /id="sesQ"/.test(html));
ok('搜索按标题过滤', /sesQuery/.test(pages) && /indexOf\(q\)/.test(pages));
ok('重绘不丢搜索词', /qi\.value\s*=\s*S\.sesQuery/.test(pages));
ok('搜索只绑一次', /_bound/.test(pages));
ok('没结果有提示', /没找到含/.test(pages));

// ---- 条数可见 ----
ok('显示消息条数', /条/.test(pages) && /it\.count/.test(pages));

// ---- 反向：不能出现双份 .sitem.on 定义（历史坏块） ----
const onRules = (css.match(/\.sitem\.on\s*\{/g) || []).length;
ok('无重复的 .sitem.on 规则', onRules === 1, 'count=' + onRules);

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

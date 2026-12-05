// ci/test_ui_session_list.js —— 会话列表去重 + 顶栏 UI 调整
//
// 2026-12-05 道友实机反馈：
//   ① 左侧只交互了几轮，却列出 3 个「新对话」（同一会话被列多次）
//   ② 顶栏「＋」「✕」字号不同看起来大小不一
//   ③ 顶栏「＋」（新建会话）多余 → 去掉，新会话入口合并到发送区
//   ④ 发送键「↑」换成纸飞机
const fs = require('fs');
const path = require('path');
const R = path.join(__dirname, '..', 'app', 'src', 'main');
const gl = fs.readFileSync(path.join(R, 'java', 'com', 'xundao', 'yongwuzhijing', 'GatewayLauncher.kt'), 'utf8');
const html = fs.readFileSync(path.join(R, 'assets', 'ui', 'index.html'), 'utf8');
const css = fs.readFileSync(path.join(R, 'assets', 'ui', 'app.css'), 'utf8');

let pass = 0, fail = 0;
const ok = (n, c, d) => { if (c) { pass++; console.log('pass ' + n); } else { fail++; console.log('FAIL ' + n + (d ? '  → ' + d : '')); } };

function body(src, sig) {
  const i = src.indexOf(sig);
  if (i < 0) return '';
  let d = 0, j = src.indexOf('{', i);
  const st = j;
  for (; j < src.length; j++) {
    if (src[j] === '{') d++;
    else if (src[j] === '}') { d--; if (d === 0) return src.slice(st, j + 1); }
  }
  return '';
}
const sm = body(gl, 'fun sessionMeta()');

// ① 去重
ok('① 注册表按短 id 去重', /removePrefix\("agent:main:openai:"\)/.test(sm) && /seenShort/.test(sm), '注册表里同短 id 会收两条');
ok('① 目录扫描按短 id 去重', /val known = HashSet\(items\.map \{ shortOf\(it\.second\) \}\)/.test(sm), '目录里 <uuid>.jsonl 与带前缀会各收一次');
ok('① 空壳会话仍被过滤', /if \(cnt <= 0\) continue/.test(sm));

// ②③ 顶栏
ok('③ 顶栏不再有 ＋ 新建会话按钮', !/id="btnNew"/.test(html), 'btnNew 还在');
ok('③ 顶栏仍有关闭 ✕', /id="btnSideClose"/.test(html));
ok('② .icon 统一 line-height/padding', /\.icon\{[^}]*line-height:1/.test(css) && /\.icon\{[^}]*padding:0/.test(css), '符号宽度差异会带偏视觉尺寸');

// ④ 纸飞机
ok('④ 发送键是 SVG 纸飞机', /id="btnSend"[^>]*>\s*<svg/.test(html), '还是文字箭头');
ok('④ 纸飞机用 currentColor（跟随主题）', /id="btnSend"[\s\S]{0,300}fill="currentColor"/.test(html));
ok('④ SVG 有固定尺寸样式', /\.send svg\{[^}]*width:19px/.test(css));

// 新会话入口：发送区要有（不能只是删掉就没地方新建）
ok('③ 发送区提供新对话入口', /id="btnChatNew"/.test(html), '删了 btnNew 但没在发送区补入口');

console.log(fail === 0 ? 'PASS 会话列表去重 + 顶栏 UI 检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

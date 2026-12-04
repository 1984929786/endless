#!/usr/bin/env node
/**
 * md.js 单元测试（2026-12-02）
 *
 * 缘起：道友装机截图，回复里满屏 `**加粗**` 和 `<https://...>` 原样暴露。
 * 根因是渲染走了 esc()，把 Markdown 当纯文本。
 *
 * 这个渲染器是「先转义再替换」，所以额外有一条安全线要守：
 * 模型输出里如果混了 <script>，渲染后绝不能变成真标签。
 */
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const { src: srcDir } = require('./_paths');
const src = fs.readFileSync(srcDir('main', 'assets', 'ui', 'modules', 'md.js'), 'utf8');
const sandbox = { window: {} };
vm.createContext(sandbox);
vm.runInContext(src, sandbox);
const MD = sandbox.window.YWZJ_MD || (sandbox.window.YWZJ_MD = sandbox.window.YWZJ_MD);
if (!MD || typeof MD.md !== 'function') {
  console.log('FAIL  md.js 没有导出 YWZJ_MD.md');
  process.exit(1);
}

let pass = 0, fail = 0;
function chk(name, cond, got) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + (got !== undefined ? '  <- ' + JSON.stringify(got) : '')); }
}

// 1) 粗体
chk('**粗体** → <b>', MD.md('这是**重点**内容').indexOf('<b>重点</b>') >= 0, MD.md('这是**重点**内容'));
// 2) 斜体
chk('*斜体* → <i>', MD.md('一个 *强调* 词').indexOf('<i>强调</i>') >= 0);
// 3) 行内代码
chk('`code` → <code>', MD.md('运行 `npm i`').indexOf('<code>npm i</code>') >= 0);
// 4) 代码块
const cb = MD.md('前\n```js\nlet a = 1;\n```\n后');
chk('```js 代码块 → <pre class="code">', cb.indexOf('<pre class="code">') >= 0 && cb.indexOf('let a = 1;') >= 0, cb);
// 5) 裸 URL（尖括号式）
chk('<https://x.com> → 可点链接', MD.md('见 <https://x.com/a>').indexOf('href="https://x.com/a"') >= 0);
// 6) Markdown 链接
chk('[文字](url) → 链接', MD.md('[点我](https://a.com)').indexOf('href="https://a.com"') >= 0);
// 7) XSS：script 必须被转义
const xss = MD.md('<script>alert(1)</script>');
chk('XSS 防护：<script> 不成为真标签', xss.indexOf('<script>') < 0 && xss.indexOf('&lt;script&gt;') >= 0, xss);
// 8) XSS：javascript: 伪协议不生成链接
const js = MD.md('[点我](javascript:alert(1))');
chk('XSS 防护：javascript: 不生成 <a>', js.indexOf('<a ') < 0, js);
// 9) 列表
const ul = MD.md('- 第一项\n- 第二项');
chk('无序列表 → <ul><li>', ul.indexOf('<ul>') >= 0 && ul.indexOf('<li>第一项</li>') >= 0, ul);
const ol = MD.md('1. 甲\n2. 乙');
chk('有序列表 → <ol><li>', ol.indexOf('<ol>') >= 0 && ol.indexOf('<li>甲</li>') >= 0, ol);
// 10) 标题
chk('## 标题 → .md-h2', MD.md('## 小节').indexOf('md-h2') >= 0);
// 11) 流式半截：未闭合的 ** 不吞字
const half = MD.md('这是**加粗没闭合');
chk('流式未闭合 ** 不丢内容', half.indexOf('加粗没闭合') >= 0, half);
// 12) 流式半截：未闭合代码块也能出内容
const halfCode = MD.md('```py\nprint(1)');
chk('流式未闭合 ``` 仍显示代码', halfCode.indexOf('print(1)') >= 0, halfCode);
// 13) 普通换行保留（由 CSS pre-wrap 处理，不转 <br>）
chk('不把单换行转成 <br>', MD.md('a\nb').indexOf('<br>') < 0);
// 14) 纯文本化
chk('plain() 去标记', MD.plain('## 标题 **粗** [x](u)').indexOf('**') < 0, MD.plain('## 标题 **粗** [x](u)'));
// 15) 空输入
chk('空输入返回空串', MD.md('') === '' && MD.md(null) === '');

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

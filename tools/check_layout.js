#!/usr/bin/env node
/**
 * 2026-12-02 界面布局回归断言
 *
 * 缘起：道友装机后截图显示回复文字横向溢出屏幕（"像电脑界面"）。
 * 上一轮修竖排时我用了 min-width:min-content —— 它挡住了"被压成一个字宽"，
 * 却引入了反面问题：长英文 word / 代码行让 min-content 变很大，气泡被顶出屏幕。
 *
 * 这里把"气泡永不超出容器"拆成可自动检查的几条：
 *   1. 消息链上每一层都有 max-width:100%（或等效），不许无上限
 *   2. 气泡必须有 overflow-wrap:anywhere 或 word-break:break-word（长单词要能断）
 *   3. 气泡不许再用 min-width:min-content（那正是溢出元凶）
 *   4. viewport 必须是 device-width（不是固定宽）
 *   5. 「网」按钮已移除，检索回执默认不渲染
 *
 * 这类「我肉眼看不出来的 CSS 缺陷」必须变成断言，否则下次还会犯。
 */
'use strict';

const fs = require('fs');
const path = require('path');

const ROOT = process.argv[2] || path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'ui');
const css = fs.readFileSync(path.join(ROOT, 'app.css'), 'utf8');
const html = fs.readFileSync(path.join(ROOT, 'index.html'), 'utf8');
const chat = fs.readFileSync(path.join(ROOT, 'modules', 'chat.js'), 'utf8');

let pass = 0, fail = 0;
function chk(name, cond, extra) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + (extra ? '  <- ' + extra : '')); }
}

/** 取某个选择器的完整规则体（简单实现：从选择器开头匹配到配对的 }） */
function rule(sel) {
  const i = css.indexOf(sel + '{');
  if (i < 0) return '';
  let depth = 0, j = i + sel.length;
  for (; j < css.length; j++) {
    if (css[j] === '{') depth++;
    else if (css[j] === '}') { depth--; if (depth === 0) break; }
  }
  return css.slice(i, j + 1);
}

// 1) 消息链逐层有宽度上限
const mline = rule('.mline');
chk('.mline 有 max-width:100% 与 overflow:hidden',
  /max-width:\s*100%/.test(mline) && /overflow:\s*hidden/.test(mline), mline.slice(0, 120));

const bd = rule('.bd');
chk('.bd 是 flex:0 1 auto + min-width:0（允许收缩到容器内）',
  /flex:\s*0\s+1\s+auto/.test(bd) && /min-width:\s*0/.test(bd), bd.slice(0, 120));

const bub = rule('.bub');
chk('.bub 有 max-width:100%', /max-width:\s*100%/.test(bub), bub.slice(0, 160));

// 2) 长单词必须可断
chk('.bub 有 overflow-wrap:anywhere 或 word-break:break-word',
  /overflow-wrap:\s*anywhere/.test(bub) || /word-break:\s*break-word/.test(bub), bub.slice(0, 200));

// 3) 回归：不许再用 min-width:min-content（上一轮的溢出元凶）
chk('.bub 不再使用 min-width:min-content',
  !/min-width:\s*min-content/.test(bub), '这行会让长单词把气泡顶出屏幕');

// 4) viewport
const vp = (html.match(/<meta[^>]*name=["']viewport["'][^>]*>/) || [''])[0];
chk('viewport 为 device-width', /width=device-width/.test(vp), vp);

// 5) 「网」按钮已移除；检索回执默认不渲染
chk('index.html 里没有 btnWeb', html.indexOf('btnWeb') < 0);
chk('chat.js 不再绑定 btnWeb', chat.indexOf("$('#btnWeb')") < 0);
chk('检索回执由 S.showSearch 控制（默认 false）', /S\.showSearch\s*&&/.test(chat));

// 6) 发送不再同步查 gateway.status（卡顿根因）
const sendBody = (() => {
  const i = chat.indexOf('function send()');
  if (i < 0) return '';
  let d = 0, j = chat.indexOf('{', i);
  for (; j < chat.length; j++) {
    if (chat[j] === '{') d++;
    else if (chat[j] === '}') { d--; if (d === 0) break; }
  }
  return chat.slice(i, j + 1);
})();
chk('send() 里不再同步调 gateway.status', sendBody.indexOf("'gateway', 'status'") < 0);
chk('send() 走 sendAsync（异步派发）', sendBody.indexOf("'sendAsync'") >= 0);

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

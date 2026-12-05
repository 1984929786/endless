#!/usr/bin/env node
/**
 * steps.js 单元测试（2026-12-02）
 *
 * 缘起：道友问「它是不是不会调用工具」。实测网关把工具调用以正文
 * `（正在执行：web_search）\n` 发出来，App 当普通文字显示 → 用户看到一堆括号。
 * steps.js 负责把它剥成过程行。
 *
 * 红基线必须留：这个文件在接入前，正文里是「（正在执行：web_search）」原样可见；
 * 接入后同一份数据应当只剩正文 + steps。
 */
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const p = path.join(__dirname, '..', 'app/src/main/assets/ui/modules/steps.js');
const sandbox = { window: {} };
vm.createContext(sandbox);
vm.runInContext(fs.readFileSync(p, 'utf8'), sandbox);
const S = sandbox.window.YWZJ_STEPS;
if (!S || typeof S.split !== 'function') { console.log('FAIL steps.js 未导出 YWZJ_STEPS.split'); process.exit(1); }

let pass = 0, fail = 0;
function chk(n, c, g) { if (c) { pass++; console.log('PASS  ' + n); } else { fail++; console.log('FAIL  ' + n + (g !== undefined ? '  <- ' + JSON.stringify(g) : '')); } }

// 真实抓到的网关流（2026-12-02 实测）
const REAL = '（正在执行：web_search）\n（正在执行：session_status）\n\nweb 的结果是……';
let r = S.split(REAL);
chk('真实报文：正文剥净', r.text.indexOf('正在执行') < 0, r.text);
chk('真实报文：正文保留答案', r.text.indexOf('web 的结果是') >= 0, r.text);
chk('真实报文：出 2 条过程行', r.steps.length === 2, r.steps);
chk('真实报文：过程行有 tool 名', r.steps[0].name === 'web_search', r.steps[0]);

// 开始 + 完成 合并成一条
r = S.split('（正在执行：web_search）\n（已完成：web_search）\n答案');
chk('开始+完成合并为一条', r.steps.length === 1, r.steps);
chk('合并后 done=true', r.steps[0] && r.steps[0].done === true, r.steps[0]);

// 半截行不能吞（流式打字）
r = S.split('答案在前\n（正在执行：web_se');
chk('半截过程行保留在正文', r.text.indexOf('web_se') >= 0, r.text);

// 正文里正常提到括号不该被误伤
r = S.split('这个函数（正在执行：print）会打印');
chk('正文中非整行的括号不误伤', r.text.indexOf('这个函数') >= 0 && r.steps.length === 0, r);

// 搜索结果
r = S.split('（工具 web_search 返回 5 条）\n答案');
chk('工具返回行变过程行', r.steps.length === 1 && r.steps[0].done, r);

// 失败标红
r = S.split('（已完成：web_search 失败）\n答案');
chk('失败过程行 err=true', r.steps.length === 1 && r.steps[0].err === true, r);

// 空 / null
chk('空输入安全', S.split('').text === '' && S.split(null).text === '');
chk('没有过程行时正文不变', S.split('纯文本回复').text === '纯文本回复' && S.split('纯文本回复').steps.length === 0);

// 多余空行压缩
r = S.split('A\n（正在执行：x）\n\n\nB');
chk('剥行后空行不超过 2 个', !/\n{3,}/.test(r.text), r.text);

// ---- 2026-12-03 结构化标记 ----
r = S.split('<<WZJ:tool|exec>>');
chk('开始标记 → 1 条工具行', r.steps.length === 1 && r.steps[0].name === 'exec', r);
chk('开始标记 → 未完成', r.steps[0].done === false && r.steps[0].tool === true, r);
chk('开始标记 → 正文不残留', r.text.indexOf('WZJ') < 0, r.text);

r = S.split('<<WZJ:tool|exec>><<WZJ:tool_done|exec>>');
chk('始末标记合并为一条', r.steps.length === 1 && r.steps[0].done === true, r);

r = S.split('<<WZJ:tool|exec>><<WZJ:tool_done|exec>><<WZJ:tool|write>>');
chk('两个工具 → 2 条', r.steps.length === 2 && r.steps[1].name === 'write', r);
chk('一完成一未完成', r.steps[0].done === true && r.steps[1].done === false, r);

r = S.split('<<WZJ:tool|exec>><<WZJ:tool_done|exec>><<WZJ:text>>这是正文');
chk('正文标记后内容保留', r.text.indexOf('这是正文') >= 0, r.text);
chk('正文不含标记', r.text.indexOf('<<WZJ') < 0, r.text);
// 2026-12-05 回归：DONE_RE 不加 ^ 锚点时会吃到偏移 17 处的 done 标记，
//   把 `:tool_done|exec>>` 这种碎片留进正文（道友实测：工具行一闪就没了）。
chk('正文不含 done 碎片', r.text.indexOf(':tool_done|') < 0, r.text);
chk('正文不含 tool 碎片', r.text.indexOf('tool|') < 0, r.text);

// 流式累积帧逐帧重放（网关真实顺序）
(function () {
  var frames = ['<<WZJ:tool|exec>>',
    '<<WZJ:tool|exec>><<WZJ:text>>工作',
    '<<WZJ:tool|exec>><<WZJ:tool_done|exec>>',
    '<<WZJ:tool|exec>><<WZJ:tool_done|exec>><<WZJ:text>>工作区有'];
  var bad = [];
  frames.forEach(function (f, i) {
    var q = S.split(f);
    if (q.text.indexOf('tool_done|') >= 0 || q.text.indexOf('tool|') >= 0) bad.push('frame' + i + ':' + q.text);
  });
  chk('流式逐帧都不漏标记碎片', bad.length === 0, bad.join(' / '));
})();

r = S.split('<<WZJ:to');
chk('半截标记不被吞掉', r.text.length > 0, r.text);

r = S.split('a << b 且 c >> d');
chk('普通尖括号不误伤', r.text.indexOf('a << b') >= 0, r.text);

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

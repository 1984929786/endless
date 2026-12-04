// 真跑 UI 模块：在假 DOM 里加载 core.js + pages.js，调 openEdit('') / setKind('api')，
// 任何 ReferenceError / TypeError 都会被抓到。
// 教训：2026-11-30 删了一行 var list，肉眼看不见，装机才炸成 Script error.
const fs = require('fs');
const path = require('path');
const vm = require('vm');
const { srcRel } = require('./_paths');

const UI = process.argv[2] || srcRel('main/assets/ui');

// ---- 极简 DOM ----
function makeEl(id) {
  return {
    id, textContent: '', innerHTML: '', value: '', hidden: false, placeholder: '',
    style: {}, dataset: {},
    classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
    addEventListener() {}, appendChild() {}, remove() {},
    getAttribute(k) { return this.dataset[k] || null; },
    setAttribute(k, v) { this.dataset[k] = v; },
    querySelector() { return null; },
    querySelectorAll() { return []; },
  };
}
const els = new Map();
// 2026-12-01 修：原来用选择器做 key，`#fKey` 和 `fKey` 会变成两个不同对象，
// 真浏览器里是同一个元素 —— 假 DOM 不等价会掩盖 bug。现在统一归一化成 id。
function normKey(sel) {
  return String(sel || '').replace(/^[#.\s]+/, '').split(/[\s>]/)[0];
}
function getEl(sel) {
  const k = normKey(sel);
  if (!els.has(k)) els.set(k, makeEl(k));
  return els.get(k);
}
const doc = {
  getElementById: id => getEl(id),
  querySelector: sel => getEl(sel),
  querySelectorAll: () => [],
  createElement: () => makeEl('tmp'),
  body: { appendChild() {} },
  addEventListener() {},
};

const calls = [];
const sandbox = {
  console, setTimeout, clearTimeout, setInterval, clearInterval,
  document: doc,
  window: {},
  JSON, Math, Date, String, Number, Object, Array, RegExp, Error, Promise,
};
sandbox.window.Native = {
  invoke(domain, action, args) {
    calls.push(domain + '.' + action);
    if (domain === 'brain' && action === 'presets') {
      return JSON.stringify({ ok: true, items: [
        { id: 'deepseek', name: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', auth: 'sk-',
          models: [{ id: 'deepseek-chat', name: 'DeepSeek Chat' }] },
      ] });
    }
    return JSON.stringify({ ok: true });
  },
};
sandbox.window.document = doc;
sandbox.globalThis = sandbox;
vm.createContext(sandbox);

function load(f) {
  const code = fs.readFileSync(path.join(UI, f), 'utf8');
  try {
    vm.runInContext(code, sandbox, { filename: f });
    console.log('LOAD OK  ' + f);
  } catch (e) {
    console.log('LOAD FAIL ' + f + ' → ' + e.name + ': ' + e.message);
    process.exit(1);
  }
}

load('modules/core.js');
load('modules/pages.js');
load('modules/chat.js');

const Y = sandbox.window.YWZJ;
if (!Y || !Y.pages) { console.log('FAIL: YWZJ.pages 未导出'); process.exit(1); }

function tryCall(name, fn) {
  try { fn(); console.log('RUN OK   ' + name); return true; }
  catch (e) { console.log('RUN FAIL ' + name + ' → ' + e.name + ': ' + e.message); return false; }
}

let ok = true;
// 1. 打开添加页（新建）—— 这一条会暴露 renderPresets 的 bug
ok = tryCall("openEdit('')", () => Y.pages.openEdit('')) && ok;
// 2. 选 API 类型
ok = tryCall("setKind('api')", () => Y.pages.setKind('api')) && ok;
// 3. 选本机类型
ok = tryCall("setKind('local')", () => Y.pages.setKind('local')) && ok;

// 4. API Key 可见性开关（点 👁 要能真切 input.type，且不抛）
ok = tryCall("showKey 切换", () => {
  Y.pages.openEdit('');
  Y.pages.setKind('api');
  const inp = doc.getElementById('fKey');
  const before = inp.type;
  Y.pages.toggleKey();
  if (inp.type === before) throw new Error('type 没变化：' + before + ' → ' + inp.type);
  Y.pages.toggleKey();
  if (inp.type !== before) throw new Error('再切一次没回原状：' + inp.type);
}) && ok;

// 5. key 回显提示：填了 12 个字符后必须显示字数
ok = tryCall("keyHint 字数回显", () => {
  const inp = doc.getElementById('fKey');
  inp.value = 'sk-abcdef123456';
  Y.pages.keyHint();
  const h = doc.getElementById('keyHint').textContent || '';
  if (!h.includes('15')) throw new Error('字数没显示，得到: ' + h);
}) && ok;

console.log('backend calls: ' + calls.join(', '));

// 6. 回归断言：网关返回空流时，气泡绝不能是白图（必须带 err）
// 起因：2026-12-01 用户发四条消息全是空气泡，看不出任何原因。
ok = tryCall('空流必须出错误提示', () => {
  const msgHtml = sandbox.window.YWZJ.chat && sandbox.window.YWZJ.chat.msgHtml;
  if (!msgHtml) throw new Error('msgHtml 未导出，无法断言');
  const h1 = msgHtml({ role: 'agent', text: '', err: '网关返回了空回复' }, false);
  if (!h1.includes('网关返回了空回复')) throw new Error('空回复没显示错误: ' + h1);
  const h2 = msgHtml({ role: 'agent', text: '', err: '', streaming: false }, false);
  if (!h2.includes('err') && h2.includes('<div class="bub"></div>')) throw new Error('无 err 且无文本时仍会渲染成空气泡');
}) && ok;
if (!calls.some(c => c === 'brain.presets')) { console.log('FAIL: 没调到 brain.presets'); ok = false; }
console.log(ok ? 'PASS 界面函数全部可执行' : 'FAIL 有函数抛异常');
process.exit(ok ? 0 : 1);

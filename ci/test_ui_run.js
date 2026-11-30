// 真跑 UI 模块：在假 DOM 里加载 core.js + pages.js，调 openEdit('') / setKind('api')，
// 任何 ReferenceError / TypeError 都会被抓到。
// 教训：2026-11-30 删了一行 var list，肉眼看不见，装机才炸成 Script error.
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const UI = process.argv[2] || 'app/src/main/assets/ui';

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
function getEl(sel) {
  if (!els.has(sel)) els.set(sel, makeEl(sel));
  return els.get(sel);
}
const doc = {
  getElementById: id => getEl('#' + id),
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

console.log('backend calls: ' + calls.join(', '));
if (!calls.some(c => c === 'brain.presets')) { console.log('FAIL: 没调到 brain.presets'); ok = false; }
console.log(ok ? 'PASS 界面函数全部可执行' : 'FAIL 有函数抛异常');
process.exit(ok ? 0 : 1);

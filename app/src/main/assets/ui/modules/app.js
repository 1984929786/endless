/**
 * app.js — 启动编排
 *  1) 拉取脑列表 + 会话列表
 *  2) 绑定输入/页面/悬浮球
 *  3) 网关状态轮询（3 秒 / 启动中 1.2 秒）
 *  4) 原生桥不可用时给出明确提示（不在 App 内打开时的兜底）
 */
(function () {
  'use strict';
  var Y = window.YWZJ, C = Y.core, S = Y.state;

  function loadBrain() {
    var r = C.call('brain', 'list', {});
    if (!r.ok) return;
    var act = r.active || {};
    var prov = null;
    (r.providers || []).forEach(function (p) { if (p.id === act.id) prov = p; });
    S.brain = {
      id: act.id || '',
      name: prov ? prov.name : '',
      model: act.model || '',
      cap: prov ? prov.cap : ''
    };
  }

  function pollGw() {
    var r = C.call('gateway', 'status', {});
    if (r.ok) {
      S.gw = r;
      var txt = C.$('#statusText'), dot = C.$('#dot');
      if (r.running) {
        dot.className = 'dot on';
        txt.textContent = '就绪' + (S.brain.model ? ' · ' + S.brain.model : '');
      } else if (r.starting) {
        dot.className = 'dot wait';
        txt.textContent = '启动中…';
      } else {
        dot.className = 'dot off';
        txt.textContent = r.err ? '未运行' : '未运行 · 点设置启动';
      }
    } else {
      C.$('#dot').className = 'dot off';
      C.$('#statusText').textContent = '桥异常';
    }
    setTimeout(pollGw, (S.gw.starting) ? 1200 : 3000);
  }

  /** 全局异常面板：任何 JS 错误直接显示到屏幕上，白屏/点不动时能看到原因 */
  function showFatal(msg) {
    try {
      var d = document.getElementById('fatalBox');
      if (!d) {
        d = document.createElement('div');
        d.id = 'fatalBox';
        d.style.cssText = 'position:fixed;left:0;right:0;bottom:0;z-index:99999;max-height:42vh;overflow:auto;' +
          'background:rgba(120,20,20,.97);color:#fff;font:11px/1.5 monospace;padding:8px 10px;' +
          'white-space:pre-wrap;word-break:break-all;border-top:2px solid #ff6b6b';
        (document.body || document.documentElement).appendChild(d);
      }
      d.textContent += msg + '\n';
      d.scrollTop = d.scrollHeight;
    } catch (e) { }
  }
  window.addEventListener('error', function (e) {
    showFatal('[ERROR] ' + (e.message || '') + '\n  @ ' + (e.filename || '').split('/').pop() + ':' + (e.lineno || ''));
  });
  window.addEventListener('unhandledrejection', function (e) {
    showFatal('[PROMISE] ' + ((e.reason && (e.reason.message || e.reason)) || ''));
  });

  function step(name, fn) {
    try { fn(); hud('ok:' + name); } catch (e) { showFatal('[INIT ' + name + '] ' + (e && e.message ? e.message : e)); }
  }

  /** 自检 HUD：把关键状态写到「永无止境」标题旁，方便截图定位 */
  var hudFlags = [];
  function hud(s) {
    hudFlags.push(s);
    try {
      var h = document.querySelector('#viewChat .hdr h1');
      if (h) h.textContent = '永无止境 · ' + hudFlags.slice(-3).join(',');
    } catch (e) { }
  }

  function boot() {
    hud('boot');
    var bridgeOK = C.hasNative();
    hud(bridgeOK ? 'bridge' : 'NO-BRIDGE');
    if (!bridgeOK) {
      C.toast('原生桥不可用：无法启动网关', 6000);
      C.$('#statusText').textContent = '原生桥缺失';
      C.$('#dot').className = 'dot off';
      showFatal('[INIT] window.Native 缺失，桥未注入。按钮/悬浮球不可用。');
    }
    // 记住上次会话
    try {
      var last = localStorage.getItem('ywzj_last_session');
      if (last) S.sessionId = last;
    } catch (e) { }

    // 每一步独立，一步失败不影响其余（按钮必须绑上）
    step('brain', loadBrain);
    step('chat', function () { Y.chat.init(); });
    step('pages', function () { Y.pages.init(); });
    step('orb', function () { Y.orb.init(); });
    step('session', function () { Y.chat.loadSession(S.sessionId); });
    if (bridgeOK) step('poll', pollGw);

    setInterval(function () {
      try {
        var r = C.call('gateway', 'status', {});
        if (r.ok) { S.gw.running = r.running; S.gw.starting = r.starting; }
      } catch (e) { }
    }, 2500);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
  else boot();
})();

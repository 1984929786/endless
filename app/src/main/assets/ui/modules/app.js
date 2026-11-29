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
  if (!C.hasNative()) return;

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

  function boot() {
    if (!C.hasNative()) {
      C.toast('原生桥不可用：无法启动网关', 6000);
      C.$('#statusText').textContent = '原生桥缺失';
      C.$('#dot').className = 'dot off';
      return;
    }
    // 记住上次会话
    try {
      var last = localStorage.getItem('ywzj_last_session');
      if (last) S.sessionId = last;
    } catch (e) { }

    loadBrain();
    Y.chat.init();
    Y.pages.init();
    Y.orb.init();
    Y.chat.loadSession(S.sessionId);
    pollGw();

    // 状态变化刷新悬浮球配色
    setInterval(function () {
      var r = C.call('gateway', 'status', {});
      if (r.ok) { S.gw.running = r.running; S.gw.starting = r.starting; }
    }, 2500);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
  else boot();
})();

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
      // 2026-12-05：顶栏改成三盏灯（网关 / 模型 / HTTP）。
      // 三件事互不重叠：网关=进程在不在；模型=大脑选了没；HTTP=本机端口真能通。
      refreshPills(r);
    } else {
      setPill('pillGw', 'off');
      setPill('pillModel', 'off');
      setPill('pillHttp', 'off');
    }
    // 2026-12-24 S129：底部「网关未运行」条以前只在打开会话列表时重绘（renderGwBar），
    // 网关后来起来了那条提醒还挂着 → 顶栏三盏绿灯和底部红字同时出现。每轮用同一份 status 同步。
    try {
      var gb = document.getElementById('gwbar');
      if (gb) {
        if (!r.ok || !r.running) {
          gb.textContent = '网关未运行' + (r && r.err ? '：' + r.err : '');
          gb.classList.add('on');
        } else {
          gb.textContent = '';
          gb.classList.remove('on');
        }
      }
    } catch (e) {}
    setTimeout(pollGw, (S.gw && S.gw.starting) ? 1200 : 3000);
  }

  /** 灯状态只有四种：on / busy / idle / off。
   *  idle = 未知（网关没起来，根本无法判定）。不能用 busy，busy 会被读成「正在启动」。 */
  function setPill(id, state) {
    var el = C.$('#' + id);
    if (!el) return;
    el.classList.remove('on', 'busy', 'idle', 'off');
    el.classList.add(state);
  }
  // 2026-12-05：pages.js 里也有一套状态刷新（refreshStatus），它只能调到这里。
  // 不挂到 Y 上的话，pages.js 里的调用是 undefined —— 运行时报错，但静态检查看不出来。
  Y.setPill = setPill;

  /**
   * 刷新三盏灯。判据分开，不合并：
   *  网关 → r.running / r.starting（原生侧只查进程活不活，不问模型）
   *  模型 → S.brain.id 有没有值（网关活着但没选模型时，这盏该红）
   *  HTTP → r.http。网关进程在但端口不应答时，只有这盏红，能直接指向“运行时挂了”而不是“没开网关”
   */
  function refreshPills(r) {
    setPill('pillGw', r.running ? 'on' : (r.starting ? 'busy' : 'off'));
    // 模型：选了才绿；网关活着却没选 → 红（真问题）；网关死了 → 灰（无法判定，不是错）
    var hasBrain = !!(S.brain && S.brain.id);
    setPill('pillModel', hasBrain ? 'on' : (r.running ? 'off' : 'idle'));
    // HTTP：网关活者才能探。网关没起来时是灰（未知），不能冒充橙（启动中）。
    if (!r.running) setPill('pillHttp', 'idle');
    else setPill('pillHttp', r.http === false ? 'off' : 'on');
  }
  Y.refreshPills = refreshPills;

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
    try { fn(); } catch (e) { showFatal('[INIT ' + name + '] ' + (e && e.message ? e.message : e)); }
  }

  function boot() {
    var bridgeOK = C.hasNative();
    if (!bridgeOK) {
      C.toast('原生桥不可用：无法启动网关', 6000);
      setPill('pillGw', 'off');
      setPill('pillModel', 'off');
      setPill('pillHttp', 'off');
      showFatal('[INIT] window.Native 缺失，桥未注入。按钮/悬浮球不可用。');
    }
    // 记住上次会话（2026-12-05：改用 core 里的统一键，旧键兼容迁移）
    try {
      var last = C.getSessionId();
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

/* 永无止境 — 前端入口 v5（模块化 + .txt 规避 aapt2）
 * 模块加载顺序：bridge → core → dom → chat → sessions → pages → init
 * 模块文件以 .txt 后缀存放，避免 aapt2 当作 XML 解析
 */
(function () {
  'use strict';

  // 模块列表（实际文件名为 *.txt，通过 fetch 加载后 eval 执行）
  var modules = [
    'modules/bridge.js.txt',
    'modules/core.js.txt',
    'modules/dom.js.txt',
    'modules/chat.js.txt',
    'modules/sessions.js.txt',
    'modules/pages.js.txt'
  ];

  var loaded = 0;
  function next() {
    loaded++;
    if (loaded < modules.length) load(modules[loaded]);
  }

  function load(src) {
    fetch(src).then(function (r) { return r.text(); }).then(function (code) {
      try { (0, eval)(code); } catch (e) { console.error('[YWZJ] 模块执行失败: ' + src, e); }
      next();
    }).catch(function () { console.error('[YWZJ] 模块加载失败: ' + src); next(); });
  }

  // 启动加载
  load(modules[0]);

  // ========== Boot ==========
  window.YWZJ = window.YWZJ || {};

  function setBoot(text, pct) {
    var bootStatus = document.getElementById('bootStatus');
    var bootBar = document.getElementById('bootBar');
    if (!bootStatus || !bootBar) return;
    bootStatus.textContent = text || '';
    if (pct == null || pct <= 0) {
      bootBar.style.width = '100%';
      bootBar.classList.add('indeterminate');
    } else {
      bootBar.classList.remove('indeterminate');
      bootBar.style.width = pct + '%';
    }
  }

  function boot() {
    setBoot('正在准备…', 30);
    window.YWZJ.bridge.call('status').then(function (s) {
      s = String(s || '');
      if (s === 'agent') {
        window.YWZJ.core.state.agentReady = true;
        setBoot('已连接', 100);
        setTimeout(function () { enterMain(true); }, 300);
      } else {
        setBoot('界面就绪', 100);
        setTimeout(function () { enterMain(false); }, 300);
      }
    }).catch(function (e) {
      setBoot('连接失败：' + (e && e.message ? e.message : String(e)), 0);
      var bootBar = document.getElementById('bootBar');
      if (bootBar) bootBar.classList.remove('indeterminate');
      var bootRetry = document.getElementById('bootRetry');
      if (bootRetry) bootRetry.classList.remove('hidden');
    });
  }

  document.getElementById('bootSkip').onclick = function () {
    setBoot('已跳过', 100);
    enterMain(false);
  };

  document.getElementById('bootRetry').onclick = function () {
    var bootRetry = document.getElementById('bootRetry');
    var bootSkip = document.getElementById('bootSkip');
    if (bootRetry) bootRetry.classList.add('hidden');
    setBoot('重试中…', 20);
    window.YWZJ.bridge.call('bootstrap').then(function () { return window.YWZJ.bridge.call('status'); })
      .then(function (s) {
        window.YWZJ.core.state.agentReady = (String(s) === 'agent');
        setBoot(window.YWZJ.core.state.agentReady ? '已连接' : '界面就绪', 100);
        setTimeout(function () { enterMain(window.YWZJ.core.state.agentReady); }, 300);
      })
      .catch(function (e) {
        setBoot('重试失败：' + (e && e.message ? e.message : String(e)), 0);
        var bootBar = document.getElementById('bootBar');
        if (bootBar) bootBar.classList.add('indeterminate');
        if (bootSkip) bootSkip.classList.add('hidden');
      });
  };

  function enterMain(ready) {
    document.getElementById('boot').classList.remove('active');
    document.getElementById('main').classList.add('active');
    window.YWZJ.core.state.agentReady = !!ready;
    if (ready) {
      window.YWZJ.chat.setBadge('已连接 · StepFun');
    } else {
      window.YWZJ.chat.setBadge('未连接');
    }
    window.YWZJ.chat.renderSuggestions();
  }

  // ========== 输入事件 ==========
  window.addEventListener('DOMContentLoaded', function () {
    // 等最后一个模块加载完
    if (loaded < modules.length) {
      var check = setInterval(function () {
        if (loaded >= modules.length) { clearInterval(check); initInput(); boot(); }
      }, 50);
    } else {
      initInput();
      boot();
    }
  });

  function initInput() {
    var inputEl = document.getElementById('input');
    var sendBtn = document.getElementById('btnSend');
    if (!inputEl || !sendBtn) return;

    inputEl.addEventListener('input', window.YWZJ.chat.autoGrow);
    inputEl.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); window.YWZJ.chat.send(); }
    });
    sendBtn.onclick = window.YWZJ.chat.send;
    window.YWZJ.chat.autoGrow();
  }
}());

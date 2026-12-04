/**
 * core.js — 原生桥 + 状态 + 小工具
 * 所有原生调用走 window.Native.invoke(domain, action, argsJson) → {ok, ...}
 */
(function () {
  'use strict';
  var Y = window.YWZJ = window.YWZJ || {};

  // ---------- 原生通道 ----------
  function hasNative() { return !!(window.Native && window.Native.invoke); }

  function call(domain, action, args) {
    try {
      var raw = window.Native.invoke(domain, action, JSON.stringify(args || {}));
      var o = typeof raw === 'string' ? JSON.parse(raw) : raw;
      return o || { ok: false, err: '空返回' };
    } catch (e) {
      return { ok: false, err: '桥调用异常: ' + (e && e.message ? e.message : e) };
    }
  }

  // ---------- 状态 ----------
  var S = Y.state = {
    sessionId: 'main',
    title: '',
    messages: [],          // {role, text, rsn, err}
    busy: false,
    streamId: null,
    gw: { running: false, starting: false, port: 0, runningSeen: false },
    brain: { id: '', name: '', model: '', cap: '' },
    strategy: 'auto',
    // 2026-12-02：联网检索默认开（按钮已移除，用户在设置里可以关）。
    web: true,
    // 检索来源默认隐藏；调试时可临时置 true 查看
    showSearch: false
  };

  var listeners = {};
  function on(ev, fn) { (listeners[ev] = listeners[ev] || []).push(fn); }
  function emit(ev, data) { (listeners[ev] || []).forEach(function (f) { try { f(data); } catch (e) { console.error(e); } }); }

  // ---------- 工具 ----------
  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }
  function $(sel) { return document.querySelector(sel); }
  function $all(sel) { return Array.prototype.slice.call(document.querySelectorAll(sel)); }
  function toast(msg, ms) {
    var old = document.querySelector('.toast');
    if (old) old.remove();
    var t = document.createElement('div');
    t.className = 'toast';
    t.textContent = msg;
    document.body.appendChild(t);
    setTimeout(function () { t.remove(); }, ms || 2200);
  }
  function copy(txt) {
    try {
      var ta = document.createElement('textarea');
      ta.value = txt; ta.style.position = 'fixed'; ta.style.opacity = '0';
      document.body.appendChild(ta); ta.select();
      document.execCommand('copy'); ta.remove();
      return true;
    } catch (e) { return false; }
  }
  function now() { return Date.now(); }
  function fmtTime(ts) {
    var d = new Date(ts);
    var today = new Date();
    var same = d.toDateString() === today.toDateString();
    function p(n) { return n < 10 ? '0' + n : '' + n; }
    return (same ? '' : (d.getMonth() + 1) + '/' + d.getDate() + ' ') + p(d.getHours()) + ':' + p(d.getMinutes());
  }

  Y.core = {
    call: call, hasNative: hasNative, on: on, emit: emit,
    esc: esc, $: $, $all: $all, toast: toast, copy: copy, now: now, fmtTime: fmtTime
  };
})();

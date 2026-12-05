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
  // 2026-12-05 修「为什么一直自动新开会话」+「日志里显示这么少」：
  // 这两个是同一个病根 —— sessionId 只活在内存里。
  // WebView 一刷新 / 切页回来 / 任何重载，S.sessionId 就回落到写死的 'main'，
  // 若 'main' 那边没有记录，原生侧就分配一个新 id → 界面看着像「自动新开会话」。
  // 更坑的是：每换一个 sessionId，会话就写进**另一个 jsonl 文件**，
  // 于是道友交互了好几轮，日志里却只剩最后一轮 —— 不是没记，是散在多个文件里。
  //
  // 修法：会话号落 localStorage（原生桥可用时同时问一次原生，取更权威的）。
  // 铁律：**只有用户点「新对话」才允许换会话**，其余任何路径都必须复用已存的会话号。
  var LS_SID = 'ywzj.sessionId';
  function lsGet(k) { try { return window.localStorage.getItem(k) || ''; } catch (e) { return ''; } }
  function lsSet(k, v) { try { window.localStorage.setItem(k, v); } catch (e) {} }

  var S = Y.state = {
    sessionId: lsGet(LS_SID) || 'main',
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
    // 2026-12-05（道友：只显示时间，分不清哪个是哪天的）：
    //   改成相对日期的说法 —— 今天只看时间，昨天只说昨天，更早带年月。
    var d = new Date(ts);
    var now = new Date();
    var p2 = function (n) { return n < 10 ? '0' + n : '' + n; };
    var hm = p2(d.getHours()) + ':' + p2(d.getMinutes());
    var day0 = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    var t = d.getTime();
    var diffDay = Math.floor((day0 - new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()) / 86400000);
    if (diffDay <= 0) return '今天 ' + hm;
    if (diffDay === 1) return '昨天 ' + hm;
    if (diffDay < 7) return diffDay + ' 天前 ' + hm;
    var y = d.getFullYear() === now.getFullYear() ? '' : d.getFullYear() + '/';
    return y + (d.getMonth() + 1) + '/' + d.getDate() + ' ' + hm;
  }

  Y.core = {
    call: call, hasNative: hasNative, on: on, emit: emit,
    esc: esc, $: $, $all: $all, toast: toast, copy: copy, now: now, fmtTime: fmtTime,

    /**
     * 2026-12-05：切换会话的唯一入口。
     * 所有地方（发消息拿到原生新 id、点列表、新建）都必须走这里，
     * 否则“漏写一个 localStorage”就会重现「一直自动新开会话」。
     * persist=false 仅用于页面刚加载时的回填。
     */
    setSessionId: function (id, persist) {
      if (!id) return;
      S.sessionId = id;
      if (persist !== false) lsSet(LS_SID, id);
    },
    getSessionId: function () { return S.sessionId || lsGet(LS_SID) || 'main'; },
    clearSessionId: function () { try { window.localStorage.removeItem(LS_SID); } catch (e) {} },
    lsGet: lsGet, lsSet: lsSet
  };
})();

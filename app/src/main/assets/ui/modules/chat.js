/**
 * chat.js — 对话：发送、流式轮询、会话载入、渲染
 * 数据源：OpenClaw 原生会话（由原生侧解析），本模块不自行拼装历史
 */
(function () {
  'use strict';
  var Y = window.YWZJ, C = Y.core, S = Y.state;

  var POLL_MS = 130;      // 轮询间隔（自适应会放大）
  var autoScroll = true;

  // ---------- 渲染 ----------
  function msgHtml(m, streaming) {
    var isUser = m.role === 'user';
    var body = '';
    if (m.err) {
      body = '<div class="err">' + C.esc(m.err) + '</div>';
    } else {
      if (m.rsn) {
        body += '<div class="rsn" data-rsn>' + C.esc(m.rsn) + '</div>';
      }
      body += C.esc(m.text || '');
      if (streaming) {
        body += '<span class="cursor"></span>';
      }
      // 2026-12-01：既无正文又无错 —— 绝不能留个空白气泡（用户完全看不出发生了什么）
      if (!isUser && !streaming && !body.trim()) {
        body = '<div class="err">（没有收到任何内容）</div>';
      }
    }
    var meta = (m.meta ? '<div class="meta-line">' + C.esc(m.meta) + '</div>' : '');
    return '<div class="msg ' + (isUser ? 'user' : 'agent') + '">' +
      '<div class="av">' + (isUser ? '我' : '☯') + '</div>' +
      '<div><div class="bub">' + body + '</div>' + meta + '</div></div>';
  }

  function renderAll() {
    var box = C.$('#msgs');
    if (!S.messages.length && !S.busy) {
      box.innerHTML = '<div class="empty" id="empty"><div class="big">☯</div><div>道在途上</div>' +
        '<div class="hint">在「脑」里选一个模型，然后开始</div></div>';
      return;
    }
    var html = '';
    S.messages.forEach(function (m, i) {
      var streaming = m.streaming === true;
      html += msgHtml(m, streaming);
    });
    if (S.busy && (!S.messages.length || !S.messages[S.messages.length - 1].streaming)) {
      html += '<div class="msg agent" id="pendingMsg"><div class="av">☯</div><div class="bub">' +
        '<span class="thinking"><i></i><i></i><i></i></span></div></div>';
    }
    box.innerHTML = html;
    if (autoScroll) box.scrollTop = box.scrollHeight;
  }

  /** 流式过程中只更新最后一条，避免整页重绘 */
  function patchLast() {
    var last = S.messages[S.messages.length - 1];
    if (!last) return;
    var nodes = C.$all('#msgs .msg');
    var el = nodes[nodes.length - 1];
    if (!el) { renderAll(); return; }
    var isUser = last.role === 'user';
    if (el.classList.contains('user') !== isUser) { renderAll(); return; }
    var body = '';
    if (last.err) body = '<div class="err">' + C.esc(last.err) + '</div>';
    else {
      if (last.rsn) body += '<div class="rsn">' + C.esc(last.rsn) + '</div>';
      body += C.esc(last.text || '');
      if (last.streaming) body += '<span class="cursor"></span>';
      if (!isUser && !last.streaming && !body.trim()) body = '<div class="err">（没有收到任何内容）</div>';
    }
    var bub = el.querySelector('.bub');
    if (bub) bub.innerHTML = body;
    if (autoScroll) {
      var box = C.$('#msgs');
      box.scrollTop = box.scrollHeight;
    }
  }

  // ---------- 发送 ----------
  function send() {
    var inp = C.$('#inp');
    var text = (inp.value || '').trim();
    if (!text) return;
    if (S.busy) { stop(); return; }
    if (!S.brain.id) {
      C.toast('先去「脑」里选一个模型');
      Y.pages.openBrain();
      return;
    }
    if (!S.gw.running && S.brain.cap !== 'openai') {
      C.toast('网关还没起来，等一下就绪或去设置里重启');
      return;
    }
    // 2026-12-01 追查：S.gw 是缓存值，聊天页停留时不刷新 →
    // 网关中途死了/重启了，这里还拿着旧的 running=true，于是弹出空气泡。
    // 发之前必须再问一次真实状态。
    var live = C.call('gateway', 'status', {});
    if (live && live.ok) S.gw = live;
    if (!S.gw.running && S.brain.cap !== 'openai') {
      Y.pages.refreshStatus();
      C.toast('网关未运行，无法发送。先去设置里启动');
      return;
    }
    inp.value = '';
    inp.style.height = 'auto';
    S.messages.push({ role: 'user', text: text });
    S.busy = true;
    renderAll();
    setSendBtn(true);

    var mode = S.brain.cap === 'openai' && !S.gw.running ? 'direct' : 'auto';
    var r = C.call('chat', 'send', {
      sessionId: S.sessionId, text: text, mode: mode,
      model: S.brain.id + '/' + S.brain.model
    });
    if (!r.ok) {
      S.messages.push({ role: 'agent', text: '', err: r.err || '发送失败' });
      S.busy = false; renderAll(); setSendBtn(false);
      return;
    }
    S.streamId = r.id;
    S.strategy = r.strategy || 'auto';
    var agentMsg = { role: 'agent', text: '', rsn: '', streaming: true };
    S.messages.push(agentMsg);
    renderAll();
    poll(r.id, C.now(), 0);
  }

  /** 轮询流：每次拿全量快照，取出增量 */
  function poll(id, t0, n) {
    if (S.streamId !== id) return;
    var r = C.call('chat', 'streamRead', { id: id });
    if (!r.ok) {
      finish(agentLast(), r.err || '读取失败');
      return;
    }
    var m = agentLast();
    if (!m) return;
    // 2026-12-01：流没了但一句话没吐，且刚发出去不久 → 网关很可能根本没接活。
    // 以前这种情况什么提示都没有，只留一个空气泡。现在把真相写在气泡里。
    if (!r.text && !r.started && n >= 3 && !r.done) {
      var live2 = C.call('gateway', 'status', {});
      if (live2 && live2.ok && !live2.running) {
        finish(m, '网关未运行，消息没发出去。去设置里启动网关后重发');
        return;
      }
    }
    m.text = r.text || '';
    m.rsn = r.reasoning || '';
    if (r.done) {
      // 2026-12-01：网关会话模式下原生侧常常拿不到正文（会话文件里读不到），
      // 于是气泡空白。兜底：流结束后把原生侧的当前会话读回来，取最后一条助手消息。
      if (!m.text && !r.error) {
        var sid = S.sessionId || 'main';
        var s = C.call('session', 'load', { id: sid });
        if (s && s.ok && s.messages && s.messages.length) {
          for (var j = s.messages.length - 1; j >= 0; j--) {
            if (s.messages[j].role === 'assistant' && (s.messages[j].content || '').trim()) {
              m.text = s.messages[j].content;
              m.meta = '网关会话（从会话记录补读）';
              break;
            }
          }
        }
        if (!m.text) m.err = '网关没有返回正文。日志里可能已有回复（那是一次独立执行），' +
          '但本次会话没收到内容。可以点「新对话」重试。';
      }
      finish(m, r.error);
      return;
    }
    patchLast();
    // 自适应轮询：数据在涨就快点，闲置放慢，省电
    var grew = (r.text && r.text.length > (m._len || 0));
    m._len = (r.text || '').length;
    var wait = grew ? POLL_MS : Math.min(900, 260 + n * 40);
    setTimeout(function () { poll(id, t0, n + 1); }, wait);
  }

  function agentLast() {
    for (var i = S.messages.length - 1; i >= 0; i--) {
      if (S.messages[i].role === 'agent') return S.messages[i];
    }
    return null;
  }

  function finish(m, error) {
    if (m) {
      m.streaming = false;
      if (error && !m.text) {
        m.err = error;
      } else if (error) {
        m.meta = error;
      }
      if (m.text && Y.state.brain.cap !== 'openai') {
        m.meta = (m.meta ? m.meta + ' · ' : '') + '网关会话';
      }
    }
    S.streamId = null;
    S.busy = false;
    setSendBtn(false);
    renderAll();
  }

  function stop() {
    if (S.streamId) {
      C.call('chat', 'abort', {});
      var m = agentLast();
      if (m) { m.streaming = false; if (!m.text) m.text = '（已停止）'; }
    } else {
      var pending = null;
      pending = agentLast();
    }
    S.busy = false; S.streamId = null;
    setSendBtn(false);
    renderAll();
    C.toast('已停止');
  }

  function setSendBtn(busy) {
    var b = C.$('#btnSend');
    if (!b) return;
    b.classList.toggle('stop', !!busy);
    b.textContent = busy ? '■' : '↑';
  }

  // ---------- 会话 ----------
  function loadSession(id) {
    var r = C.call('session', 'load', { id: id });
    S.sessionId = id;
    S.messages = [];
    if (r.ok && r.messages) {
      for (var i = 0; i < r.messages.length; i++) {
        var m = r.messages[i];
        S.messages.push({ role: m.role, text: m.content || '' });
      }
    }
    renderAll();
    try { localStorage.setItem('ywzj_last_session', id); } catch (e) { }
  }

  function newSession() {
    var r = C.call('session', 'new', {});
    var id = (r.ok && r.id) ? r.id : 'main';
    S.sessionId = id;
    S.messages = [];
    renderAll();
    try { localStorage.setItem('ywzj_last_session', id); } catch (e) { }
  }

  // ---------- 输入框 ----------
  function bindInput() {
    var inp = C.$('#inp');
    var btn = C.$('#btnSend');
    function autosize() {
      inp.style.height = 'auto';
      inp.style.height = Math.min(inp.scrollHeight, 132) + 'px';
    }
    inp.addEventListener('input', autosize);
    inp.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        send();
      }
    });
    btn.addEventListener('click', function () {
      if (S.busy) stop(); else send();
    });
    var box = C.$('#msgs');
    box.addEventListener('scroll', function () {
      var nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 60;
      autoScroll = nearBottom;
    });
    // 点击推理区：展开/收起
    box.addEventListener('click', function (e) {
      var t = e.target;
      if (t && t.getAttribute && t.hasAttribute('data-rsn')) {
        t.classList.toggle('open');
        t.style.maxHeight = t.classList.contains('open') ? 'none' : '76px';
        t.style.overflow = t.classList.contains('open') ? 'visible' : 'hidden';
      }
    });
  }

  Y.chat = {
    init: function () { bindInput(); },
    renderAll: renderAll,
    msgHtml: msgHtml,
    loadSession: loadSession,
    newSession: newSession,
    send: send,
    stop: stop,
    setSendBtn: setSendBtn
  };
})();

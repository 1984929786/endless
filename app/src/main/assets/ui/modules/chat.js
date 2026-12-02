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
      // 2026-12-02：联网检索回执 —— 列出这次实际查到的来源，让人能验证
      if (!isUser && m.search && m.search.items && m.search.items.length) {
        var src = '<div class="srcbox"><div class="srchd">联网检索 · ' + C.esc(m.search.engine || '') +
          ' · ' + m.search.items.length + ' 条</div>';
        m.search.items.slice(0, 5).forEach(function (it) {
          src += '<a class="src" href="' + C.esc(it.url) + '" target="_blank" rel="noreferrer">' +
            C.esc(it.title || it.url) + '</a>';
        });
        body += src + '</div>';
      }
      // 2026-12-01：带图消息在气泡里显示缩略图
      // 2026-12-01：图片用 data URI（WebView 对 file:// 图片有跨源限制）
      if (m.img) body += '<img src="' + C.esc(m.img) + '" alt="图片">';
      if (streaming) {
        body += '<span class="cursor"></span>';
      }
      // 2026-12-01：既无正文又无错 —— 绝不能留个空白气泡（用户完全看不出发生了什么）
      if (!isUser && !streaming && !body.trim()) {
        body = '<div class="err">（没有收到任何内容）</div>';
      }
    }
    var meta = (m.meta ? '<div class="meta-line">' + C.esc(m.meta) + '</div>' : '');
    // 2026-12-01：外层再加一道 .row —— #msgs 的 flex 会把子项拉伸到全宽，
    // 用户气泡右边的空白算进了 .msg 宽度，气泡自己只能挤在剩下的缝里（「你好」竖排就是这个原因）。
    // .row 负责占满一行并把 .msg 摆到左/右，.msg 自己按内容收缩。
    return '<div class="mline' + (isUser ? ' userline' : '') + '"><div class="msg ' + (isUser ? 'user' : 'agent') + '">' +
      '<div class="av">' + (isUser ? '我' : '☯') + '</div>' +
      '<div class="bd"><div class="bub">' + body + '</div>' + meta + '</div></div></div>';
  }

  function renderAll() {
    var box = C.$('#msgs');
    if (!S.messages.length && !S.busy) {
      // 2026-12-01：已经选好模型还显示「去脑里选一个模型」是假提示，会把人劝回去。
      var hasBrain = !!(S.brain && S.brain.id);
      box.innerHTML = '<div class="empty" id="empty"><div class="big">☯</div><div>道在途上</div>' +
        '<div class="hint">' + (hasBrain ? '说点什么吧' : '在「脑」里选一个模型，然后开始') + '</div></div>';
      return;
    }
    var html = '';
    S.messages.forEach(function (m, i) {
      var streaming = m.streaming === true;
      html += msgHtml(m, streaming);
    });
    if (S.busy && (!S.messages.length || !S.messages[S.messages.length - 1].streaming)) {
      html += '<div class="mline"><div class="msg agent" id="pendingMsg"><div class="av">☯</div>' +
        '<div class="bd"><div class="bub"><span class="thinking"><i></i><i></i><i></i></span></div></div></div></div>';
    }
    box.innerHTML = html;
    if (autoScroll) box.scrollTop = box.scrollHeight;
  }

  /** 流式过程中只更新最后一条，避免整页重绘 */
  function patchLast() {
    var last = S.messages[S.messages.length - 1];
    if (!last) return;
    var nodes = C.$all('#msgs .msg'); // .row 里包着，取到的仍是 .msg 本身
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
    // 2026-12-01：只有图片、没有文字也允许发送
    if (!text && !S.pick) return;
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
    var pick = S.pick;
    S.pick = null;
    if (Y.chat.clearPick) Y.chat.clearPick();
    S.messages.push({ role: 'user', text: text, img: pick ? pick.data : '' });
    // 2026-12-01：不管原生侧回不来回来，这条用户消息必须留住（/new 分支以前会整条丢）
    S.busy = true;
    renderAll();
    setSendBtn(true);

    var mode = S.brain.cap === 'openai' && !S.gw.running ? 'direct' : 'auto';
    // 视频抽出的多帧：第一帧走 image 字段（兼容旧路径），其余走 images 数组
    var extra = (pick && pick.frames && pick.frames.length > 1)
      ? pick.frames.slice(1).map(function (x) { return x.path; }) : [];
    var r = C.call('chat', 'send', {
      sessionId: S.sessionId, text: text, mode: mode,
      model: S.brain.id + '/' + S.brain.model,
      image: pick ? pick.path : '', mime: pick ? pick.mime : '',
      images: extra,
      web: !!S.web
    });
    if (!r.ok) {
      S.messages.push({ role: 'agent', text: '', err: r.err || '发送失败' });
      S.busy = false; renderAll(); setSendBtn(false);
      return;
    }
    // 2026-12-01：原生侧可能分配了新会话 id（短 id），必须同步回来，
    // 否则后面补读会话记录会用旧 id → 永远读不到
    if (r.sessionId) S.sessionId = r.sessionId;
    S.streamId = r.id;
    S.strategy = r.strategy || 'auto';
    var agentMsg = { role: 'agent', text: '', rsn: '', streaming: true };
    // 检索回执挂在气泡上：让人看见「这次确实查了网」
    if (r.search && r.search.ok && r.search.items && r.search.items.length) agentMsg.search = r.search;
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

    // ---- 分段揭晓（2026-12-01）----
    // 网关会话 / CLI 策略是「跑完一次性拿全文」，用户看到的是长时间转圈然后整段蹦出来。
    // 真流式（direct）不动；其余策略把全文分帧吐出来，像在打字。
    if (S.strategy === 'direct') {
      m.text = r.text || '';
      m.rsn = r.reasoning || '';
    } else {
      var full = r.text || '';
      if (!m.rsn && r.reasoning) m.rsn = r.reasoning;
      if (!m._type) { m._type = { shown: (m.text || '').length, target: 0, at: 0 }; }
      if (full.length > m._type.target) m._type.target = full.length;
      if (m._type.shown < full.length) {
        // 每帧吐 2-6 字，按剩余量加速；帧间隔 16~40ms
        var remain = full.length - m._type.shown;
        var step = remain > 400 ? 6 : remain > 120 ? 4 : 2;
        m._type.shown = Math.min(full.length, m._type.shown + step);
      }
      m.text = full.slice(0, m._type.shown);
      if (m._type.shown < m._type.target || !r.done) {
        if (Date.now() - m._type.at > 24) { m._type.at = Date.now(); patchLast(); }
      } else {
        patchLast();
      }
    }

    if (r.done) {
      // 打字机还没吐完 → 先别收尾，等它吐完（最多再等 2 秒）
      if (S.strategy !== 'direct' && m._type && m._type.shown < (r.text || '').length && Date.now() - (m._t0 || 0) < 2000) {
        if (!m._t0) m._t0 = Date.now();
        setTimeout(function () { poll(id, t0, n + 1); }, 24);
        return;
      }
      m.text = r.text || m.text || '';
      // 兜底：真的一个字都没有（网关读不到会话）→ 从会话记录补读，再不行就明说
      if (!m.text && !r.error) {
        var s = C.call('session', 'load', { id: S.sessionId || 'main' });
        if (s && s.ok && s.messages && s.messages.length) {
          for (var j = s.messages.length - 1; j >= 0; j--) {
            if (s.messages[j].role === 'assistant' && (s.messages[j].content || '').trim()) {
              m.text = s.messages[j].content;
              m.meta = '网关会话（从会话记录补读）';
              break;
            }
          }
        }
        if (!m.text) m.err = '网关没有返回正文。日志里可能已有回复（那是一次的独立执行），' +
          '但本次会话没收到内容。点「新对话」重试。';
      }
      finish(m, r.error);
      return;
    }
    var wait = (r.text && r.text.length > (m._len || 0)) ? POLL_MS : Math.min(900, 260 + n * 40);
    m._len = (r.text || '').length;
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

  // ---------- 发图（2026-12-01） ----------
  // 路径：系统选择器 → FileReader 读 base64 → 原生落盘 → send 带本地路径
  // 这样 WebView 不需要文件读权限，也不用 FileProvider。
  function bindPick() {
    var btn = C.$('#btnImg'), inp = C.$('#pickFile');
    // 联网开关：按钮状态存在 S.web 里，发送时带过去
    var wb = C.$('#btnWeb');
    if (wb) {
      wb.classList.toggle('on', !!S.web);
      wb.setAttribute('aria-pressed', S.web ? 'true' : 'false');
      wb.addEventListener('click', function () {
        S.web = !S.web;
        wb.classList.toggle('on', !!S.web);
        wb.setAttribute('aria-pressed', S.web ? 'true' : 'false');
        C.toast(S.web ? '联网搜索：开' : '联网搜索：关');
      });
    }
    if (!btn || !inp) return;
    btn.addEventListener('click', function () { inp.value = ''; inp.click(); });
    inp.addEventListener('change', function () {
      var f = inp.files && inp.files[0];
      if (!f) return;
      // 2026-12-02：视频走另一条路——原生侧用 MediaMetadataRetriever 抽 5 帧，
      // 当成多张图一起发。所以视频可以放到 200MB（只取帧，不传整段）。
      if ((f.type || '').indexOf('video/') === 0) {
        if (f.size > 200 * 1024 * 1024) { C.toast('视频太大（限 200MB）'); return; }
        C.toast('正在取画面…');
        var vr = new FileReader();
        vr.onload = function () {
          var r = C.call('chat', 'attachVideo', { data: String(vr.result || '') });
          if (!r || !r.ok) { C.toast('视频处理失败：' + ((r && r.err) || '')); return; }
          if (!r.count) { C.toast('没能从视频里取到画面'); return; }
          // 第一帧做主图，全部帧一起发给模型
          S.pick = { path: r.frames[0].path, data: r.frames[0].data, mime: 'image/jpeg',
                     frames: r.frames, label: '视频 ' + r.count + ' 帧' };
          showPick();
        };
        vr.onerror = function () { C.toast('读取视频失败'); };
        vr.readAsDataURL(f);
        return;
      }
      if (f.size > 12 * 1024 * 1024) { C.toast('图片太大（限 12MB）'); return; }
      var fr = new FileReader();
      fr.onload = function () {
        var data = String(fr.result || '');
        var r = C.call('chat', 'attach', { data: data, mime: f.type || 'image/jpeg' });
        if (!r || !r.ok) { C.toast('读取图片失败：' + ((r && r.err) || '')); return; }
        S.pick = { path: r.path, data: (r.data || data), mime: f.type || 'image/jpeg' };
        showPick();
      };
      fr.onerror = function () { C.toast('读取图片失败'); };
      fr.readAsDataURL(f);
    });
  }

  function showPick() {
    var wrap = C.$('#pickWrap'), box = C.$('#pickImg');
    if (!wrap || !box) return;
    if (!S.pick) { wrap.hidden = true; box.innerHTML = ''; return; }
    wrap.hidden = false;
    box.innerHTML = '<img src="' + S.pick.data + '">' +
      '<div class="x">×</div>' +
      (S.pick.label ? '<div class="tag">' + S.pick.label + '</div>' : '');
    var x = box.querySelector('.x');
    if (x) x.addEventListener('click', function () {
      S.pick = null; showPick();
    });
  }

  Y.chat = {
    init: function () { bindInput(); bindPick(); },
    clearPick: showPick,
    renderAll: renderAll,
    msgHtml: msgHtml,
    loadSession: loadSession,
    newSession: newSession,
    send: send,
    stop: stop,
    setSendBtn: setSendBtn
  };
})();

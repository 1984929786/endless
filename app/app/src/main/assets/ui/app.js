/* 永无止境 — 前端逻辑 */
(function () {
  'use strict';

  // ---------- 桥接（Android 注入 window.Native） ----------
  var N = window.Native || null;

  function call(fn) {
    if (!N || typeof N[fn] !== 'function') return Promise.reject(new Error('原生接口不可用: ' + fn));
    try {
      var r;
      var n = arguments.length;
      if (n <= 1) r = N[fn]();
      else if (n === 2) r = N[fn](arguments[1]);
      else if (n === 3) r = N[fn](arguments[1], arguments[2]);
      else if (n === 4) r = N[fn](arguments[1], arguments[2], arguments[3]);
      else r = N[fn](arguments[1], arguments[2], arguments[3], arguments[4]);
      return Promise.resolve(r);
    } catch (e) {
      return Promise.reject(e);
    }
  }

  // ---------- DOM ----------
  var $ = function (id) { return document.getElementById(id); };
  var bootPage = $('boot'), mainPage = $('main');
  var bootStatus = $('bootStatus'), bootBar = $('bootBar'), bootRetry = $('bootRetry'), bootSkip = $('bootSkip');
  var chatEl = $('chat'), messagesEl = $('messages'), welcomeEl = $('welcome');
  var inputEl = $('input'), sendBtn = $('btnSend'), topTitle = $('topTitle');
  var drawer = $('drawer'), drawerMask = $('drawerMask');
  var subpage = $('subpage'), subTitle = $('subTitle'), subContent = $('subContent');
  var modelBadge = $('modelBadge');
  // 顶栏状态：网关 / 模型（2026-12-05 道友要求：不要任何文字标题，只显示两个状态）
  var pillGw = $('pillGw'), pillModel = $('pillModel');

  /**
   * 更新顶栏状态胶囊。
   * @param el    pillGw / pillModel
   * @param kind  '' | 'on' | 'off' | 'busy'
   * @param text  状态文字，如「已连接」「未加载」「加载中 45%」
   */
  function setPill(el, kind, text) {
    if (!el) return;
    el.classList.remove('on', 'off', 'busy'); if (kind) el.classList.add(kind);
    var em = el.querySelector('em');
    if (em) em.textContent = text;
  }

  /** 网关状态：procAlive = node 进程在；否则显示探测结果 */
  function refreshGwPill() {
    if (!gatewayExists()) { setPill(pillGw, 'off', '不可用'); return; }
    call('gwInfo').then(function (s) {
      var o; try { o = JSON.parse(String(s || '{}')); } catch (e) { o = {}; }
      if (o.proc) setPill(pillGw, 'on', '运行中');
      else setPill(pillGw, 'busy', '启动中');
      if (o.lastExit && o.lastExit !== '—') {
        // 刚死过：先把真相摆出来，不掩盖
        if (!o.proc) setPill(pillGw, 'off', o.lastExit.slice(0, 14));
      }
    }).catch(function () { setPill(pillGw, 'off', '不可用'); });
  }

  function gatewayExists() {
    return !!(window.Native && window.Native.gwInfo);
  }

  // ---------- 状态 ----------
  var state = {
    messages: [],      // {role, content}
    busy: false,
    modelReady: false,
    modelStaged: false,   // 模型文件已释放到磁盘，只差加载进内存
    agentReady: false,    // OpenClaw 已连接 = 有工具（文件/命令/浏览器）
    sessionId: Date.now().toString(36),
    streaming: ''
  };

  // ---------- 启动 ----------
  // 关键：进界面不等模型。模型加载放主界面按钮触发，
  // 这样即使 nativeInit 崩溃，界面也已经能操作（道友 2026-11-20 要求）。
  function boot() {
    setBoot('正在准备界面…', 20);
    var st = '';
    call('lastStage').then(function (s) { st = String(s || ''); }).catch(function () {});
    // 只查状态，不触发加载
    call('status').then(function (s) {
      s = String(s || '');
      // agent = OpenClaw 已连接，手已经装上了，不需要等本地模型
      if (s === 'agent') {
        setBoot('就绪', 100);
        setTimeout(function () { enterMain(false, false, true); }, 250);
        return;
      }
      if (s === 'ready') {
        // 上次已经加载好（进程还活着），直接进
        setBoot('就绪', 100);
        setTimeout(function () { enterMain(true); }, 250);
        return;
      }
      // staged = 模型文件已释放过，只差加载进内存
      var staged = (s === 'staged');
      // 其它情况一律进主界面，模型状态由用户手动触发
      setBoot('界面就绪', 100);
      setTimeout(function () {
        enterMain(false, staged);
        if (st) setReleaseHint('上次启动停在：' + st);
      }, 250);
    }).catch(function (e) {
      // 桥接都不可用也别卡启动页
      bootFail(e && e.message ? e.message : String(e));
    });
  }

  var pollTimer = null;
  var pollStart = 0;

  /** 在主界面轮询模型状态（不再占用启动页） */
  function pollStatus(n) {
    if (!pollStart) pollStart = Date.now();
    if (Date.now() - pollStart > 600000) {
      releaseDone(false, '加载超时（10 分钟）');
      return;
    }

    call('status').then(function (s) {
      s = String(s || '');
      if (s === 'ready') {
        releaseDone(true, '模型已就绪');
        return;
      }
      if (s.indexOf('fail:') === 0) {
        releaseDone(false, s.slice(5));
        return;
      }
      if (s.indexOf('loading:') === 0) {
        var msg = s.slice(8);
        setReleaseHint('释放/加载中：' + (msg || '…'));
        setBoot(msg || '正在加载…', 10 + Math.min(85, n));
        pollTimer = setTimeout(function () { pollStatus(n + 1); }, 500);
        return;
      }
      // idle：说明还没开始，触发一次
      call('loadModel').catch(function () {});
      pollTimer = setTimeout(function () { pollStatus(n + 1); }, 700);
    }).catch(function (e) {
      releaseDone(false, e && e.message ? e.message : String(e));
    });
  }

  function bootFail(msg) {
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
    pollStart = 0;
    setBoot('界面异常：' + msg, 0);
    bootBar.classList.remove('indeterminate');
    bootSkip.classList.remove('hidden');
  }

  function setBoot(text, pct) {
    bootStatus.textContent = text || '';
    if (pct == null || pct <= 0) {
      bootBar.style.width = '100%';
      bootBar.classList.add('indeterminate');
    } else {
      bootBar.classList.remove('indeterminate');
      bootBar.style.width = pct + '%';
    }
  }

  // 启动页：跳过（无条件进主界面）
  bootSkip.onclick = function () {
    setBoot('已跳过', 100);
    enterMain(false);
  };

  // 启动页：重试
  bootRetry.onclick = function () {
    bootRetry.classList.add('hidden');
    setBoot('正在重试…', 5);
    pollStart = 0;
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
    call('loadModel').then(function () {
      enterMain(false);
      pollStatus(0);
    }).catch(function (e) {
      bootFail(e && e.message ? e.message : String(e));
    });
  };

  /** ready 参数决定徽标，不再无条件当成就绪 */
  function enterMain(ready, staged, agent) {
    bootPage.classList.remove('active');
    mainPage.classList.add('active');
    state.modelReady = !!ready;
    state.agentReady = !!agent;
    // 进界面就先把两个状态摆上，后面由轮询/回调刷新
    refreshGwPill();
    setPill(pillModel, ready || agent ? 'on' : 'off', ready || agent ? '就绪' : '未加载');

    // Agent 可用 = 有手（文件/命令/浏览器/定时），这才是 App 的正式形态。
    // 本地模型只是断网兜底，不应该是拦路的门槛。
    if (state.agentReady) {
      setBadge('已连接 OpenClaw', true);
      setReleaseHint('');
      var ab = $('btnRelease'); if (ab) ab.classList.add('hidden');
      return;
    }

    if (ready) {
      setBadge('本地模型就绪', true);
      setReleaseHint('');
      var b = $('btnRelease'); if (b) b.classList.add('hidden');
      return;
    }
    setBadge('模型未就绪（离线仅本地）', false);
    // 模型文件已经释放过了 —— 只需加载进内存，不要再说「释放」
    // （道友 2026-11-21 反馈：第二次进去还要释放？）
    var btn = $('btnRelease');
    if (staged) {
      state.modelStaged = true;
      if (btn) { btn.classList.remove('hidden'); btn.textContent = '加载模型'; }
      setReleaseHint('模型文件已就绪，点一下加载进内存（几秒）');
    } else {
      state.modelStaged = false;
      if (btn) { btn.classList.remove('hidden'); btn.textContent = '释放内置模型'; }
    }
  }

  // ---------- 模型 ----------
  function setReleaseHint(t) {
    var e = $('releaseHint');
    if (e) e.textContent = t || '';
  }

  /** 用户点「释放内置模型」/「加载模型」/ 重试时调用 */
  function loadModel() {
    if (state.modelReady) return;
    setBadge('模型加载中…', false);
    setReleaseHint(state.modelStaged
      ? '正在加载模型进内存…'
      : '正在释放内置模型（约 400MB，首次较慢）…');
    pollStart = 0;
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
    call('loadModel').then(function () {
      pollStatus(0);
    }).catch(function (e) {
      releaseDone(false, e && e.message ? e.message : String(e));
    });
  }

  /** 统一收尾 */
  function releaseDone(ok, msg) {
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
    pollStart = 0;
    if (ok) {
      state.modelReady = true;
      setBadge('本地模型就绪', true);
      setReleaseHint('');
      var b = $('btnRelease'); if (b) b.classList.add('hidden');
    } else {
      state.modelReady = false;
      setBadge('模型未就绪', false);
      setReleaseHint('加载失败：' + msg + '（可直接重试，无需重装）');
      var r = $('btnRelease'); if (r) { r.classList.remove('hidden'); r.textContent = '重试'; }
    }
  }

  function setBadge(text, ready) {
    modelBadge.textContent = text;
    modelBadge.classList.toggle('ready', !!ready);
    // 同步顶栏的「模型」胶囊：单一真相源，不另外猜
    var t = String(text || '');
    if (ready) setPill(pillModel, 'on', '就绪');
    else if (/中/.test(t)) setPill(pillModel, 'busy', t.slice(0, 8));
    else if (/失败/.test(t)) setPill(pillModel, 'off', '失败');
    else setPill(pillModel, 'off', '未加载');
  }

  // ---------- 渲染 ----------
  function renderMsg(role, content, opts) {
    opts = opts || {};
    var wrap = document.createElement('div');
    wrap.className = 'msg ' + (role === 'user' ? 'user' : 'ai');
    if (opts.error) wrap.classList.add('msg-error');

    var av = document.createElement('div');
    av.className = 'avatar';
    av.textContent = role === 'user' ? '我' : '道';

    var bub = document.createElement('div');
    bub.className = 'bubble';
    if (opts.typing) bub.classList.add('typing');
    bub.textContent = content;

    wrap.appendChild(av);
    wrap.appendChild(bub);
    messagesEl.appendChild(wrap);
    scrollBottom();
    return bub;
  }

  function pushError(text) {
    renderMsg('ai', text, { error: true });
  }

  function scrollBottom() {
    requestAnimationFrame(function () {
      chatEl.scrollTop = chatEl.scrollHeight;
    });
  }

  // ---------- 发送 ----------
  function autoGrow() {
    inputEl.style.height = 'auto';
    inputEl.style.height = Math.min(inputEl.scrollHeight, 120) + 'px';
    sendBtn.disabled = !inputEl.value.trim() || state.busy;
  }

  inputEl.addEventListener('input', autoGrow);
  inputEl.addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      send();
    }
  });
  sendBtn.onclick = send;

  function send() {
    var text = inputEl.value.trim();
    if (!text || state.busy) return;

    // Agent 可用或有本地模型就放行。只有两者都没有才拦。
    // （规格书：OpenClaw 是手，本地模型是断网兜底。
    //   之前只看 modelReady，结果 Agent 已就绪还拦着人不让发——道友 2026-11-21 报的“答不上新闻”就是这个根源）
    if (!state.agentReady && !state.modelReady) {
      pushError('正在连接…若持续失败，请先在设置里查看网关状态');
      return;
    }

    inputEl.value = '';
    autoGrow();
    welcomeEl.style.display = 'none';
    topTitle.textContent = text.slice(0, 18);

    renderMsg('user', text);
    state.messages.push({ role: 'user', content: text });

    state.busy = true;
    sendBtn.disabled = true;

    var bubble = renderMsg('ai', '', { typing: true });
    var t0 = Date.now();

    // 计时器：让用户看到在干活
    var timer = setInterval(function () {
      var s = Math.round((Date.now() - t0) / 1000);
      bubble.textContent = (state.agentReady ? '处理中（可能正在调用工具）… ' : '思考中… ') + s + 's';
    }, 500);

    // 传完整的（网关侧自己有上下文窗口管理；本地模型只取尾窗）。
    // 以前 slice(-12) 会在多轮/多工具后把「助手说过的话」挤掉，
    // 表现就是历史里只剩用户发言（道友 2026-12-03 报）。
    var payload = JSON.stringify({ messages: state.messages });

    // 关键：call() 返回的是 Promise，必须 .then 拿值。
    // 之前写成 String(call(...)) 会把 Promise 对象转成 "[object Promise]"。
    setTimeout(function () {
      call('complete', payload).then(function (v) {
        finish(String(v == null ? '' : v));
      }).catch(function (e) {
        finish('', e && e.message ? e.message : String(e));
      });

      function finish(answer, errMsg) {
        clearInterval(timer);
        bubble.classList.remove('typing');

        if (!answer) {
          bubble.textContent = errMsg
            ? ('生成失败：' + errMsg)
            : '这次没生成出正文。再发一次试试。';
          bubble.parentElement.classList.add('msg-error');
          appendDiag();
        } else {
          bubble.textContent = answer;
          state.messages.push({ role: 'assistant', content: answer });
          saveSession();
          // 每轮结束后重测模式：网关可能直上直下
          call('mode').then(function (m) {
            state.agentReady = (String(m) === 'agent');
          }).catch(function () {});
          // 成功不贴诊断（2026-11-24）：以前默认把 [诊断] 拼进正文，
          // 本地模型正常回答时气泡尾巴挂着 src=/HTTP 500，看起来像出错。
        }

        function appendDiag() {
          if (window.__diagOn !== true) return;
          call('diag').then(function (d) {
            var s = String(d || '');
            if (s) bubble.textContent += '\n\n[诊断] ' + s;
          }).catch(function () {});
        }

        state.busy = false;
        sendBtn.disabled = false;
        autoGrow();
        scrollBottom();
      }
    }, 60);
  }

  // ---------- 会话 ----------
  function saveSession() {
    try {
      // 标题取第一条用户消息，不用 topTitle —— topTitle 会被「新对话」/空态覆盖，
      // 会话列表就会出现一堆「新对话」「未命名对话」（道友 2026-12-03 报「会话下面乱七八糟」）。
      // 时间保留首次创建时间，不随每次保存刷新，否则排序会乱跳。
      var firstUser = '';
      for (var i = 0; i < state.messages.length; i++) {
        if (state.messages[i].role === 'user' && state.messages[i].content) {
          firstUser = String(state.messages[i].content).replace(/\s+/g, ' ').trim();
          break;
        }
      }
      var title = firstUser ? firstUser.slice(0, 20) : '新对话';
      call('saveSession', state.sessionId, JSON.stringify({
        id: state.sessionId,
        title: title,
        time: state.createdAt || Date.now(),
        updatedAt: Date.now(),
        messages: state.messages
      }));
    } catch (e) { /* 忽略 */ }
  }

  function newChat() {
    state.sessionId = Date.now().toString(36);
    state.createdAt = Date.now();
    state.messages = [];
    messagesEl.innerHTML = '';
    welcomeEl.style.display = '';
    topTitle.textContent = '新对话';
    inputEl.value = '';
    autoGrow();
    closeDrawer();
    showPage('chat');
  }

  // ---------- 抽屉 ----------
  function openDrawer() {
    drawer.classList.add('show');
    drawerMask.classList.add('show');
  }
  function closeDrawer() {
    drawer.classList.remove('show');
    drawerMask.classList.remove('show');
  }

  $('btnMenu').onclick = openDrawer;
  drawerMask.onclick = closeDrawer;
  $('btnNew').onclick = newChat;
  $('btnBack').onclick = function () {
    subpage.classList.remove('show');
    showPage('chat');
  };

  // ---------- 页面切换 ----------
  var NAV_TITLE = {
    history: '历史会话',
    models: '模型管理',
    gateway: '网关',
    settings: '设置',
    about: '关于'
  };

  Array.prototype.forEach.call(document.querySelectorAll('.nav-item'), function (btn) {
    btn.onclick = function () {
      var p = btn.getAttribute('data-page');
      closeDrawer();
      if (p === 'chat') { showPage('chat'); return; }
      showPage(p);
    };
  });

  function showPage(name) {
    if (name === 'chat') {
      subpage.classList.remove('show');
      return;
    }
    subTitle.textContent = NAV_TITLE[name] || name;
    subContent.innerHTML = '<div class="empty">加载中…</div>';
    subpage.classList.add('show');
    renderPage(name);
  }

  function renderPage(name) {
    if (name === 'history') return renderHistory();
    if (name === 'models') return renderModels();
    if (name === 'gateway') return renderGateway();
    if (name === 'settings') return renderSettings();
    if (name === 'about') return renderAbout();
  }

  function renderHistory() {
    call('listSessions').then(function (json) {
      var list = [];
      try { list = JSON.parse(json || '[]'); } catch (e) {}
      if (!list.length) {
        subContent.innerHTML = '<div class="empty">还没有历史会话<br>开始一次对话吧</div>';
        return;
      }
      // 按最近活动排序；老数据没有 updatedAt 时退回 time。
      list.sort(function (a, b) {
        return (b.updatedAt || b.time || 0) - (a.updatedAt || a.time || 0);
      });
      subContent.innerHTML = '';
      list.forEach(function (s) {
        var d = document.createElement('div');
        d.className = 'card';
        var t = document.createElement('div');
        t.className = 'card-title';
        t.textContent = s.title || '未命名对话';
        var desc = document.createElement('div');
        desc.className = 'card-desc';
        desc.textContent = (s.messages ? s.messages.length : 0) + ' 条消息 · ' + fmtTime(s.time);
        d.appendChild(t);
        d.appendChild(desc);
        d.onclick = function () { openSession(s); };
        subContent.appendChild(d);
      });
    }).catch(function () {
      subContent.innerHTML = '<div class="empty">读取历史失败</div>';
    });
  }

  function fmtTime(ms) {
    if (!ms) return '';
    var d = new Date(ms);
    var pad = function (n) { return n < 10 ? '0' + n : n; };
    return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
  }

  function openSession(s) {
    state.sessionId = s.id || Date.now().toString(36);
    state.createdAt = s.time || Date.now();
    state.messages = (s.messages || []).slice();
    messagesEl.innerHTML = '';
    welcomeEl.style.display = 'none';
    topTitle.textContent = s.title || '对话';
    state.messages.forEach(function (m) {
      renderMsg(m.role === 'user' ? 'user' : 'ai', m.content);
    });
    subpage.classList.remove('show');
  }

  function renderModels() {
    call('modelInfo').then(function (json) {
      var info = {};
      try { info = JSON.parse(json || '{}'); } catch (e) {}
      subContent.innerHTML = '';
      subContent.appendChild(card(
        '当前模型',
        (info.name || '本地模型') + ' · 本地运行',
        info.path ? '位置：' + info.path : ''
      ));
      subContent.appendChild(card(
        '更换模型',
        '把新的模型文件放到指定目录后，在设置中切换',
        '首版仅支持内置模型'
      ));
    }).catch(function () {
      subContent.innerHTML = '<div class="empty">读取模型信息失败</div>';
    });
  }

  function renderSettings() {
    subContent.innerHTML = '';

    // ---- 模型选择：本地 / 云端 ----
    // 本地是 App 自带的（llama.cpp，离线、不花钱）；云端要填 key。
    var mc = document.createElement('div');
    mc.className = 'card';
    var mt = document.createElement('div');
    mt.className = 'card-title';
    mt.textContent = '模型';
    mc.appendChild(mt);

    var md = document.createElement('div');
    md.className = 'card-desc';
    md.textContent = '本地模型：手机自己跑，不联网、不花钱，工具也能用。云端模型：需要 API key，更强但按量计费。';
    mc.appendChild(md);

    var mRow = document.createElement('div');
    mRow.style.cssText = 'display:flex;gap:8px;margin-top:10px;';
    var bLocal = document.createElement('button');
    var bCloud = document.createElement('button');
    [bLocal, bCloud].forEach(function (b) {
      b.style.cssText = 'flex:1;padding:9px 0;font-size:13px;border-radius:8px;border:1px solid var(--line);background:var(--bg);color:var(--fg);';
    });
    bLocal.textContent = '本地（默认）';
    bCloud.textContent = '云端';
    mRow.appendChild(bLocal);
    mRow.appendChild(bCloud);
    mc.appendChild(mRow);

    function paintModel(useCloud) {
      bLocal.style.background = useCloud ? 'var(--bg)' : 'var(--accent, #2b7de9)';
      bLocal.style.color = useCloud ? 'var(--fg)' : '#fff';
      bCloud.style.background = useCloud ? 'var(--accent, #2b7de9)' : 'var(--bg)';
      bCloud.style.color = useCloud ? '#fff' : 'var(--fg)';
    }
    call('getUseCloud').then(paintModel).catch(function () { paintModel(false); });

    bLocal.onclick = function () {
      call('setUseCloud', false).then(function (r) {
        md.textContent = r;
        paintModel(false);
      }).catch(function (e) { md.textContent = '失败: ' + e.message; });
    };
    bCloud.onclick = function () {
      call('setUseCloud', true).then(function (r) {
        md.textContent = r;
        paintModel(String(r).indexOf('已切到云端') === 0);
      }).catch(function (e) { md.textContent = '失败: ' + e.message; });
    };
    subContent.appendChild(mc);

    // ---- API key（模型能力的前提，没有它网关会 500）----
    var keyCard = document.createElement('div');
    keyCard.className = 'card';
    var kt = document.createElement('div');
    kt.className = 'card-title';
    kt.textContent = '模型 API Key';
    keyCard.appendChild(kt);
    var kd = document.createElement('div');
    kd.className = 'card-desc';
    kd.textContent = '可选。不填就用手机自己的本地模型（Qwen3-1.7B，离线可用）；填了才用云端模型和工具能力。';
    keyCard.appendChild(kd);

    var kIn = document.createElement('input');
    kIn.type = 'text';
    kIn.placeholder = 'sk-…';
    kIn.style.cssText = 'width:100%;margin-top:10px;padding:10px;border-radius:8px;border:1px solid var(--line);background:var(--bg);color:var(--fg);font-size:13px;box-sizing:border-box;';
    call('getApiKeyMasked').then(function (m) {
      if (m) kIn.placeholder = m + '（已保存，重填可覆盖）';
    });
    keyCard.appendChild(kIn);

    var kBtn = document.createElement('button');
    kBtn.className = 'btn-primary';
    kBtn.style.cssText = 'margin-top:10px;padding:8px 16px;font-size:13px;';
    kBtn.textContent = '保存';
    kBtn.onclick = function () {
      var v = kIn.value.trim();
      if (!v) { kd.textContent = '请先粘贴 key'; return; }
      call('setApiKey', v).then(function (r) {
        kd.textContent = r + '。点「网关 → 重启」后生效';
        kIn.value = '';
      }).catch(function (e) { kd.textContent = '失败: ' + e.message; });
    };
    keyCard.appendChild(kBtn);
    subContent.appendChild(keyCard);

    subContent.appendChild(card('对话设置', '保留最近 12 条消息作为上下文', ''));
    subContent.appendChild(card('清除所有会话', '删除本机保存的全部对话记录', '', {
      btn: '清除', danger: true, onTap: function () {
        call('clearSessions').then(function () {
          subContent.querySelectorAll('.card')[1].querySelector('.card-desc').textContent = '已清除';
        });
      }
    }));

    // 崩溃诊断
    var diag = document.createElement('div');
    diag.className = 'card';
    var dt = document.createElement('div');
    dt.className = 'card-title';
    dt.textContent = '崩溃日志';
    diag.appendChild(dt);

    var dd = document.createElement('div');
    dd.className = 'card-desc';
    dd.textContent = '如果应用闪退过，这里能看到原因';
    diag.appendChild(dd);

    var out = document.createElement('pre');
    out.style.cssText = 'margin-top:10px;padding:10px;background:var(--bg);border-radius:8px;font-size:11px;line-height:1.5;max-height:240px;overflow:auto;white-space:pre-wrap;word-break:break-all;display:none;';
    diag.appendChild(out);

    var brow = document.createElement('div');
    brow.style.cssText = 'display:flex;gap:8px;margin-top:10px;flex-wrap:wrap;';

    // 【2026-11-25】导出完整日志到 Download。
    // 存在理由：App 私有目录跨应用读不到（SELinux drwx------ 双重卡死），
    // 界面日志区又会截断，排障最关键的一行永远看不到尾巴。
    var bExport = document.createElement('button');
    bExport.className = 'btn-primary';
    bExport.style.cssText = 'padding:8px 16px;font-size:13px;';
    bExport.textContent = '导出日志';
    bExport.onclick = function () {
      bExport.disabled = true;
      call('exportLog').then(function (p) {
        var s = String(p || '');
        out.textContent = (s.indexOf('ERR') === 0)
          ? ('导出失败: ' + s)
          : ('已导出到手机存储:\n' + s + '\n\n用文件管理器进 Download 就能看到。');
        out.style.display = '';
        bExport.disabled = false;
      }).catch(function (e) {
        out.textContent = '导出异常: ' + e;
        out.style.display = '';
        bExport.disabled = false;
      });
    };
    brow.appendChild(bExport);

    var bShow = document.createElement('button');
    bShow.className = 'btn-primary';
    bShow.style.cssText = 'padding:8px 16px;font-size:13px;';
    bShow.textContent = '查看';
    bShow.onclick = function () {
      call('lastStage').then(function (st) {
        call('crashLog').then(function (log) {
          call('memInfo').then(function (mem) {
            var txt = '最后阶段: ' + (st || '(无)') + '\n\n内存: ' + (mem || '?') + '\n\n' + (log || '(无崩溃记录)');
            out.textContent = txt;
            out.style.display = '';
          }).catch(function () {
            out.textContent = '最后阶段: ' + (st || '(无)') + '\n\n' + (log || '(无崩溃记录)');
            out.style.display = '';
          });
        });
      });
    };

    var bCopy = document.createElement('button');
    bCopy.className = 'btn-primary';
    bCopy.style.cssText = 'padding:8px 16px;font-size:13px;background:var(--bg-3);';
    bCopy.textContent = '复制';
    bCopy.onclick = function () {
      if (!out.textContent) { bShow.onclick(); setTimeout(bCopy.onclick, 400); return; }
      var ta = document.createElement('textarea');
      ta.value = out.textContent;
      document.body.appendChild(ta);
      ta.select();
      try { document.execCommand('copy'); bCopy.textContent = '已复制'; } catch (e) {}
      document.body.removeChild(ta);
      setTimeout(function () { bCopy.textContent = '复制'; }, 1500);
    };

    brow.appendChild(bShow);
    brow.appendChild(bCopy);
    diag.appendChild(brow);
    subContent.appendChild(diag);
  }

  // ---------- 网关 ----------
  // 目的：不用翻日志就知道「手」到底连上没有。
  // 硬事实一共四层，从外到内：
  //   ① 进程活没活 ② 端口通不通 ③ token 对不对（/health 401 vs 200）
  //   ④ 一轮真实对话成不成（真跑 agent，会花几秒）
  function renderGateway() {
    subContent.innerHTML = '';

    var statusCard = card('内嵌网关', '正在检查…', '');
    subContent.appendChild(statusCard);
    var descEl = statusCard.querySelector('.card-desc');

    var detailCard = document.createElement('div');
    detailCard.className = 'card';
    var dTitle = document.createElement('div');
    dTitle.className = 'card-title';
    dTitle.textContent = '链路明细';
    detailCard.appendChild(dTitle);
    var dPre = document.createElement('pre');
    dPre.style.cssText = 'margin-top:10px;padding:10px;background:var(--bg);border-radius:8px;' +
      'font-size:11px;line-height:1.6;max-height:240px;overflow:auto;' +
      'white-space:pre-wrap;word-break:break-all;color:var(--fg-dim);';
    dPre.textContent = '点「刷新」查看';
    detailCard.appendChild(dPre);
    subContent.appendChild(detailCard);

    // 测试对话
    var testCard = card('测试对话', '真的发一句话给网关，看回不回', '', {
      btn: '测试',
      onTap: function () {
        testCard.querySelector('.card-desc').textContent = '正在等回复…';
        call('gwTest').then(function (r) {
          var s = String(r || '');
          testCard.querySelector('.card-desc').textContent = s.slice(0, 200);
        }).catch(function (e) {
          testCard.querySelector('.card-desc').textContent = '失败: ' + e.message;
        });
      }
    });
    subContent.appendChild(testCard);

    // Agent 开关
    var toggleCard = card('工具能力', '关掉后只用语内置模型，不连网关', '', {
      btn: '切换',
      onTap: function () {
        call('agentEnabled').then(function (on) {
          call('setAgentEnabled', !on).then(function () {
            toggleCard.querySelector('.card-desc').textContent = !on ? '已开启（有工具）' : '已关闭（仅聊天）';
            refresh();
          });
        });
      }
    });
    subContent.appendChild(toggleCard);

    // 启动/重启网关
    var startCard = card('启动网关', '没跑起来就点这里。首次要释放运行时，可能几十秒', '', {
      btn: '启动',
      onTap: function () {
        startCard.querySelector('.card-desc').textContent = '正在启动，请稍等…';
        call('gwStart').then(function (r) {
          startCard.querySelector('.card-desc').textContent = String(r || '').slice(0, 200);
          refresh();
        }).catch(function (e) {
          startCard.querySelector('.card-desc').textContent = '异常: ' + e.message;
        });
      }
    });
    subContent.appendChild(startCard);

    var refreshCard = card('刷新状态', '', '', {
      btn: '刷新',
      onTap: refresh
    });
    subContent.appendChild(refreshCard);

    function refresh() {
      descEl.textContent = '正在检查…';
      call('gwInfo').then(function (json) {
        var o;
        try { o = JSON.parse(String(json || '{}')); } catch (e) { o = {}; }
        var alive = o.proc === true;
        var probe = o.probe === true;
        var health = String(o.health || '?');
        var head = alive ? (probe ? '运行中' : '进程在，端口不通') : '未运行';
        descEl.textContent = head + '  ·  ' + health + '  ·  端口 ' + (o.port || '?');
        // 一直没跑起来就把启动轨迹摆到卡片上，不用展开明细
        if (!alive && !probe) {
          descEl.textContent = head + '  ·  ' + (o.steps || '未尝试启动');
        }
        var lines = [];
        lines.push('进程: ' + (alive ? '活' : '停'));
        lines.push('端口: ' + (o.port || '?') + ' → ' + health);
        lines.push('端点: /v1/chat/completions ' + (o.chatEndpoint ? '已开' : '未开'));
        lines.push('token: ' + (o.tokenHint || '(空)'));
        lines.push('运行时已释放: ' + (o.extracted ? '是' : '否'));
        lines.push('配置文件: ' + (o.hasConfig ? '有' : '无'));
        lines.push('启动轨迹: ' + (o.steps || '-'));
        lines.push('运行时文件数: ' + (o.runtimeFiles != null ? o.runtimeFiles : '?'));
        lines.push('路径: ' + (o.home || '?'));
        lines.push('上一轮: ' + (o.lastNote || '-'));
        if (o.err) lines.push('错误: ' + o.err);
        if (o.logTail) { lines.push(''); lines.push('— 网关日志尾部 —'); lines.push(o.logTail); }
        dPre.textContent = lines.join('\n');
        call('agentEnabled').then(function (on) {
          toggleCard.querySelector('.card-desc').textContent = on ? '已开启（有工具）' : '已关闭（仅聊天）';
        }).catch(function () {});
      }).catch(function (e) {
        descEl.textContent = '读取失败: ' + e.message;
      });
    }
    refresh();
  }

  function renderAbout() {
    subContent.innerHTML = '';
    subContent.appendChild(card('永无止境', '版本 1.2.0', '本地智能助手，所有对话留在本机'));
    subContent.appendChild(card('引擎', 'llama.cpp · GGUF', '为移动设备优化的本地推理引擎'));
    // 模型名来自 modelInfo（由真实 .gguf 文件名推得），不再写死型号——之前写死 0.6B 而实际跑 1.7B 就是文案 bug
    call('modelInfo').then(function (json) {
      var info = {};
      try { info = JSON.parse(json || '{}'); } catch (e) {}
      var name = info.name || '未检测到模型';
      var sub = info.ready ? '已加载 · ' + name : (info.path ? '已释放 · ' + name : '在「模型」页加载内置模型');
      subContent.appendChild(card('模型', name, sub));
    }).catch(function () {
      subContent.appendChild(card('模型', '未检测到模型', '在「模型」页加载内置模型'));
    });
  }

  function card(title, desc, sub, opts) {
    opts = opts || {};
    var d = document.createElement('div');
    d.className = 'card';

    var row = document.createElement('div');
    row.className = 'card-row';

    var left = document.createElement('div');
    left.style.flex = '1';
    left.style.minWidth = '0';

    var t = document.createElement('div');
    t.className = 'card-title';
    t.textContent = title;
    left.appendChild(t);

    if (desc) {
      var de = document.createElement('div');
      de.className = 'card-desc';
      de.textContent = desc;
      left.appendChild(de);
    }
    if (sub) {
      var se = document.createElement('div');
      se.className = 'card-desc';
      se.style.opacity = '.65';
      se.textContent = sub;
      left.appendChild(se);
    }

    row.appendChild(left);

    if (opts.btn) {
      var b = document.createElement('button');
      b.className = 'btn-primary' + (opts.danger ? ' btn-danger' : '');
      b.style.padding = '8px 16px';
      b.style.fontSize = '13px';
      b.textContent = opts.btn;
      b.onclick = opts.onTap;
      row.appendChild(b);
    }

    d.appendChild(row);
    return d;
  }

  // ---------- 返回键 ----------
  window.__onBack = function () {
    if (drawer.classList.contains('show')) { closeDrawer(); return true; }
    if (subpage.classList.contains('show')) { subpage.classList.remove('show'); return true; }
    return false;
  };

  // 主界面的「释放内置模型」按钮
  var releaseBtn = $('btnRelease');
  if (releaseBtn) releaseBtn.onclick = function () { loadModel(); };

  // ---------- 启动 ----------
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }

  // 顶栏网关状态：进前台就刷一次，之后每 5 秒一次（页面转后台自动暂停，不浪费电）
  setInterval(function () {
    if (document.hidden) return;
    if (!mainPage.classList.contains('active')) return;
    refreshGwPill();
  }, 5000);
  document.addEventListener('visibilitychange', function () {
    if (!document.hidden && mainPage.classList.contains('active')) refreshGwPill();
  });
})();

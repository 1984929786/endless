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
  // 2026-12-02：Markdown 渲染。md.js 加载失败时回退到 esc，不影响可用。
  // 2026-12-02：把正文里的「（正在执行：X）」剥成过程行。steps.js 加载失败时原样返回。
  function splitSteps(t) {
    try {
      if (window.YWZJ_STEPS && window.YWZJ_STEPS.split) return window.YWZJ_STEPS.split(t);
    } catch (e) { }
    return { text: t, steps: [] };
  }

  function mdOf(t) {
    try {
      if (window.YWZJ_MD && window.YWZJ_MD.md) return window.YWZJ_MD.md(t);
    } catch (e) { }
    return C.esc(t || '');
  }

  // 2026-12-02：过程行 —— 让用户看到"它在干什么"（搜索/思考/工具），
  // 不再是长时间空白然后整段蹦出。steps 是 [{t:'search', s:'正在搜索…'}, ...]
  function stepsHtml(m) {
    if (!m || !m.steps || !m.steps.length) return '';
    var live = m.streaming;
    var h = '<div class="steps' + (live ? ' live' : '') + '">';
    m.steps.forEach(function (s) {
      var cls = 'st' + (s.err ? ' bad' : '') + (s.done ? ' ok' : '');
      var txt = s.s || '';
      // 2026-12-05：未完成的工具行加「已跑 Ns」。
      //   网关在工具执行期里不发任何字节，光靠（streaming）的光标用户不知道它还在不在。
      if (s.tool && !s.done) {
        var dd = s.t0 ? Math.max(0, Math.floor((Date.now() - s.t0) / 1000)) : -1;
        if (dd >= 1) txt = (txt.replace(/…$/, '') || txt) + ' · 已跑 ' + dd + 's';
      }
      h += '<div class="' + cls + '">' + C.esc(txt) + '</div>';
    });
    h += '</div>';
    return h;
  }

  function msgHtml(m, streaming) {
    var isUser = m.role === 'user';
    var body = '';
    if (m.err) {
      body = '<div class="err">' + C.esc(m.err) + '</div>';
    } else {
      if (m.rsn) {
        body += '<div class="rsn" data-rsn>' + C.esc(m.rsn) + '</div>';
      }
      body += stepsHtml(m);
      // 2026-12-02：用户消息不需要 Markdown（直接原样），助手回复走 md()
      body += (isUser ? C.esc(m.text || '') : mdOf(m.text));
      // 2026-12-02：联网检索回执默认不显示（道友要求关掉）。
      // 检索本身还在做（给模型当事实依据），只是不再往气泡里塞一坨链接。
      // 需要调试时把 window.YWZJ.state.showSearch 设成 true 即可重新出现。
      if (!isUser && S.showSearch && m.search && m.search.items && m.search.items.length) {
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
      if (m.imgs && m.imgs.length) {
        for (var ii = 0; ii < m.imgs.length; ii++) body += '<img src="' + C.esc(m.imgs[ii]) + '" alt="图片">';
      } else if (m.img) body += '<img src="' + C.esc(m.img) + '" alt="图片">';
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
      body += stepsHtml(last);
      body += (isUser ? C.esc(last.text || '') : mdOf(last.text));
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
    try { if (window.YWZJ_STEPS && window.YWZJ_STEPS.reset) window.YWZJ_STEPS.reset(); } catch (e) {}
    var inp = C.$('#inp');
    var text = (inp.value || '').trim();
    // 2026-12-01：只有图片、没有文字也允许发送
    if (!text && !(S.picks && S.picks.length)) return;
    if (S.busy) { stop(); return; }
    if (!S.brain.id) {
      C.toast('先去「脑」里选一个模型');
      Y.pages.openBrain();
      return;
    }
    // 2026-12-02 卡顿根因（道友：点发送明显停顿）：
    // C.call 是 WebView 的同步 JS 桥调用，会阻塞 UI 线程。这里每发一条消息
    // 串行跑了两个同步调用：gateway.status + chat.send。
    //   - status 只是一道额外的健康检查，不值 100ms 级阻塞 → 删掉，
    //     真网关死了 send 会返回错误，下面的 !r.ok 分支会报。
    //   - chat.send 本身在 native 侧已经 pool.execute 异步跑，但搜索
    //     （bing→百度→sogou）是同步的，如果开着联网会卡 1~3 秒 → 改成
    //     「先把气泡上屏，再发」：用户点完立刻看到自己那条消息。
    inp.value = '';
    inp.style.height = 'auto';
    var picks = (S.picks || []).slice();
    S.picks = []; S.frames = null; S.framesLabel = '';
    if (Y.chat.clearPick) Y.chat.clearPick();
    var imgData = picks.map(function (p) { return p.data; });
    S.messages.push({ role: 'user', text: text, img: imgData[0] || '', imgs: imgData });
    // 2026-12-01：不管原生侧回不来回来，这条用户消息必须留住（/new 分支以前会整条丢）
    S.busy = true;
    renderAll();
    setSendBtn(true);

    var mode = S.brain.cap === 'openai' && !S.gw.running ? 'direct' : 'auto';
    // 多图：第一张走 image 字段（兼容旧路径），其余走 images 数组
    var extra = picks.length > 1 ? picks.slice(1).map(function (x) { return x.path; }) : [];
    // 2026-12-02：改调 sendAsync。它只建句柄、立刻返回 id，搜索和发起请求
    // 都丢到原生后台线程 —— 点发送不再阻塞 UI（以前同步跑搜索会卡 1~3 秒）。
    // 2026-12-03：用户这句话同时落进当天记忆流水（memory/YYYY-MM-DD.md），
    // 这样「上一轮说过什么」在开新会话后仍然记得，不再每轮从零开始。
    try { C.call('mem', 'daily', { text: '用户：' + String(text || '').slice(0, 200) }); } catch (e) {}
    // 2026-12-03：每发一次消息顺手看一眼有没有待批命令。
    // 模型在后台"申请"跑命令时不会打断对话，用户下一次开口就能看到审批条 —— 不打断、也不漏。
    try { if (window.Y && window.Y.pollApprovals) window.Y.pollApprovals(); } catch (e) {}
    var r = C.call('chat', 'sendAsync', {
      sessionId: S.sessionId, text: text, mode: mode,
      model: S.brain.id + '/' + S.brain.model,
      image: picks.length ? picks[0].path : '', mime: picks.length ? picks[0].mime : '',
      images: extra,
      web: !!S.web
    });
    if (!r.ok && /网关未运行|not running|gateway/i.test(r.err || '')) {
      // 网关真的没起来：这才是需要提醒的场景（以前是提前查 status，现在由错误反推）
      Y.pages.refreshStatus();
    }
    if (!r.ok) {
      S.messages.push({ role: 'agent', text: '', err: r.err || '发送失败' });
      S.busy = false; renderAll(); setSendBtn(false);
      return;
    }
    // 2026-12-01：原生侧可能分配了新会话 id（短 id），必须同步回来，
    // 否则后面补读会话记录会用旧 id → 永远读不到
    // 2026-12-05：必须走 C.setSessionId（同时落 localStorage），否则刷新就丢。
    if (r.sessionId) C.setSessionId(r.sessionId);
    S.streamId = r.id;
    S.strategy = r.strategy || 'auto';
    var agentMsg = { role: 'agent', text: '', rsn: '', streaming: true };
    // 2026-12-02：不再挂检索回执到气泡（道友要求关掉）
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

    // 2026-12-05 修根：以前这里从不看 r.error。原生侧其实已经把真实失败原因写进了 error
    // （请求超时、HTTP 401、网关返回 4xx、工具循环抛异常……）。前端一律不读，
    // 于是所有失败都被后面的「没吐字就探网关」分支误报成「网关未运行」。
    // 道友就是这样看到：消息明明回得了，界面却报网关挂 —— 两个错同时存在。
    // 现在：原生的错误先原样展示，不再改写成别的原因。
    if (r.error) {
      finish(m, String(r.error));
      return;
    }

    // 2026-12-05 修假警：之前的判据是「3 次轮询没吐字 + status 说 running=false」→ 直接判死。
    // 但道友实测：每次轮询间隔只有 0.26~1.2 秒，3 次≈1.5 秒。模型一轮带工具的思考
    // 往往要几秒到几十秒，中间一个字都不吐。而 status 那一下恰好撞上
    // 守夜/重启窗口（或者请求正把 CPU 占满、本机探活超时）就返回 running=false。
    // 结果：消息已经发到了、模型也回了（日志里 08:18:20 就有完整回复），
    // 界面却仍然报「网关未运行」—— 假死。
    // 现在的三条：
    //   ① 冷却够长（至少 12 秒 / 8 次轮询），短延迟不算死
    //   ② 必须是 running=false 且 procAlive=false（进程真没了，不是端口探活失败）
    //   ③ 判死前再等 1 次确认（避开重启瞬间的单次抖动）
    if (!r.text && !r.started && n >= 8 && !r.done
        && Date.now() - (t0 || 0) > 12000) {
      var live2 = C.call('gateway', 'status', {});
      var reallyDead = live2 && live2.ok && !live2.running && live2.procAlive === false;
      if (reallyDead && !m._confirmDead) {
        // 第一次怀疑：先不判死，再等一轮确认（重启/拉起只要 1~2 秒，能自己缓过来）
        m._confirmDead = true;
        setTimeout(function () { poll(id, t0, n + 1); }, 1500);
        return;
      }
      if (reallyDead) {
        finish(m, '网关未运行，消息没发出去。去设置里启动网关后重发');
        return;
      }
      m._confirmDead = false;
    }

    // ---- 分段揭晓（2026-12-01）----
    // 网关会话 / CLI 策略是「跑完一次性拿全文」，用户看到的是长时间转圈然后整段蹦出来。
    // 真流式（direct）不动；其余策略把全文分帧吐出来，像在打字。
    // 2026-12-02：过程行（steps）要比正文更早出现 —— 搜索/思考时就上屏，
    // 用户不该对着一片空白等。steps 变了就立即重绘，不走打字机节流。
    var stepsChanged = false;
    var stepsSig = (r.steps || []).map(function (s) { return (s.s || '') + (s.done ? '1' : '0') + (s.err ? 'E' : ''); }).join('|');
    if (stepsSig && stepsSig !== (m._stepsSig || '')) {
      m.steps = r.steps || [];
      m._stepsSig = stepsSig;
      stepsChanged = true;
    } else if (!m.steps && r.steps && r.steps.length) {
      m.steps = r.steps; stepsChanged = true;
    }
    if (stepsChanged) patchLast();

    if (S.strategy === 'direct') {
      m.text = r.text || '';
      m.rsn = r.reasoning || '';
    } else {
      var full = r.text || '';
      if (!m.rsn && r.reasoning) m.rsn = r.reasoning;
      if (!m._type) { m._type = { shown: (m.text || '').length, target: 0, at: 0 }; }
      // 2026-12-05：先把全文拆成「过程行 + 正文」，打字机只管正文。
      //   以前用 full.length（含 <<WZJ:...>> 标记）当目标，标记一多就白等。
      var spFull = splitSteps(full);
      var plain = spFull.text;
      if (plain.length > m._type.target) m._type.target = plain.length;
      if (m._type.shown < plain.length) {
        // 2026-12-05 修：以前每帧只吐 2~6 字，而帧间隔 130ms（轮询间隔）——
        // 一秒只能出 15~45 字。道友的原话是「1 秒输出几个文字？？？」。
        // 病根是把「非流式策略（网关会话/CLI 一次性拿全文）」的打字机效果，
        // 用在了本来就有流的场景上 —— 平白把快的东西拖慢。
        // 现在：按剩余量狠狠加速，一帧直接把「本该已经出现的部分」补齐；
        // 只有剩下很少时留一点打字节奏。抖屏由 patchLast 局部重绘兜着，不会整页闪。
        var remain = plain.length - m._type.shown;
        var step;
        if (remain > 200) step = remain;        // 落后很多：一帧追平，不做动画
        else if (remain > 60) step = Math.ceil(remain / 2);
        else if (remain > 12) step = 8;
        else step = 3;
        m._type.shown = Math.min(plain.length, m._type.shown + step);
      }
      // 2026-12-02：网关把工具调用写成正文「（正在执行：web_search）」。
      // 直接当文字显示 → 用户只看到一堆括号，看不出它在干活。
      // 这里剥成过程行（.steps），正文只留真正要说的话。
      // 2026-12-05：过程行已在上面拆好了（spFull），这里不再重拆一遍。
      var sp = { text: plain.slice(0, m._type.shown), steps: spFull.steps };
      m.text = sp.text;
      // 2026-12-05 修：这里以前是 `m.steps = sp.steps`，会把原生侧传下来的步骤**整个覆盖掉**。
      // 而原生侧（StreamHandle.snapshot）才是真正的过程来源：
      // 「第 N 轮 · 调 exec」「已发出，等模型回应」这些全在那边。
      // 一旦正文里恰好也剥出两句括号，原生那份就全没了 —— 这就昰「看不到过程」的原因之一。
      // 现在：正文剥出来的只能**补到后面**，不许覆盖原生已有步骤。
      if (sp.steps.length) {
        // 2026-12-05 重写（道友实测：过程区只有一行「思考中」，工具干了什么看不见）：
        //   WZJ 标记里带的才是真实进度（哪个工具、跑多久、完成没）。
        //   原生侧 steps 只有「已交给网关」「思考中… 已等 Ns」这类心跳。
        //   以前的做法是「原生为准，WZJ 往后追加」，结果每帧都把同样的 WZJ 行再 push 一遍，
        //   而且排在心跳后面，看起来就像没有工具进度。
        //   现在：
        //     · WZJ 已开始（见过 tool 标记）→ 以 WZJ 为准（它是真过程），只把心跳里
        //       「网关/模型/输出」这类仍相关的最后一条接在后面。
        //     · 还没见过 WZJ → 用原生心跳（不要让界面空白）。
        m.steps = sp.steps.slice();
        var sawTool = false;
        for (var si = 0; si < sp.steps.length; si++) { if (sp.steps[si].tool) { sawTool = true; break; } }
        if (!sawTool) {
          var nat = (r.steps || []);
          if (nat.length) {
            var last = nat[nat.length - 1];
            // 心跳行接在最后，让用户知道「还在等」而不是「卡死了」
            if (last && last.s) m.steps.push({ s: last.s, done: !!last.done, err: !!last.err });
          }
        }
      }
      if (m._type.shown < m._type.target || !r.done) {
        if (Date.now() - m._type.at > 16) { m._type.at = Date.now(); patchLast(); }
      } else {
        patchLast();
      }
    }

    if (r.done) {
      // 打字机还没吐完 → 先别收尾，等它吐完（最多再等 2 秒）
      var donePlain = (S.strategy === 'direct') ? (r.text || '') : splitSteps(r.text || '').text;
      if (S.strategy !== 'direct' && m._type && m._type.shown < donePlain.length && Date.now() - (m._t0 || 0) < 2000) {
        if (!m._t0) m._t0 = Date.now();
        setTimeout(function () { poll(id, t0, n + 1); }, 24);
        return;
      }
      m.text = donePlain || m.text || '';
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
    // 2026-12-05 修（道友实测：秒表几秒才跳一下，不像在跑）：
    //   以前 wait 会随轮询次数逐步放宽到 900ms，而界面上的「已跑 Ns」「模型思考中… 已等 Ns」
    //   完全靠这轮轮询去重绘。间隔一放宽，秒表就变成几秒才动一下。
    // 现在：轮询一律固定 130ms（只读本地快照，代价很小），秒数才能每秒跳；
    //   收尾时 finish() 会把定时器停掉，不会无限轮。
    var wait = POLL_MS;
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
    try { if (window.YWZJ_STEPS && window.YWZJ_STEPS.reset) window.YWZJ_STEPS.reset(); } catch (e) {}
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
    // 2026-12-05 真 bug：原来这里 `b.textContent = busy ? '■' : '↑'`
    //   直接把按钮内容**整体替掉** → 纸飞机 SVG 被删，变成文字 ↑（道友截图二）。
    //   现在只换里面的图形，不碰按钮本身。
    if (busy) b.innerHTML = '<svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><rect x="6" y="6" width="12" height="12" rx="2" fill="currentColor"/></svg>';
    else b.innerHTML = '<svg viewBox="0 0 24 24" width="19" height="19" aria-hidden="true"><path d="M2.5 21.5 22 12 2.5 2.5 2.5 10l13 2-13 2z" fill="currentColor"/></svg>';
  }

  // ---------- 会话 ----------
  function cancelInflight() {
    if (S.streamId) { try { C.call('chat', 'abort', {}); } catch (e) {} }
    S.streamId = null;
    S.busy = false;
    setSendBtn(false);
  }

  function loadSession(id) {
    cancelInflight();
    var r = C.call('session', 'load', { id: id });
    // 2026-12-05：走统一入口，不再直写 S.sessionId。
    // 旧代码这里写的是 localStorage 的 'ywzj_last_session'，
    // 而 core.js 读的是 'ywzj.sessionId' —— 两套键互不相识，等于白存。
    C.setSessionId(id);
    S.messages = [];
    if (r.ok && r.messages) {
      for (var i = 0; i < r.messages.length; i++) {
        var m = r.messages[i];
        var mi = { role: m.role === 'user' ? 'user' : 'agent', text: m.content || '' };
        // 2026-12-03 修复「历史只显示用户发言、不显示回复」：
        // 以前 loadSession 拿到 role=assistant 的消息却直接原样推入，
        // 渲染端只认 user/agent 两种 —— assistant 被当成未知角色 → 气泡不画或画空。
        if (m.img) mi.img = m.img;
        S.messages.push(mi);
      }
    }
    renderAll();
  }

  function newSession() {
    cancelInflight();
    var r = C.call('session', 'new', {});
    var id = (r.ok && r.id) ? r.id : '';
    // 用户显式点「新对话」才允许换会话号（这是唯一允许换的地方）
    if (id) C.setSessionId(id);
    S.messages = [];
    renderAll();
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

  // ---------- 发图（2026-12-18 支持一次选多张） ----------
  // 路径：系统选择器（multiple）→ 逐张 FileReader 读 base64 → 原生落盘 → send 带本地路径数组
  // S.picks = [{path,data,mime}]，最多 9 张（别一次塞爆上下文）。
  // 视频仍单选：抽 5 帧当成多张图（frames）。
  var MAX_PICKS = 9;
  function pickArr() { return S.picks || (S.picks = []); }
  function bindPick() {
    var btn = C.$('#btnImg'), inp = C.$('#pickFile');
    // 2026-12-02：联网开关按钮已移除（道友：多了反而拥挤）。
    // 检索改为“本轮需要时自动做”：发送时由原生侧判断/默认开启。S.web 保留成员，默认 true。
    if (!btn || !inp) return;
    btn.addEventListener('click', function () { inp.value = ''; inp.click(); });
    inp.addEventListener('change', function () {
      var files = inp.files ? Array.prototype.slice.call(inp.files) : [];
      if (!files.length) return;
      if (files.length === 1 && (files[0].type || '').indexOf('video/') === 0) {
        var vf = files[0];
        if (vf.size > 200 * 1024 * 1024) { C.toast('视频太大（限 200MB）'); return; }
        C.toast('正在取画面…');
        var vr = new FileReader();
        vr.onload = function () {
          var r = C.call('chat', 'attachVideo', { data: String(vr.result || '') });
          if (!r || !r.ok) { C.toast('视频处理失败：' + ((r && r.err) || '')); return; }
          if (!r.count) { C.toast('没能从视频里取到画面'); return; }
          S.frames = r.frames; S.framesLabel = '视频 ' + r.count + ' 帧';
          S.picks = r.frames.map(function (x) { return { path: x.path, data: x.data, mime: 'image/jpeg' }; });
          showPick();
        };
        vr.onerror = function () { C.toast('读取视频失败'); };
        vr.readAsDataURL(vf);
        return;
      }
      var arr = pickArr();
      files.forEach(function (f) {
        if (arr.length >= MAX_PICKS) { C.toast('最多 ' + MAX_PICKS + ' 张'); return; }
        if (f.size > 12 * 1024 * 1024) { C.toast('图片太大（限 12MB，已跳过 ' + (f.name || '') + '）'); return; }
        var fr = new FileReader();
        fr.onload = function () {
          var data = String(fr.result || '');
          var r = C.call('chat', 'attach', { data: data, mime: f.type || 'image/jpeg' });
          if (!r || !r.ok) { C.toast('读取图片失败：' + ((r && r.err) || '')); return; }
          arr.push({ path: r.path, data: (r.data || data), mime: f.type || 'image/jpeg' });
          showPick();
        };
        fr.onerror = function () { C.toast('读取图片失败'); };
        fr.readAsDataURL(f);
      });
    });
  }

  function showPick() {
    var wrap = C.$('#pickWrap'), box = C.$('#pickImg');
    if (!wrap || !box) return;
    var arr = pickArr();
    if (!arr.length && !S.frames) { wrap.hidden = true; box.innerHTML = ''; return; }
    wrap.hidden = false;
    var h = '';
    arr.forEach(function (p, i) {
      h += '<div class="pitem"><img src="' + p.data + '"><div class="x" data-i="' + i + '">×</div></div>';
    });
    if (S.framesLabel) h += '<div class="tag">' + S.framesLabel + '</div>';
    box.innerHTML = h;
    Array.prototype.forEach.call(box.querySelectorAll('.x'), function (x) {
      x.addEventListener('click', function () {
        var i = parseInt(x.getAttribute('data-i'), 10);
        S.picks = pickArr().filter(function (_, k) { return k !== i; });
        if (!S.picks.length) { S.frames = null; S.framesLabel = ''; }
        showPick();
      });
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

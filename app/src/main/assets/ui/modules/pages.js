/**
 * pages.js — 视图切换：会话侧栏 / 脑 / 编辑脑 / 设置
 */
(function () {
  'use strict';
  var Y = window.YWZJ, C = Y.core, S = Y.state;

  var stack = [];

  function showView(id, push) {
    ['viewChat', 'viewBrain', 'viewEdit', 'viewSet'].forEach(function (v) {
      var el = document.getElementById(v);
      if (el) el.hidden = (v !== id);
    });
    C.$('#orb').classList.toggle('hidden', id !== 'viewChat');
    if (push) stack.push(id);
  }

  function back() {
    stack.pop();
    var prev = stack.length ? stack[stack.length - 1] : 'viewChat';
    showView(prev, false);
    if (prev === 'viewChat') refreshStatus();
  }

  function openSessions() {
    C.$('#side').classList.add('open');
    // 每次打开都回到普通浏览模式（从上次的多选态退出）
    if (selMode) { selMode = false; sel = {}; }
    // 2026-12-05：搜索框只绑一次（open 可重复调）
    var qi = C.$('#sesQ');
    if (qi && !qi._bound) {
      qi._bound = true;
      qi.addEventListener('input', function () {
        S.sesQuery = qi.value;
        renderSessions();
      });
    }
    renderSessions();
  }

  function closeSessions() {
    C.$('#side').classList.remove('open');
  }

  // ===== 待批执行（2026-12-03 道友定：shell 可以放，但每次要问我）=====
  // 模型发起的命令只落成一张待批单，绝不自己跑。这里把它顶到屏幕上，
  // 用户点"同意"才真正执行，执行结果（含退出码和输出）也留在同一条里。
  var _approvals = [];
  // 2026-12-03 道友问「现在网关怎么回事」，界面只给了一个红点。
  // 以后起不来/掉了，直接把原因写在聊天页顶部：崩在哪、最后一条日志、连拉几次都失败。
  function renderGwBar() {
    var el = document.getElementById('gwbar');
    if (!el) return;
    try {
      var r = C.call('gw', 'diag', {});
      renderApprovals();
      {
        var d = (r && r.data) || {};
        var msg = '';
        if (!d.running) {
          msg = '网关未运行';
          if (d.err) msg += '：' + d.err;
          if (d.crash) msg += '\n上次崩溃：' + d.crash;
        }
        if (d.restarts > 0 && !d.running) msg += '\n已自动拉起 ' + d.restarts + ' 次';
        if (msg) { el.textContent = msg; el.classList.add('on'); }
        else { el.textContent = ''; el.classList.remove('on'); }
      }
    } catch (e) {}
  }
  Y.renderGwBar = renderGwBar;

  function pollApprovals() {
    var r = C.call('shell', 'list', {});
    _approvals = (r && r.ok && r.items) ? r.items : [];
    renderApprovals();
  }
  function renderApprovals() {
    var el = C.$('#approvals');
    if (!el) return;
    var pend = _approvals.filter(function (x) { return x.state === 'pending'; });
    if (!pend.length) { el.innerHTML = ''; return; }
    el.innerHTML = pend.map(function (x) {
      return '<div class="approval" data-id="' + C.esc(x.id) + '">' +
        '<div class="why">它想执行一条命令 · ' + C.esc(x.why || '未说明原因') + '</div>' +
        '<code>' + C.esc(x.cmd) + '</code>' +
        '<div class="row"><button class="no" data-deny="' + C.esc(x.id) + '">拒绝</button>' +
        '<button class="ok" data-ok="' + C.esc(x.id) + '">同意并执行</button></div></div>';
    }).join('');
    C.$all('#approvals [data-ok]').forEach(function (b) {
      b.addEventListener('click', function () {
        var id = b.getAttribute('data-ok');
        b.textContent = '执行中…'; b.disabled = true;
        var r = C.call('shell', 'approve', { id: id, timeout: 60 });
        var box = b.closest('.approval');
        var out = document.createElement('div');
        out.className = 'out';
        out.textContent = (r && r.ok ? '退出码 ' + r.code : '失败：' + ((r && r.err) || '未知')) + '\n' + ((r && r.out) || '');
        box.appendChild(out);
        setTimeout(pollApprovals, 1200);
      });
    });
    C.$all('#approvals [data-deny]').forEach(function (b) {
      b.addEventListener('click', function () {
        C.call('shell', 'deny', { id: b.getAttribute('data-deny') });
        pollApprovals();
      });
    });
  }
  window.Y = window.Y || {};
  window.Y.pollApprovals = pollApprovals;

  // ===== 会话多选删除（2026-12-12 道友要求）=====
  // 长按任意会话 → 进入多选；点「全选」按钮可全选/取消；每项左侧出现勾选框，
  // 底部出现「删除选中 N 条」。默认单击仍是「打开该会话」。
  var selMode = false;
  var sel = {};

  function selCount() { var n = 0; for (var k in sel) if (sel[k]) n++; return n; }
  function exitSel() {
    selMode = false; sel = {};
    renderSelBar();
    renderSessions();
  }

  var _lastItems = [];
  function selAllState() {
    var ids = _lastItems.map(function (x) { return x.id; });
    if (!ids.length) return 'none';
    var n = 0;
    ids.forEach(function (id) { if (sel[id]) n++; });
    return n === 0 ? 'none' : (n === ids.length ? 'all' : 'some');
  }

  function renderSelBar() {
    var bar = C.$('#sesSelBar');
    if (bar) bar.hidden = !selMode;
    var n = selCount();
    var cnt = C.$('#sesSelCount');
    if (cnt) cnt.textContent = n ? ('已选 ' + n + ' 条') : '选择要删除的会话';
    var all = C.$('#sesSelAll');
    if (all) all.textContent = selAllState() === 'all' ? '取消全选' : '全选';
    var root = C.$('#sideBox');
    if (root) root.classList.toggle('seling', !!selMode);
  }

  function bindSelBar() {
    var all = C.$('#sesSelAll');
    if (all && !all._bound) {
      all._bound = true;
      all.addEventListener('click', function () {
        if (selAllState() === 'all') { sel = {}; }
        else { _lastItems.forEach(function (it) { sel[it.id] = true; }); }
        renderSelBar(); renderSessions();
      });
    }
    var del = C.$('#sesSelDel');
    if (del && !del._bound) {
      del._bound = true;
      del.addEventListener('click', function () {
        var ids = Object.keys(sel).filter(function (k) { return sel[k]; });
        if (!ids.length) { exitSel(); return; }
        if (!window.confirm('删除选中的 ' + ids.length + ' 个会话？\n（只是从列表移除，文件保留可恢复）')) return;
        var okN = 0, badN = 0, curGone = false;
        ids.forEach(function (id) {
          var r = C.call('session', 'delete', { id: id });
          if (r && r.ok) { okN++; if (S.sessionId === id) curGone = true; }
          else badN++;
        });
        C.toast(badN ? ('已删除 ' + okN + '，' + badN + ' 条删不掉') : ('已删除 ' + okN + ' 条'));
        if (curGone) Y.chat.newSession();
        exitSel();
      });
    }
    var cancel = C.$('#sesSelCancel');
    if (cancel && !cancel._bound) {
      cancel._bound = true;
      cancel.addEventListener('click', exitSel);
    }
  }

  function renderSessions() {
    try { pollApprovals(); } catch (e) {}
    try { renderGwBar(); } catch (e) {}
    var r = C.call('session', 'list', {});
    var el = C.$('#sessions');
    if (!r.ok) { el.innerHTML = '<div class="hint" style="padding:16px">' + C.esc(r.err || '读取失败') + '</div>'; return; }
    var items = r.items || [];
    // 2026-12-05：搜索过滤（道友：记录多了不知道哪个是哪个）
    var q = (S.sesQuery || '').trim().toLowerCase();
    if (q) {
      items = items.filter(function (it) {
        return String(it.title || '').toLowerCase().indexOf(q) >= 0;
      });
    }
    _lastItems = items;
    if (!items.length) {
      var tip = q ? ('没找到含「' + C.esc(S.sesQuery) + '」的会话') : '还没有对话<br>点右上角 ＋ 开始';
      el.innerHTML = '<div class="hint" style="padding:16px;text-align:center">' + tip + '</div>';
      renderSelBar();
      return;
    }
    var html = '';
    // 2026-12-05（道友：正在进行的会话没有明显特征）：
    //   当前打开的会话 → 左侧亮条 + 浅蓝底（.on）；
    //   正在跑的那个会话 → 标题前一个跳动小点 + 「进行中」红标（.live）。
    //   两者可能重合（既打开又在跑），这时两个视觉都会出现。
    var liveId = S.busy ? S.sessionId : null;
    items.forEach(function (it) {
      var on = it.id === S.sessionId ? ' on' : '';
      var isLive = liveId && it.id === liveId;
      var picked = selMode && sel[it.id] ? ' picked' : '';
      var cls = 'sitem' + on + (isLive ? ' live' : '') + picked + (selMode ? ' selecting' : '');
      var chk = selMode ? ('<i class="chk">' + (sel[it.id] ? '✓' : '') + '</i>') : '';
      html += '<div class="' + cls + '" data-id="' + C.esc(it.id) + '">' + chk +
        '<div class="t">' + (isLive ? '<i class="dot"></i>' : '') + C.esc(it.title || '新对话') + '</div>' +
        '<div class="m">' + C.esc(C.fmtTime(it.updated)) + ' · ' + (it.count || 0) + ' 条' +
        (isLive ? '<b class="live">进行中</b>' : '') + '</div>' +
        (selMode ? '' : '<button class="sdel" data-del="' + C.esc(it.id) + '" title="删除该会话">×</button>') + '</div>';
    });
    el.innerHTML = html;
    // 2026-12-05：重绘后把搜索词回填，不能每轮刷新就把输入框清掉
    var qi = C.$('#sesQ');
    if (qi && qi.value !== (S.sesQuery || '')) qi.value = S.sesQuery || '';
    C.$all('#sessions .sitem').forEach(function (n) {
      var id = n.getAttribute('data-id');
      // 单击：多选模式下 = 勾选/取消；普通模式 = 打开会话
      n.addEventListener('click', function () {
        if (selMode) {
          if (sel[id]) delete sel[id]; else sel[id] = true;
          renderSelBar(); renderSessions();
          return;
        }
        Y.chat.loadSession(id);
        closeSessions();
      });
      // 长按：进入多选并勾中这一条
      var lpTimer = null;
      n.addEventListener('touchstart', function () {
        if (selMode) return;
        lpTimer = setTimeout(function () {
          selMode = true; sel = {};
          try { if (navigator.vibrate) navigator.vibrate(18); } catch (e) {}
          sel[id] = true;
          renderSelBar(); renderSessions();
        }, 450);
      }, { passive: true });
      ['touchend', 'touchmove', 'touchcancel'].forEach(function (ev) {
        n.addEventListener(ev, function () { if (lpTimer) { clearTimeout(lpTimer); lpTimer = null; } }, { passive: true });
      });
      // 桌面/调试环境用鼠标长按也能进
      n.addEventListener('mousedown', function () {
        if (selMode) return;
        lpTimer = setTimeout(function () {
          selMode = true; sel = {}; sel[id] = true;
          renderSelBar(); renderSessions();
        }, 450);
      });
      ['mouseup', 'mouseleave'].forEach(function (ev) {
        n.addEventListener(ev, function () { if (lpTimer) { clearTimeout(lpTimer); lpTimer = null; } });
      });
    });
    // 2026-12-03：每条会话右侧的删除键。
    // 以前这里「×」是「关闭侧栏」的意思，用户以为是「删掉这条会话」，按了没反应 —— 错觉最伤人。
    // 现在：点 × → 从列表里真的删掉（文件改名为 .deleted，可恢复，不物理删除）。
    C.$all('#sessions .sdel').forEach(function (b) {
      b.addEventListener('click', function (ev) {
        ev.stopPropagation();
        var id = b.getAttribute('data-del');
        if (!id) return;
        if (!window.confirm('删除这条会话？\n（只是从列表移除，文件保留可恢复）')) return;
        var r = C.call('session', 'delete', { id: id });
        if (r && r.ok) {
          C.toast('已删除');
          if (S.sessionId === id) Y.chat.newSession();
          renderSessions();
        } else {
          C.toast((r && r.err) || '删除失败');
        }
      });
    });
    renderSelBar();
  }

  // ---------- 脑 ----------
  function openBrain() {
    showView('viewBrain', true);
    renderBrain();   // 每次进来都重新读 brain.json，别依赖内存里的旧快照
  }

  function capName(cap) {
    return cap === 'native' ? '原生' : cap === 'sdk' ? '插件' : '兼容';
  }

  function renderBrain() {
    var r = C.call('brain', 'list', {});
    if (!r.ok) { C.toast(r.err || '读取失败'); return; }
    var provs = r.providers || [];
    var act = r.active || {};
    var cur = null;
    provs.forEach(function (p) { if (p.id === act.id) cur = p; });
    C.$('#curName').textContent = cur ? cur.name : '未配置';
    C.$('#curProv').textContent = cur ? cur.id : '—';
    C.$('#curModel').textContent = act.model || '—';
    C.$('#curCap').textContent = cur ? capName(cur.cap) : '—';

    var html = '';
    if (!provs.length) {
      html = '<div class="hint" style="padding:16px">还没有配置模型。<br>点「添加」，从预置里选一个（含本地模型），填上 key 即可。</div>';
    } else {
      provs.forEach(function (p) {
        var isOn = p.id === act.id;
        var models = (p.models || []).map(function (m) { return m.id; }).join(' · ');
        html += '<div class="list-item">' +
          '<div class="nm"><b>' + C.esc(p.name) + (isOn ? ' <span style="color:var(--ok);font-size:11px">● 使用中</span>' : '') + '</b>' +
          '<i>' + C.esc(p.baseUrl) + '</i><i>' + C.esc(models) + '</i></div>' +
          '<span class="badge ' + C.esc(p.cap || 'openai') + '">' + capName(p.cap) + '</span>' +
          '<button class="btn mini" data-edit="' + C.esc(p.id) + '">编辑</button>' +
          '<button class="btn mini pri" data-use="' + C.esc(p.id) + '">启用</button>' +
          '</div>';
      });
    }

    // 2026-12-18：本地模型（内置 MNN）是假 provider——所有已下载模型共用一个
    // 「本地模型（MNN）」条目，models 里只放当前激活的那一个。
    // 道友反馈「已配置只显示当前模型」→ 这里把已下载的本地模型全列出来，
    // 点一行即切换（走 brain/localUse，和「本机运行」页的 useMnn 同一条路）。
    var loc = C.call('brain', 'localList', {});
    var items = (loc && loc.ok !== false && loc.items) ? loc.items : [];
    var inst = items.filter(function (it) { return it.installed; });
    if (inst.length) {
      var curId = act.model || '';
      var localOn = act.id === 'mnn-local';
      html += '<div class="hint" style="padding:14px 15px 4px;font-size:12px">已下载的本地模型（点一下切换）</div>';
      inst.forEach(function (it) {
        var on = localOn && it.id === curId;
        html += '<div class="list-item">' +
          '<div class="nm"><b>' + C.esc(it.name) + (on ? ' <span style="color:var(--ok);font-size:11px">● 使用中</span>' : '') + '</b>' +
          '<i>' + C.esc(it.id) + '</i></div>' +
          '<span class="badge openai">本地</span>' +
          '<button class="btn mini' + (on ? '' : ' pri') + '" data-locuse="' + C.esc(it.id) + '" data-locname="' + C.esc(it.name) + '" data-locbytes="' + (it.bytes || 0) + '">' + (on ? '在用' : '切换') + '</button>' +
          '</div>';
      });
    }

    var host = C.$('#brainList');
    host.innerHTML = html;
    C.$all('#brainList [data-use]').forEach(function (b) {
      b.addEventListener('click', function () { useProvider(b.getAttribute('data-use')); });
    });
    C.$all('#brainList [data-edit]').forEach(function (b) {
      b.addEventListener('click', function () { openEdit(b.getAttribute('data-edit')); });
    });
    C.$all('#brainList [data-locuse]').forEach(function (b) {
      b.addEventListener('click', function () {
        switchLocalFromBrain(b.getAttribute('data-locuse'), b.getAttribute('data-locname'), +b.getAttribute('data-locbytes'));
      });
    });
  }

  // 在「已配置」里直接切换本地模型。走 brain/localUse（和「本机运行」页同一条路）。
  function switchLocalFromBrain(id, name, bytes) {
    if (!id) return;
    var r = C.call('brain', 'localUse', { id: id });
    if (r && r.applied) {
      C.toast('已切换到 ' + (name || id));
      S.brain = { id: 'mnn-local', name: '本地模型（MNN）', model: id, cap: 'openai' };
      renderBrain();
      refreshStatus();
    } else {
      C.toast('切换失败：' + ((r && r.err) || 'unknown'));
    }
  }

  function useProvider(id) {
    var r = C.call('brain', 'list', {});
    var prov = null;
    (r.providers || []).forEach(function (p) { if (p.id === id) prov = p; });
    if (!prov) return;
    var defModel = (prov.models && prov.models[0]) ? prov.models[0].id : '';
    // 同上：apply 是同步重启网关，必须放后台，否则界面卡死
    S.brain = { id: id, name: prov.name, model: defModel, cap: prov.cap };
    C.toast('正在切换到「' + prov.name + '」…');
    startApply(id, prov.name, defModel, prov.cap);
    renderBrain();
    refreshStatus();
  }

  // ---------- 编辑 ----------
  var editId = '';
  var editKind = '';   // 'local' | 'api' | ''（编辑已有时不问）

  function openEdit(id) {
    editId = id || '';
    showView('viewEdit', true);
    C.$('#editTitle').textContent = id ? '编辑模型' : '添加模型';
    C.$('#btnDel').style.display = id ? '' : 'none';
    C.$('#probeOut').textContent = '未测试';
    C.$('#fetchHint').textContent = '';
    if (id) {
      // 编辑已有：不问类型，直接显表单（本机模型也当兼容协议用）
      setKind('api', true);
      var r = C.call('brain', 'list', {});
      var p = null;
      (r.providers || []).forEach(function (x) { if (x.id === id) p = x; });
      fill(p || {});
    } else {
      // 新建：先只显两张大卡
      editKind = '';
      C.$('#kindPick').hidden = false;
      C.$('#editForm').hidden = true;
      fill({});
      renderPresets();   // 预先把预设拉好，点“API 服务商”就立刻有东西
    }
  }

  function setKind(kind, quiet) {
    editKind = kind;
    C.$('#kindPick').hidden = true;
    C.$('#editForm').hidden = false;
    // 2026-12-12：第三种「本机运行（内置引擎）」—— 模型跑在 App 内的 MNN 里，不走 HTTP。
    if (kind === 'mnn') {
      C.$('#mnnSec').hidden = false;
      C.$('#scanSec').hidden = true;
      C.$('#presetSec').hidden = true;
      // 包住输入框的 sec 区块：假 DOM 里没有 closest，用预置 id 直接取
      C.$('#secBasic').hidden = true;
      C.$('#secModels').hidden = true;
      C.$('#secProbe').hidden = true;
      renderMnn();
      return;
    }
    C.$('#mnnSec').hidden = true;
    C.$('#secBasic').hidden = false;
    C.$('#secModels').hidden = false;
    C.$('#secProbe').hidden = false;
    var isLocal = kind === 'local';
    C.$('#scanSec').hidden = !isLocal;
    C.$('#presetSec').hidden = isLocal;
    C.$('#keyLabel').textContent = isLocal ? 'API Key（本地模型可留空）' : 'API Key';
    C.$('#fBase').placeholder = isLocal ? 'http://192.168.1.10:11434/v1' : 'https://api.deepseek.com/v1';
    C.$('#fModels').placeholder = isLocal ? 'qwen3:8b, llama3.2:3b' : 'deepseek-chat, deepseek-reasoner';
    if (!quiet) {
      if (isLocal) { C.$('#fKey').value = ''; C.$('#fId').value = ''; C.$('#fName').value = ''; }
      // 2026-12-01：切到 API 服务商时默认把 key 亮出来（用户要能看见自己填了什么）
      if (!isLocal) showKey(true);
      keyHint();
      renderPresets();
    }
  }

  function fill(p) {
    C.$('#fId').value = p.id || '';
    C.$('#fName').value = p.name || '';
    C.$('#fBase').value = p.baseUrl || '';
    C.$('#fKey').value = p.key || '';
    var ms = (p.models || []).map(function (m) { return m.id; }).join(', ');
    C.$('#fModels').value = ms;
    keyHint();
  }

  // ---------- API Key 可见性 / 回显（2026-12-01）----------
  // 起因：input type=password 没有开关，用户填完只看到一排圆点，
  // 不知道到底填进去了什么（空着也看不出来）。现在可切换 + 实时字数提示。
  function showKey(on) {
    var el = C.$('#fKey');
    if (el) el.type = on ? 'text' : 'password';
    var b = C.$('#btnEye');
    if (b) b.textContent = on ? '🙈' : '👁';
    keyHint();
  }

  function keyHint() {
    var el = C.$('#fKey'), h = C.$('#keyHint');
    if (!el || !h) return;
    var v = (el.value || '').trim();
    if (!v) {
      var isLocal = editKind === 'local';
      h.textContent = isLocal ? '本地模型可留空' : '还没填 —— 请粘上服务商的 API Key';
      h.style.color = isLocal ? '' : '#e0533d';
      return;
    }
    var masked = v.length > 10 ? v.slice(0, 6) + '…' + v.slice(-4) : v;
    h.style.color = '';
    h.textContent = '已填 ' + v.length + ' 字符（' + masked + '）' +
      (/\s/.test(v) ? ' ⚠ 含空格，请去掉' : '');
  }

  function renderPresets() {
    // 2026-11-30 修：这里原来调 'preset'（单数），后端只有 'presets'（复数），
    // 所以永远失败 → 永远显示“无预置”。一个字母的差距，插件区白置了。
    var r = C.call('brain', 'presets', {});
    var list = (r && r.ok && r.items) ? r.items : [];
    if (!list.length && Y.presets) list = Y.presets;
    var host = C.$('#presets');
    if (!host) return;
    if (!list.length) {
      host.innerHTML = '<div class="hint">读取预置失败' + (r && r.err ? '：' + C.esc(r.err) : '') + '<br>可手动填写</div>';
      return;
    }
    var html = '';
    list.forEach(function (p) {
      html += '<button class="preset" data-p="' + C.esc(p.id) + '">' + C.esc(p.name) + '</button>';
    });
    host.innerHTML = html;
    C.$all('#presets .preset').forEach(function (b) {
      b.addEventListener('click', function () {
        var id = b.getAttribute('data-p');
        var p = null;
        list.forEach(function (x) { if (x.id === id) p = x; });
        if (!p) return;
        C.$('#fId').value = p.id;
        C.$('#fName').value = p.name;
        C.$('#fBase').value = p.baseUrl;
        C.$('#fKey').value = C.$('#fKey').value || p.auth || '';
        var ms = (p.models || []).map(function (m) { return m.id; }).join(', ');
        C.$('#fModels').value = ms;
      });
    });
  }

  // ---------- 本机扫描 ----------
  // 逐个试已知推理服务的端口，通了就问 /v1/models。
  // 不只 127.0.0.1：同一 Wi-Fi 的电脑上跑的也算“本机可用”。
  var SCAN = [
    { id: 'ollama', name: 'Ollama', ports: [11434], path: '/v1' },
    { id: 'lmstudio', name: 'LM Studio', ports: [1234], path: '/v1' },
    { id: 'llamacpp', name: 'llama.cpp', ports: [8080, 8000], path: '/v1' },
    { id: 'vllm', name: 'vLLM', ports: [8000], path: '/v1' },
    { id: 'localai', name: 'LocalAI', ports: [8080], path: '/v1' }
  ];

  // ---------- 内置引擎（MNN）模型管理 ----------
  // 状态：下载是后台线程跑的，所以这里用轮询刷新列表。
  var mnnTimer = null;

  function fmtMB(b) {
    b = b || 0;
    if (b >= 1073741824) return (b / 1073741824).toFixed(1) + ' GB';
    return Math.round(b / 1048576) + ' MB';
  }

  function renderMnn() {
    var box = C.$('#mnnList');
    // 2026-12-21 s65：离开页后定时器不停，仍在每 3 秒同步调一次 brain.localList。
    // 注意：内置模型列表在 viewEdit 的 #mnnSec 里（不是 viewBrain）。
    // 用 #mnnSec 的 hidden 判断，只有它真显示时才拉数据，否则列表会永远停在「加载中…」。
    var sec = C.$('#mnnSec');
    if (sec && sec.hidden) {
      if (mnnTimer) { clearInterval(mnnTimer); mnnTimer = null; }
      return;
    }
    var r = C.call('brain', 'localList', {});
    var items = (r && r.items) || [];
    if (!items.length) { box.innerHTML = '没有可用模型'; return; }
    var html = '';
    items.forEach(function (it, i) {
      var pct = it.bytes > 0 ? Math.min(100, Math.round((it.downloaded || 0) * 100 / it.bytes)) : 0;
      var state = it.installed ? '<span style="color:#5f5">已下载</span>'
        : (it.downloaded > 0
          ? (it.downloading ? ('下载中 ' + pct + '%') : ('继续下载 ' + pct + '%'))
          : ('下载 ' + fmtMB(it.bytes)));
      html += '<div class="mnnitem" data-i="' + i + '" style="padding:10px 6px;border-bottom:1px solid rgba(255,255,255,.08);cursor:pointer">' +
        '<div style="display:flex;justify-content:space-between;align-items:center;gap:8px">' +
        '<div style="min-width:0"><b>' + C.esc(it.name) + '</b>' +
        '<div style="opacity:.65;font-size:12px">' + C.esc(it.note || '') + '</div></div>' +
        '<button class="btn mini" data-act="' + (it.installed ? 'use' : 'dl') + '" data-i="' + i + '">' + state + '</button>' +
        (it.installed ? '<button class="btn mini" data-act="rm" data-i="' + i + '">删</button>' : '') +
        '</div>' +
        (it.downloaded > 0 && !it.installed ? '<div style="height:4px;background:rgba(255,255,255,.1);margin-top:6px;border-radius:2px"><div style="height:4px;width:' + pct + '%;background:#59f;border-radius:2px"></div></div>' : '') +
        '</div>';
    });
    box.innerHTML = html;
    // 2026-12-13：点条目行即选中（高亮），「保存并启用」优先用它。
    // 之前只能点小按钮，用户不知道当前默认启用哪个。
    C.$all('#mnnList .mnnitem').forEach(function (row) {
      row.addEventListener('click', function (e) {
        if (e.target && e.target.tagName === 'BUTTON') return;
        C.$all('#mnnList .mnnitem').forEach(function (r) { r.classList.remove('sel'); r.style.background = ''; });
        row.classList.add('sel');
        row.style.background = 'rgba(255,180,60,.12)';
        var it = items[+row.getAttribute('data-i')];
        if (it && it.installed) C.toast('已选 ' + it.name + '，点下面「保存」');
      });
    });
    C.$all('#mnnList button').forEach(function (b) {
      b.addEventListener('click', function (e) {
        e.stopPropagation();
        var it = items[+b.getAttribute('data-i')];
        var act = b.getAttribute('data-act');
        if (!it) return;
        if (act === 'dl') startMnnDownload(it);
        else if (act === 'use') useMnn(it);
        else if (act === 'rm') rmMnn(it);
      });
    });
    // 有下载中的就继续轮询
    var busy = items.some(function (it) { return !it.installed && it.downloading; });
    if (busy && !mnnTimer) mnnTimer = setInterval(renderMnn, 3000);
    if (!busy && mnnTimer) { clearInterval(mnnTimer); mnnTimer = null; }
  }

  function startMnnDownload(it) {
    C.toast('开始下载 ' + it.name + '（' + fmtMB(it.bytes) + '）…');
    C.call('brain', 'localDownload', { id: it.id });
    setTimeout(renderMnn, 1500);
  }

  function useMnn(it) {
    var r = C.call('brain', 'localUse', { id: it.id });
    if (r && r.applied) {
      C.toast('已保存到本地模型 ' + it.name);
      // 2026-12-17 s56：先重绘再返回，否则回到脑页时列表的「● 使用中」
      // 还是旧快照（道友看到的是 DeepSeek 那一行亮着）。
      S.brain = { id: 'mnn-local', name: '本地模型（MNN）', model: it.id, cap: 'openai' };
      renderBrain();
      back();
      renderBrain();
      refreshStatus();
    } else {
      C.toast('切换失败：' + ((r && r.err) || 'unknown'));
    }
  }

  function rmMnn(it) {
    if (!confirm('删除 ' + it.name + ' 的模型文件？')) return;
    C.call('brain', 'localRemove', { id: it.id });
    setTimeout(renderMnn, 600);
  }

  function scanLocal() {
    var box = C.$('#scanList');
    box.innerHTML = '扫描中…';
    var r = C.call('brain', 'scanLocal', { hosts: [] });
    if (!r || !r.ok) {
      box.innerHTML = '扫描失败：' + C.esc((r && r.err) || 'unknown');
      return;
    }
    var found = r.found || [];
    if (!found.length) {
      box.innerHTML = '没找到。<br><span style="opacity:.7">确认服务已启动，且监听 0.0.0.0 而不是仅 127.0.0.1；' +
        '也可以手动填地址。</span>';
      return;
    }
    var html = '';
    found.forEach(function (it, i) {
      html += '<div class="scanitem" data-i="' + i + '" style="padding:8px 6px;border-bottom:1px solid rgba(255,255,255,.08);cursor:pointer">' +
        '<b>' + C.esc(it.name || it.id) + '</b> ' + C.esc(it.baseUrl) +
        '<div style="opacity:.7;font-size:12px">' + C.esc((it.models || []).join(', ') || '（未报模型）') + '</div></div>';
    });
    box.innerHTML = html;
    C.$all('#scanList .scanitem').forEach(function (n) {
      n.addEventListener('click', function () {
        var it = found[+n.getAttribute('data-i')];
        if (!it) return;
        C.$('#fId').value = it.id || '';
        C.$('#fName').value = it.name || it.id || '';
        C.$('#fBase').value = it.baseUrl || '';
        C.$('#fModels').value = (it.models || []).join(', ');
        C.$('#fetchHint').textContent = '已填入，点下面「保存」';
      });
    });
  }

  function collect() {
    var id = (C.$('#fId').value || '').trim().toLowerCase();
    var name = (C.$('#fName').value || '').trim() || id;
    var base = (C.$('#fBase').value || '').trim();
    var key = (C.$('#fKey').value || '').trim();
    var rawModels = (C.$('#fModels').value || '').split(/[,，\n]/);
    var models = [];
    rawModels.forEach(function (m) {
      m = m.trim();
      if (m) models.push({ id: m, name: m });
    });
    // 编辑已有条目时如果用户清空了 key，沿用原来的 key（用户名下的密码框回显为空是常见行为，
    // 不能因为空就把它抹掉）—— 2026-12-01
    var auth = key;
    if (!auth && editId) {
      var lr = C.call('brain', 'list', {});
      (lr.providers || []).forEach(function (x) { if (x.id === editId) auth = x.auth || x.key || ''; });
    }
    return { id: id, name: name, baseUrl: base, key: key, auth: auth, models: models };
  }

  // 后台任务：apply 会同步重启网关（子进程 + 健康检查），以前直接在主线程调它，
  // 界面就卡死了（点完像死机，得等重启完才弹提示）。现在拆成三步：
  //   1. 先存（毫秒级）  2. 立刻回「脑」并把界面刷新到位  3. 后台启用，轮询结果
  // 2026-12-01 道友反馈的点完卡住 + 返回后列表还是旧数据，都出在这一步。
  var applying = null;   // { id, name, model, cap, t0 }

  function save() {
    // 2026-12-13 道友：内置引擎页点「保存并启用」报「标识不能为空」。
    // 根因：mnn 模式把 #secBasic（含 #fId）整块隐藏了，走的还是通用 save()，
    // 它读一个空的 #fId 就判空。内置模型根本不需要手填标识 —— 直接走 localUse。
    if (editKind === 'mnn') {
      var sel = (C.$('#mnnList .mnnitem.sel') ? +C.$('#mnnList .mnnitem.sel').getAttribute('data-i') : -1);
      var lr = C.call('brain', 'localList', {});
      var litems = (lr && lr.items) || [];
      var target = sel >= 0 ? litems[sel] : null;
      if (!target) {
        // 没选中就用第一个已下载的
        for (var i = 0; i < litems.length; i++) if (litems[i].installed) { target = litems[i]; break; }
      }
      if (!target) { C.toast('先下载一个内置模型'); return; }
      if (!target.installed) { C.toast(target.name + ' 还没下载完，下载完成后再点'); return; }
      useMnn(target);
      return;
    }
    var p = collect();
    if (!p.id) { C.toast('标识不能为空'); return; }
    if (!p.baseUrl) { C.toast('接口地址不能为空'); return; }
    if (!p.models.length) { C.toast('至少填一个模型名'); return; }
    // 能力判定：本地地址走兼容直连；已知服务走原生
    p.cap = guessCap(p.id, p.baseUrl);
    p.api = 'openai-completions';

    // 先等一帧把按钮反馈画出来，别让用户以为没点上
    C.toast('正在保存…');
    if (editId) {
      p.id = editId;
      var ru = C.call('brain', 'updateProvider', p);
      if (!ru || !ru.ok) { C.toast('保存失败：' + ((ru && ru.err) || '')); return; }
    } else {
      var ra = C.call('brain', 'addProvider', p);
      if (!ra || !ra.ok) { C.toast('保存失败：' + ((ra && ra.err) || '')); return; }
    }

    // 先把界面上「脑」的那一刻准备好，再回退，用户立刻能看到新服务商
    C.$('#btnDel').style.display = '';
    editId = '';
    startApply(p.id, p.name, p.models[0].id, p.cap);
    back();
    renderBrain();
  }

  /** 启用一个提供商：后台线程做 apply（含网关重启），前端轮询进度 */
  function startApply(id, name, model, cap) {
    applying = { id: id, name: name, model: model, cap: cap, t0: C.now() };
    // 排到下一次事件循环，让上一帧先画完
    setTimeout(function () { runApply(); }, 30);
  }

  function runApply() {
    var a = applying;
    if (!a) return;
    var r = C.call('brain', 'apply', { id: a.id, model: a.model });
    applying = null;
    if (!r || !r.ok) {
      C.toast('已保存，但启用失败：' + ((r && r.err) || ''));
      renderBrain(); refreshStatus();
      return;
    }
    S.brain = { id: a.id, name: a.name, model: a.model, cap: a.cap };
    // 重启现在是异步的：先提示已保存，再靠状态条显示网关重启进度
    C.toast(r.async ? '已保存，网关正在后台重启…' : '已保存并启用');
    renderBrain(); refreshStatus();
  }

  function guessCap(id, base) {
    var nativeList = ['stepfun', 'openai', 'anthropic', 'deepseek', 'google', 'gemini', 'openrouter', 'xai', 'groq',
      'mistral', 'qwen', 'dashscope', 'zai', 'moonshot', 'minimax', 'volcengine', 'doubao', 'byteplus', 'ollama', 'lmstudio', 'vllm', 'sglang'];
    // 局域网 / 回环地址 → 兼容直连（无论叫什么都行）
    if (/127\.0\.0\.1|localhost|^http:\/\/(10|192\.168|172\.(1[6-9]|2[0-9]|3[01]))\./.test(base)) return 'openai';
    if (nativeList.indexOf(id) >= 0) return 'native';
    return 'openai';
  }

  function del() {
    if (!editId) return;
    var r = C.call('brain', 'removeProvider', { id: editId });
    if (!r.ok) { C.toast('删除失败（至少保留一个）'); return; }
    C.toast('已删除');
    editId = '';
    back(); renderBrain();
  }

  function probe() {
    var p = collect();
    p.cap = guessCap(p.id, p.baseUrl);
    if (!p.id) { C.$('#probeOut').textContent = '✗ 先填标识（小写英文）'; return; }
    if (!p.baseUrl) { C.$('#probeOut').textContent = '✗ 先填接口地址'; return; }
    if (!p.models.length) { C.$('#probeOut').textContent = '✗ 先填至少一个模型名'; return; }
    // 2026-12-01：先自己把 key 的形态摆出来，出错时用户能一眼看出填错了
    var head = '标识: ' + p.id + '\n地址: ' + p.baseUrl + '\n模型: ' + p.models[0].id +
      '\nKey : ' + (p.key ? p.key.length + ' 字符 (' + (p.key.length > 10 ? p.key.slice(0, 6) + '…' + p.key.slice(-4) : p.key) + ')' : '空') +
      (p.key ? (/\s/.test(p.key) ? ' ⚠ 含空格' : '') : ' ⚠ 未填') + '\n\n';
    C.$('#probeOut').textContent = head + '测试中…';
    var r = C.call('brain', 'list', {});
    var exists = (r.providers || []).some(function (x) { return x.id === p.id; });
    if (!exists) { C.call('brain', 'addProvider', p); }
    else { C.call('brain', 'updateProvider', p); }
    var pr = C.call('brain', 'probe', { id: p.id, model: p.models[0].id });
    C.$('#probeOut').textContent = head + (pr.ok
      ? '✓ 连通' + (pr.ms != null ? '（' + pr.ms + 'ms）' : '') + '\n返回：' + (pr.text || '（空回复）')
      : '✗ 失败\n' + (pr.err || '未知错误'));
  }

  function fetchModels() {
    var p = collect();
    C.$('#fetchHint').textContent = '拉取中…';
    var r = C.call('brain', 'list', {});
    var exists = (r.providers || []).some(function (x) { return x.id === p.id; });
    if (!exists) C.call('brain', 'addProvider', p); else C.call('brain', 'updateProvider', p);
    var m = C.call('brain', 'models', { id: p.id });
    if (!m.ok) { C.$('#fetchHint').textContent = '✗ ' + (m.err || '拉取失败'); return; }
    var ids = (m.models || []).map(function (x) { return x.id; });
    if (!ids.length) { C.$('#fetchHint').textContent = '服务返回空列表'; return; }
    C.$('#fModels').value = ids.join(', ');
    C.$('#fetchHint').textContent = '✓ 拉到 ' + ids.length + ' 个模型';
  }

  // ---------- 设置 ----------
  function openSet() {
    showView('viewSet', true);
    renderSet();
  }

  function renderSet() {
    var r = C.call('gateway', 'info', {});
    var info = C.call('gateway', 'status', {});
    var ui = C.call('ui', 'info', {});
    if (r.ok) {
      C.$('#gwPort').textContent = r.port || '—';
      // 2026-12-01：直接告诉用户端口到底是谁的，别再“看着就绪但消息发不出去”
      if (C.$('#gwOwner')) {
        var own = r.portOwner || 'none';
        C.$('#gwOwner').textContent = own === 'self' ? '本 App 网关'
          : own === 'other' ? '⚠ 被其他 App 占用'
          : '空闲';
        C.$('#gwOwner').style.color = own === 'other' ? '#e0533d' : '';
      }
      C.$('#gwPid').textContent = (r.pid > 0 ? r.pid : '—') + (info.ok && info.procAlive ? ' · 存活' : ' · 未运行');
      C.$('#gwNode').textContent = (r.nodeOk ? '✓ ' : '✗ ') + (r.abi || '') + ' · ' + Math.round((r.nodeSize || 0) / 1048576) + 'MB';
      // 链接自检单独一行显示 —— “文件在”与“能跑”是两回事（2026-11-30 血汄）
      if (C.$('#gwLink')) C.$('#gwLink').textContent = r.linkOk || (r.nodeOk ? '未探测' : '—');
      C.$('#gwErr').textContent = r.err || '无';
      lastInfo = r;
    } else {
      // 2026-11-30：失败时不许静默留 —，把真实错误摆出来（之前“看着正常其实全空”）
      C.$('#gwPort').textContent = '读取失败';
      C.$('#gwErr').textContent = r.err || 'unknown';
    }
    if (info.ok) {
      C.$('#gwState').textContent = info.running ? '就绪' : (info.starting ? '启动中' : '未运行');
    } else {
      C.$('#gwState').textContent = '状态读取失败';
    }
    if (ui.ok) {
      C.$('#dvVersion').textContent = ui.version || '—';
      C.$('#dvSdk').textContent = 'API ' + (ui.sdk || '—');
      C.$('#dvModel').textContent = ui.device || '—';
      C.$('#dvMem').textContent = ui.mem || '—';
    } else {
      var e = '读取失败: ' + (ui.err || 'unknown');
      C.$('#dvVersion').textContent = e;
      C.$('#dvSdk').textContent = e;
      C.$('#dvModel').textContent = e;
      C.$('#dvMem').textContent = e;
    }
  }

  var lastInfo = null;

  function gwLog() {
    var box = C.$('#gwLogBox');
    var r = C.call('gateway', 'log', { lines: 200 });
    box.hidden = false;
    box.textContent = r.ok ? (r.text || '(空)') : ('读取失败: ' + r.err);
    box.scrollTop = box.scrollHeight;
  }

  function crash() {
    var box = C.$('#crashBox');
    var r = C.call('diag', 'crash', {});
    box.hidden = false;
    box.textContent = (r.ok && r.text) ? r.text : '没有崩溃记录';
  }

  // ---------- 状态条 ----------
  // 2026-12-05：顶栏改成三盏灯后，这里不再重复一套文案（原来和 app.js 的 pollGw 打架，
  // 两处各自写 statusText，状态条一会儿一个说法）。现在只把结果交给 refreshPills。
  function refreshStatus() {
    var r = C.call('gateway', 'status', {});
    // 三盏灯的实现只在 app.js（最后加载）。调不到就安静退出，不报错。
    if (typeof Y.refreshPills !== 'function') return;
    if (!r.ok) {
      ['pillGw', 'pillModel', 'pillHttp'].forEach(function (id) { Y.setPill(id, 'idle'); });
      return;
    }
    S.gw = r;
    Y.refreshPills(r);
  }

  Y.pages = {
    init: function () {

      var bindOK = 0, bindMiss = [];
      function B(sel, fn) {
        try {
          var el = C.$(sel);
          if (!el) { bindMiss.push(sel); return; }
          el.addEventListener('click', fn);
          bindOK++;
        } catch (e) { bindMiss.push(sel + '!' + (e && e.message)); }
      }
      // 2026-12-12：会话多选删除。进入方式：长按会话，或点标题左侧的「选择」按钮。
      B('#btnSideSel', function () {
        selMode = !selMode; sel = {};
        renderSelBar(); renderSessions();
      });
      bindSelBar();
      B('#btnMenu', openSessions);
      B('#btnSideClose', closeSessions);
      B('#sideMask', closeSessions);
      // 2026-12-05：道友说「明明没新开会话，左边却慢慢多起来」。
      // 查下来是：新对话按钮就在输入框旁、长得和发图片的＋一样，容易误触，
      // 而且点了之后**没有任何提示**，会话就悄悄多一个。
      // 修：① 按钮换位置换样式（CSS）② 有内容时必须长按/再点一次才真建，避免一碰就多一个。
      var pendingNew = 0;
      B('#btnChatNew', function () {
        var has = !!(Y.state && Y.state.messages && Y.state.messages.length > 0);
        if (has) {
          var now = Date.now();
          // 第一次点只提醒，3 秒内再点一次才执行 —— 误触只会弹一句提示，不会多出会话
          if (now - pendingNew > 3000) {
            pendingNew = now;
            C.toast('再点一次「＋」就开新对话（当前这条会保留）', 2600);
            return;
          }
        }
        pendingNew = 0;
        Y.chat.newSession();
        closeSessions();
        refreshStatus();
      });
      B('#btnBrain', openBrain);
      B('#btnSet', openSet);
      B('#btnBrainBack', back);
      B('#btnEditBack', back);
      B('#btnSetBack', back);
      B('#btnAddBrain', function () { openEdit(''); });
      // 两选一卡片 + 本机扫描
      B('#pickLocal', function () { setKind('local'); });
      B('#pickMnn', function () { setKind('mnn'); });
      B('#pickApi', function () { setKind('api'); });
      B('#btnScan', scanLocal);
      B('#btnSave', save);
      B('#btnDel', del);
      B('#btnProbe', probe);
      B('#btnEye', function () { showKey(C.$('#fKey').type === 'password'); });
      try { C.$('#fKey').addEventListener('input', keyHint); } catch (e) {}
      B('#btnFetch', fetchModels);
      B('#btnGwRestart', function () {
        C.toast('重启网关…');
        var r = C.call('gateway', 'restart', {});
        C.toast(r.ok ? '网关已重启' : ('重启失败：' + (r.err || '')));
        renderSet();
      });
      B('#btnGwLog', gwLog);
      // 2026-12-01：链路中间替证书导致 SELF_SIGNED_CERT_IN_CHAIN。
      // 默认靠拼系统信任库解决；实在不行手动放宽，重启网关生效。
      try {
        var t = C.call('gateway', 'getTls', {});
        var el = C.$('#btnTls');
        if (el) el.textContent = (t && t.tlsRelaxed) ? '证书校验：已放宽' : '放宽证书校验';
      } catch (e) {}
      B('#btnTls', function () {
        var cur = C.call('gateway', 'getTls', {});
        var on = !(cur && cur.tlsRelaxed);
        var r = C.call('gateway', 'setTls', { on: on });
        C.toast(r.ok ? (on ? '已放宽证书校验，重启网关后生效' : '已恢复严格校验，重启网关后生效') : '设置失败', 4000);
        renderSet();
      });
      // 2026-12-01 网络自检：网关说 “Connection error” 但看不出原因，
      // 用本 App 自己的 node 跑一次分级探测（node→证书→DNS→fetch），结果直接上屏。
      B('#btnNetcheck', function () {
        var out = C.$('#gwErr');
        if (out) out.textContent = '网络自检中…';
        C.toast('网络自检中…');
        setTimeout(function () {
          var r = C.call('gateway', 'netcheck', {});
          var txt = r.ok ? (r.out || '(无输出)') : ('失败：' + (r.err || '未知'));
          if (out) { out.textContent = txt; out.style.whiteSpace = 'pre-wrap'; }
          C.toast(r.ok ? '自检完成，结果见下方' : '自检失败', 4000);
        }, 50);
      });
      B('#btnCrash', crash);
      B('#btnBattery', function () {
        var r = C.call('ui', 'requestBattery', {});
        C.toast(r.ok ? '已打开电池优化设置' : ('失败：' + (r.err || '')));
      });
      // 2026-12-21 S89：手机控制（无障碍）。
      // 开着就报一句；没开就直接跳到系统无障碍页，让道友亲手打开（App 不能自己开）。
      B('#btnHand', function () {
        var r = C.call('ui', 'handState', {});
        if (r && r.ok && r.enabled) { C.toast('手机控制已开启（能看屏幕、能点、能输入）', 3000); return; }
        var g = C.call('ui', 'openAccessibility', {});
        C.toast(g && g.ok ? '在「已下载的服务」里打开「永无止境」' : ('失败：' + ((g && g.err) || '未知')), 4000);
      });
      // 2026-12-21 S97：悬浮窗权限——开了就能把太极球/3D 人物/通话升为系统级悬浮（不需要无障碍）
      B('#btnFloat', function () {
        var r = C.call('ui', 'floatState', {});
        if (r && r.ok && r.can) { C.toast('悬浮窗权限已开' + (r.running ? '，浮层球在跑' : ''), 3000); return; }
        var g = C.call('ui', 'openFloatPermission', {});
        C.toast(g && g.ok ? '允许「显示在其他应用上层」，回来就有浮层球了' : ('失败：' + ((g && g.err) || '未知')), 4000);
      });
      B('#btnExportLog', function () {
        var r = C.call('diag', 'exportLog', {});
        C.toast(r.ok ? ('已导出：' + r.path) : ('导出失败：' + (r.err || '')), 4000);
      });
      B('#btnWallpaper', function () {
        C.toast('在系统设置 → 壁纸里选「永无止境·太极」');
      });

      /* 2026-12-01：状态栏原来只在切页时刷，聊天页停留时网关死了/起来了都不变，
         于是出现“一会就绪一会未运行”。改成每 5 秒自动刷一次（只在聊天页可见时）。 */
      try {
        setInterval(function () {
          var v = document.getElementById('viewChat');
          if (v && !v.hidden) refreshStatus();
        }, 5000);
      } catch (e) { }

      /* 绑定结果上屏（右下角小标签，点一下可关） */
      try {
        var tag = document.createElement('div');
        tag.style.cssText = 'position:fixed;left:4px;bottom:4px;z-index:2147483646;background:rgba(0,0,0,.72);' +
          'color:' + (bindMiss.length ? '#ff8080' : '#7dffa8') + ';font:10px/1.4 monospace;padding:4px 6px;border-radius:5px;' +
          'pointer-events:auto;white-space:pre-wrap;max-width:70vw';
        tag.textContent = 'bind ' + bindOK + ' ok' + (bindMiss.length ? (' / 缺:' + bindMiss.join(',')) : '');
        tag.onclick = function () { tag.remove(); };
        document.body.appendChild(tag);
      } catch (e) { }
    },
    openBrain: openBrain,
    openSet: openSet,
    back: back,
    refreshStatus: refreshStatus,
    renderBrain: renderBrain,
    openEdit: openEdit,
    setKind: setKind,
    scanLocal: scanLocal,
    toggleKey: function () { showKey(C.$('#fKey').type === 'password'); },
    keyHint: keyHint
  };
})();

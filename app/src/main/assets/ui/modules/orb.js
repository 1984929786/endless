/**
 * orb.js — 悬浮球（太极八卦，持续缓慢旋转）
 *  - 完整八卦八象 + 太极，整体匀速慢转
 *  - 网关状态决定配色：就绪=青铜，启动中=琥珀，停=灰
 *  - 可拖动换边；轻点开关语音听（桌宠，不再进「脑」）
 */
(function () {
  'use strict';
  var Y = window.YWZJ, C = Y.core, S = Y.state;

  var cvs, ctx, host;
  var ang = 0, t = 0;
  var dragging = false, moved = false, sx = 0, sy = 0, ox = 0, oy = 0;
  // 2026-12-21 s65：touch 之后浏览器还会补发 click，
  // 以前 touchend 和 click 各调一次 voiceToggle → 刚进通话就被自己挂断。
  var lastTouchTap = 0;

  var COLORS = {
    on: { ring: '205,127,50', fish: '#f4f2e8', fishDark: '#141414', lit: '#E8DCC4' },
    wait: { ring: '251,191,36', fish: '#f8ecd2', fishDark: '#2a2013', lit: '#f7e3b8' },
    off: { ring: '120,130,145', fish: '#cdd2da', fishDark: '#2b3038', lit: '#aeb6c2' },
    // 桌宠语音态：听=青，想=紫，说=暖金
    listen: { ring: '64,196,200', fish: '#e8fbfb', fishDark: '#0d2022', lit: '#bff3f4' },
    think: { ring: '150,130,240', fish: '#f0ebff', fishDark: '#1a152e', lit: '#d8ccff' },
    speak: { ring: '240,196,80', fish: '#fff4d8', fishDark: '#2a2310', lit: '#ffe6a8' }
  };

  // 桌宠语音状态（由原生 VoiceController.onState → window 事件 ywzj-voice-state 推来）
  var voiceState = '';
  try {
    window.addEventListener('ywzj-voice-state', function (e) {
      voiceState = (e && e.detail) || '';
    });
  } catch (e) { }

  function stateKey() {
    if (voiceState === 'LISTENING' || voiceState === 'LOADING' || voiceState === 'INTERRUPTED') return 'listen';
    if (voiceState === 'PROCESSING') return 'think';
    if (voiceState === 'SPEAKING') return 'speak';
    if (S.gw.running) return 'on';
    if (S.gw.starting) return 'wait';
    return 'off';
  }

  /* 画一个爻段（沿切向的横条） */
  function bar(cx, cy, ux, uy, tx, ty, rMid, along, halfL, halfT) {
    var px = cx + ux * rMid + tx * along, py = cy + uy * rMid + ty * along;
    ctx.beginPath();
    ctx.moveTo(px + tx * -halfL + ux * -halfT, py + ty * -halfL + uy * -halfT);
    ctx.lineTo(px + tx * halfL + ux * -halfT, py + ty * halfL + uy * -halfT);
    ctx.lineTo(px + tx * halfL + ux * halfT, py + ty * halfL + uy * halfT);
    ctx.lineTo(px + tx * -halfL + ux * halfT, py + ty * -halfL + uy * halfT);
    ctx.closePath(); ctx.fill();
  }

  function draw() {
    if (!ctx) return;
    var W = cvs.width, c = W / 2;
    ctx.clearRect(0, 0, W, W);
    var st = COLORS[stateKey()];
    var R = c * 0.94;

    // 底盘（暗色玻璃圆）
    var g = ctx.createRadialGradient(c * 0.78, c * 0.72, 2, c, c, R);
    g.addColorStop(0, 'rgba(46,38,28,.96)');
    g.addColorStop(1, 'rgba(10,12,16,.98)');
    ctx.fillStyle = g;
    ctx.beginPath(); ctx.arc(c, c, R, 0, Math.PI * 2); ctx.fill();

    // 整体旋转：八卦 + 太极一起慢转
    ctx.save();
    ctx.translate(c, c);
    ctx.rotate(ang);

    var rOut = R * 0.80, rIn = R * 0.60;

    // 外环
    ctx.strokeStyle = 'rgba(' + st.ring + ',.95)';
    ctx.lineWidth = R * 0.075;
    ctx.beginPath(); ctx.arc(0, 0, rOut, 0, Math.PI * 2); ctx.stroke();

    // 八卦爻线
    var gua = [
      [-90, [1, 1, 1]], [-45, [1, 1, 0]], [0, [1, 0, 1]], [45, [0, 0, 1]],
      [90, [0, 0, 0]], [135, [0, 1, 1]], [180, [0, 1, 0]], [-135, [1, 0, 0]]
    ];
    var step = (rOut - rIn) / 3.4;
    ctx.fillStyle = st.lit;
    for (var i = 0; i < gua.length; i++) {
      var a = gua[i][0] * Math.PI / 180, lines = gua[i][1];
      var ux = Math.cos(a), uy = Math.sin(a), tx = -uy, ty = ux;
      for (var j = 0; j < 3; j++) {
        var rMid = rIn + step * (j + 0.5) + R * 0.03;
        var halfL = R * 0.098, halfT = R * 0.016;
        if (lines[j]) {
          bar(0, 0, ux, uy, tx, ty, rMid, 0, halfL, halfT);
        } else {
          bar(0, 0, ux, uy, tx, ty, rMid, -R * 0.055, R * 0.036, halfT);
          bar(0, 0, ux, uy, tx, ty, rMid, R * 0.055, R * 0.036, halfT);
        }
      }
    }

    // 内环
    ctx.strokeStyle = 'rgba(' + st.ring + ',.95)';
    ctx.lineWidth = R * 0.055;
    ctx.beginPath(); ctx.arc(0, 0, rIn, 0, Math.PI * 2); ctx.stroke();

    // 太极
    var r = rIn * 0.90;
    ctx.fillStyle = st.fish;
    ctx.beginPath(); ctx.arc(0, 0, r, 0, Math.PI * 2); ctx.fill();

    ctx.fillStyle = st.fishDark;
    ctx.beginPath(); ctx.arc(0, 0, r, Math.PI / 2, Math.PI * 1.5, false); ctx.fill();
    ctx.beginPath(); ctx.arc(0, -r / 2, r / 2, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = st.fish;
    ctx.beginPath(); ctx.arc(0, r / 2, r / 2, 0, Math.PI * 2); ctx.fill();

    // 鱼眼
    ctx.fillStyle = st.fish;
    ctx.beginPath(); ctx.arc(0, -r / 2, r / 6.5, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = st.fishDark;
    ctx.beginPath(); ctx.arc(0, r / 2, r / 6.5, 0, Math.PI * 2); ctx.fill();

    ctx.restore();

    // 外描边
    ctx.strokeStyle = 'rgba(' + st.ring + ',.85)';
    ctx.lineWidth = 2;
    ctx.beginPath(); ctx.arc(c, c, R, 0, Math.PI * 2); ctx.stroke();
  }

  var raf = null;
  function loop() {
    ang += 0.012;   // 缓慢匀速
    t += 1;
    draw();
    raf = requestAnimationFrame(loop);
  }

  function setPos(x, y) {
    x = Math.max(4, Math.min(window.innerWidth - 52, x));
    y = Math.max(60, Math.min(window.innerHeight - 52, y));
    host.style.right = 'auto';
    host.style.bottom = 'auto';
    host.style.left = x + 'px';
    host.style.top = y + 'px';
  }

  // 桌宠语音：点球 → 派发 ywzj-orb-tap，由 petinapp.js 负责转场+开麦
  // （不再直接调 voice start/stop；保留 voiceToggle 供其它入口备用）
  function voiceToggle() {
    try { window.dispatchEvent(new CustomEvent('ywzj-orb-tap')); } catch (e) { }
  }

  function init() {
    host = C.$('#orb');
    cvs = C.$('#orbC');
    if (!host || !cvs) return;
    ctx = cvs.getContext('2d');
    // 2026-12-21 S94：无障碍浮层球在线时，隐藏 App 内这颗球 ——
    // 全系统只留浮层那一颗（它在本 App 和其他 App 上都能看到，点它就在原地变 3D 人物）。
    var _lastConn = null;
    function syncOrbHost() {
      try {
        var r = C.call('ui', 'handState', {});
        var conn = !!(r && r.ok && r.connected);
        if (conn !== _lastConn) {
          _lastConn = conn;
          host.style.display = conn ? 'none' : '';
        }
      } catch (e) { }
    }
    syncOrbHost();
    setInterval(syncOrbHost, 3000);
    try {
      var saved = JSON.parse(localStorage.getItem('ywzj_orb_pos') || 'null');
      if (saved) setPos(saved.x, saved.y);
    } catch (e) { }
    if (!raf) loop();

    host.addEventListener('touchstart', function (e) {
      var t0 = e.touches[0];
      dragging = true; moved = false;
      sx = t0.clientX; sy = t0.clientY;
      var rect = host.getBoundingClientRect();
      ox = rect.left; oy = rect.top;
      host.style.transition = '';
    }, { passive: true });

    host.addEventListener('touchmove', function (e) {
      if (!dragging) return;
      var t0 = e.touches[0];
      var dx = t0.clientX - sx, dy = t0.clientY - sy;
      if (Math.abs(dx) > 6 || Math.abs(dy) > 6) moved = true;
      setPos(ox + dx, oy + dy);
      e.preventDefault();
    }, { passive: false });

    host.addEventListener('touchend', function () {
      if (!dragging) return;
      dragging = false;
      if (!moved) {
        // 轻点 → 开始/停止语音听
        lastTouchTap = Date.now();
        voiceToggle();
      } else {
        var rect = host.getBoundingClientRect();
        try { localStorage.setItem('ywzj_orb_pos', JSON.stringify({ x: rect.left, y: rect.top })); } catch (e) { }
      }
    });

    // 桌面端点击 → 语音开关
    host.addEventListener('click', function () {
      // 手机上的 tap 已经由 touchend 处理过，忽略随后补发的 click
      if (Date.now() - lastTouchTap < 600) { moved = false; return; }
      if (!moved) { voiceToggle(); }
      moved = false;
    });
  }

  Y.orb = { init: init };
})();

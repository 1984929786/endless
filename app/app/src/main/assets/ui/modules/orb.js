/**
 * orb.js — 悬浮球
 *  - 外圈青铜环持续旋转（canvas 主动画，不是滤镜）
 *  - 中间太极随网关状态呼吸：就绪=金铜，启动中=琥珀闪，停=灰
 *  - 可拖动换边；轻点打开「脑」
 */
(function () {
  'use strict';
  var Y = window.YWZJ, C = Y.core, S = Y.state;

  var cvs, ctx, host;
  var ang = 0, t = 0;
  var dragging = false, moved = false, sx = 0, sy = 0, ox = 0, oy = 0;

  var COLORS = {
    on: { ring: '205,127,50', fish: '#f0f0e8', fishDark: '#1a1a1a' },
    wait: { ring: '251,191,36', fish: '#f5e6c8', fishDark: '#2a2013' },
    off: { ring: '120,130,145', fish: '#c9ced6', fishDark: '#2b3038' }
  };

  function stateKey() {
    if (S.gw.running) return 'on';
    if (S.gw.starting) return 'wait';
    return 'off';
  }

  function draw() {
    if (!ctx) return;
    var W = cvs.width, c = W / 2, R = c * 0.86;
    ctx.clearRect(0, 0, W, W);
    var st = COLORS[stateKey()];
    var breath = stateKey() === 'off' ? 0.35 : 0.6 + 0.4 * Math.abs(Math.sin(t / 60));

    // 底盘
    var g = ctx.createRadialGradient(c * 0.8, c * 0.75, 4, c, c, R);
    g.addColorStop(0, 'rgba(40,34,26,' + (0.9 * breath + 0.1) + ')');
    g.addColorStop(1, 'rgba(12,14,18,0.95)');
    ctx.fillStyle = g;
    ctx.beginPath(); ctx.arc(c, c, R, 0, Math.PI * 2); ctx.fill();

    // 外圈旋转弧
    ctx.save();
    ctx.translate(c, c);
    ctx.rotate(ang);
    ctx.strokeStyle = 'rgba(' + st.ring + ',0.9)';
    ctx.lineWidth = W * 0.035;
    ctx.lineCap = 'round';
    ctx.beginPath(); ctx.arc(0, 0, R * 0.93, 0, Math.PI * 0.62); ctx.stroke();
    ctx.strokeStyle = 'rgba(' + st.ring + ',0.45)';
    ctx.beginPath(); ctx.arc(0, 0, R * 0.93, Math.PI, Math.PI * 1.32); ctx.stroke();
    ctx.restore();

    // 太极（反方向慢转）
    ctx.save();
    ctx.translate(c, c);
    ctx.rotate(-ang * 0.45);
    var r = R * 0.5;
    ctx.fillStyle = st.fish; ctx.beginPath(); ctx.arc(0, 0, r, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = st.fishDark;
    ctx.beginPath(); ctx.arc(0, 0, r, Math.PI, Math.PI * 2, false); ctx.fill();
    ctx.beginPath(); ctx.arc(0, -r / 2, r / 2, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = st.fish; ctx.beginPath(); ctx.arc(0, r / 2, r / 2, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = st.fishDark; ctx.beginPath(); ctx.arc(0, -r / 2, r / 5.5, 0, Math.PI * 2); ctx.fill();
    ctx.fillStyle = st.fish; ctx.beginPath(); ctx.arc(0, r / 2, r / 5.5, 0, Math.PI * 2); ctx.fill();
    ctx.restore();

    // 边框
    ctx.strokeStyle = 'rgba(' + st.ring + ',0.8)';
    ctx.lineWidth = 2;
    ctx.beginPath(); ctx.arc(c, c, R, 0, Math.PI * 2); ctx.stroke();
  }

  var raf = null;
  function loop() {
    ang += 0.018;
    t += 1;
    draw();
    raf = requestAnimationFrame(loop);
  }

  function setPos(x, y) {
    x = Math.max(4, Math.min(window.innerWidth - 60, x));
    y = Math.max(60, Math.min(window.innerHeight - 60, y));
    host.style.right = 'auto';
    host.style.bottom = 'auto';
    host.style.left = x + 'px';
    host.style.top = y + 'px';
  }

  function init() {
    host = C.$('#orb');
    cvs = C.$('#orbC');
    ctx = cvs.getContext('2d');
    // 恢复上次位置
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
      if (Math.abs(dx) + Math.abs(dy) > 6) moved = true;
      setPos(ox + dx, oy + dy);
      e.preventDefault();
    }, { passive: false });

    host.addEventListener('touchend', function () {
      if (!dragging) return;
      dragging = false;
      var rect = host.getBoundingClientRect();
      try { localStorage.setItem('ywzj_orb_pos', JSON.stringify({ x: rect.left, y: rect.top })); } catch (e) { }
      if (!moved) Y.pages.openBrain();
    });

    host.addEventListener('click', function (e) {
      // 桌面上没有 touch 时兜底
      if (!('ontouchstart' in window) && !moved) Y.pages.openBrain();
    });
  }

  Y.orb = { init: init };
})();

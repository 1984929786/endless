/**
 * petinapp.js — 桌宠 3D 形象接入主 App 的编排层（ES module）
 *  - 懒加载：首次点太极球才创建 createPet（不拖慢首页）
 *  - 转场：太极球位置 → 2D 粒子炸开 → 凝聚成 100×150 小窗里 3D 人
 *  - 挂断：用户说「再见/结束/挂断」→ 原生派发 window 事件 ywzj-hangup → 散回太极球
 *  - 拖动人物窗口 = 移窗（与太极球一致）
 * 依赖：index.html 里已提供 importmap + #fx / #petStage / #petCanvas DOM。
 */
import { createPet } from './pet3d.js';

const Y = window.YWZJ;
const C = Y.core;

let pet = null, petReady = false, talking = false;
let stage, petCanvas, fx, fctx, orbHost;

/* ===== 2D 粒子层 ===== */
function sizeFx() {
  if (!fx) return;
  const d = Math.min(window.devicePixelRatio || 1, 1.5);
  fx.width = Math.round(innerWidth * d);
  fx.height = Math.round(innerHeight * d);
  fctx.setTransform(d, 0, 0, d, 0, 0);
}
const glowCache = {};
function glowOf(col) {
  if (glowCache[col]) return glowCache[col];
  const c = document.createElement('canvas'); c.width = c.height = 64;
  const g = c.getContext('2d');
  const grd = g.createRadialGradient(32, 32, 0, 32, 32, 32);
  grd.addColorStop(0, 'rgba(255,255,255,0.95)');
  grd.addColorStop(0.22, 'rgba(' + col + ',0.88)');
  grd.addColorStop(0.55, 'rgba(' + col + ',0.30)');
  grd.addColorStop(1, 'rgba(' + col + ',0)');
  g.fillStyle = grd; g.fillRect(0, 0, 64, 64);
  glowCache[col] = c;
  return c;
}
let particles = [];
// 2026-12-22 S102：转场粒子提质（DPR 清晰 + glow 精灵 + 拖尾 + 涡旋 + 收拢闪光）
const PALETTE = ['255,196,64', '255,150,80', '120,230,255', '180,150,255', '255,110,200', '140,255,180', '90,160,255'];
function burstTo(rect, onDone) {
  const cx = orbHost.getBoundingClientRect();
  const ox = cx.left + cx.width / 2, oy = cx.top + cx.height / 2;
  const tx = rect.x + rect.w / 2, ty = rect.y + rect.h / 2;
  const W = rect.w, H = rect.h;
  const DUR = 5.0, COLLAPSE_AT = 4.25, FLASH_DUR = 0.34;
  particles = [];
  let t0 = performance.now(), last = 0, done = false, doneAt = 0;
  function spawn() {
    const a = Math.random() * Math.PI * 2;
    const rad = Math.random() * 18;
    const sp = 1.6 + Math.random() * 4.4;
    particles.push({
      x: ox + Math.cos(a) * rad, y: oy + Math.sin(a) * rad,
      vx: Math.cos(a) * sp, vy: Math.sin(a) * sp - 1.0,
      tx: Math.max(16, Math.min(innerWidth - 16, tx + (Math.random() - 0.5) * W * 1.15)),
      ty: Math.max(16, Math.min(innerHeight - 16, ty + (Math.random() - 0.5) * H * 1.15)),
      age: 0, max: 0.9 + Math.random() * 1.1,
      size: 1.0 + Math.random() * 2.2,
      col: PALETTE[(Math.random() * PALETTE.length) | 0],
      spin: (Math.random() < 0.5 ? -1 : 1) * (0.020 + Math.random() * 0.060),
      ph: Math.random() * 6.28,
      big: Math.random() < 0.08
    });
  }
  (function step(now) {
    const t = (now - t0) / 1000;
    const dt = last ? Math.min(0.05, (now - last) / 1000) : 0.016;
    last = now;
    if (!talking) { fctx.globalCompositeOperation = 'source-over'; fctx.globalAlpha = 1; fctx.clearRect(0, 0, innerWidth, innerHeight); return; }
    fctx.clearRect(0, 0, innerWidth, innerHeight);
    if (!done) {
      if (t < COLLAPSE_AT) {
        if (particles.length < 200) {
          let n = 3 + (Math.random() < 0.15 ? 7 : 0);
          while (n-- > 0 && particles.length < 200) spawn();
        }
      } else if (t >= DUR) {
        done = true; doneAt = now;
        if (onDone) onDone();
      }
    }
    const collapse = t >= COLLAPSE_AT;
    const cf = collapse ? Math.min(1, Math.max(0, (t - COLLAPSE_AT) / (DUR - COLLAPSE_AT))) : 0;
    fctx.globalCompositeOperation = 'source-over';
    for (let i = particles.length - 1; i >= 0; i--) {
      const p = particles[i];
      p.age += dt;
      if (!collapse && p.age >= p.max) { particles.splice(i, 1); continue; }
      if (collapse) {
        const cdx = tx - p.x, cdy = ty - p.y;
        const pull = 0.085 + 0.115 * cf;
        p.x += cdx * pull + (-cdy) * p.spin * 0.010;
        p.y += cdy * pull + (cdx) * p.spin * 0.010;
      } else {
        p.vx *= 0.962; p.vy *= 0.962;
        p.x += p.vx; p.y += p.vy;
        const dx = p.x - tx, dy = p.y - ty;
        // 2026-12-23 S111：旋转角改小 + 屏幕内限位（同上，防粒子飞出屏幕）
        const ang = p.spin * 0.35;
        const ca = Math.cos(ang), sa = Math.sin(ang);
        p.x = tx + dx * ca - dy * sa;
        p.y = ty + dx * sa + dy * ca;
        p.x += (p.tx - p.x) * 0.016;
        p.y += (p.ty - p.y) * 0.016;
        p.x = Math.max(8, Math.min(innerWidth - 8, p.x));
        p.y = Math.max(8, Math.min(innerHeight - 8, p.y));
      }
      const tw = 0.55 + 0.45 * Math.sin(p.age * 9 + p.ph);
      const alpha = collapse ? (0.62 + 0.38 * cf) : Math.max(0, 1 - p.age / p.max) * (0.42 + 0.58 * tw);
      const rad = p.size * (collapse ? (3.0 + 1.3 * cf) : (2.5 + 1.4 * tw)) * (p.big ? 1.7 : 1);
      fctx.globalAlpha = Math.max(0, Math.min(1, alpha));
      fctx.drawImage(glowOf(p.col), p.x - rad, p.y - rad, rad * 2, rad * 2);
      if (p.size > 1.9 || p.big) {
        fctx.globalAlpha = Math.max(0, Math.min(1, alpha * 0.9));
        fctx.fillStyle = '#fff';
        fctx.beginPath();
        fctx.arc(p.x, p.y, p.size * 0.42, 0, 6.2832);
        fctx.fill();
      }
    }
    fctx.globalAlpha = 1;
    if (done) {
      const fe = (now - doneAt) / 1000;
      if (fe >= FLASH_DUR) {
        fctx.globalCompositeOperation = 'source-over';
        fctx.clearRect(0, 0, innerWidth, innerHeight);
        return;
      }
      const ff = fe / FLASH_DUR;
      const fr = 10 + 130 * ff;
      const fa = Math.max(0, 1 - ff);
      fctx.strokeStyle = 'rgba(255,224,150,' + (fa * 0.88).toFixed(3) + ')';
      fctx.lineWidth = 1.5 + 2.5 * fa;
      fctx.beginPath(); fctx.arc(tx, ty, fr, 0, 6.2832); fctx.stroke();
      fctx.fillStyle = 'rgba(255,240,200,' + (fa * 0.32).toFixed(3) + ')';
      fctx.beginPath(); fctx.arc(tx, ty, fr * 0.55, 0, 6.2832); fctx.fill();
    }
    requestAnimationFrame(step);
  })(t0);
}

/* ===== 进/出通话 ===== */
function ensurePet() {
  if (pet) return Promise.resolve(pet);
  pet = createPet({ canvas: petCanvas, basePath: './' });
  pet.onError(function (m) { console.warn('[pet]', m); });
  return pet.load(function () { }).then(function (info) {
    petReady = true;
    pet.setIdleActions(['wave', 'shift', 'think', 'shrug', 'nod', 'bashful']);
    return pet;
  });
}

function enterCall() {
  if (talking) return;
  talking = true;
  ensurePet().then(function () {
    const r = stage.getBoundingClientRect();
    if (orbHost) orbHost.classList.add('pet-hidden');
    setStatus('凝聚中…');
    // 2026-12-21 S99：5 秒粒子动态结束，瞬间组成人物
    burstTo({ x: r.left, y: r.top, w: r.width, h: r.height }, function () {
      if (!talking) return;
      stage.classList.add('on');
      setStatus('');
      pet.start();
      pet.setEmotion('happy');
      pet.play('idle');
    });
    startVoice();
  }).catch(function (e) {
    talking = false;
    setStatus('形象加载失败: ' + (e && e.message));
  });
}

/* ===== 语音启动 + 状态可视化（道友 2026-12-07） =====
 * 状态主要靠原生推送的 ywzj-voice-state 事件（每次引擎状态变都推，最可靠）；
 * 不依赖轮询 info 的字段解析（那个容易卡在初始文案）。
 * 文字显示在人物脚下（紧贴 #petStage）。
 */
let vpoll = null;
function startVoice() {
  let r = null;
  try { r = C.call('voice', 'start', {}); } catch (e) { setStatus('语音调用失败: ' + (e && e.message)); return; }
  // 不管 needMic 与否，都起轮询；needMic 时首次 tick 会提示，授权完成后自动刷新
  if (vpoll) { clearInterval(vpoll); vpoll = null; }
  // 立即拉一次，不等 700ms
  pollOnce(0);
  vpoll = setInterval(function () { pollOnce(1); }, 600);
}

// 根据 info 刷新脚下文字。stop=true 表示 talking 已结束，停轮询。
function pollOnce(isTick) {
  if (!talking) { if (vpoll) { clearInterval(vpoll); vpoll = null; } return; }
  let info;
  try { info = C.call('voice', 'info', {}); } catch (e) { return; }
  if (!info) return;
  if (info.error) { setStatus('语音错误: ' + info.error); return; }
  if (info.ready) {
    const s = info.state || '';
    if (info.partial) setStatus('听到：' + info.partial);
    else if (s === 'PROCESSING') setStatus('在想…');
    else if (s === 'SPEAKING') setStatus('在说话…');
    else if (s === 'LISTENING') setStatus('在听…');
    else setStatus('');
    return;
  }
  // 未就绪：needMic / loading / 启动中
  if (info.needMic) { setStatus('需要麦克风权限'); return; }
  if (info.loading) { setStatus('模型加载中…（首次较慢）'); return; }
  // 只在轮询若干次后才报“启动中”，避免闪
  if (isTick) setStatus('启动中…');
}

function setStatus(t) {
  if (!stage) return;
  let el = document.getElementById('petStatus');
  if (!el) {
    el = document.createElement('div');
    el.id = 'petStatus';
    // 绝对定位在 #petStage 内部底部（脚下），不遮聊天条
    el.style.cssText = 'position:absolute;left:50%;bottom:0;transform:translateX(-50%);' +
      'max-width:200px;font-size:11px;line-height:1.25;color:#f0e6d2;background:rgba(30,24,16,.78);' +
      'border-radius:8px;padding:2px 8px;z-index:2;text-align:center;' +
      'pointer-events:none;white-space:nowrap;overflow:hidden;text-overflow:ellipsis';
    stage.appendChild(el);
  }
  el.textContent = t || '';
  el.style.display = t ? 'block' : 'none';
}

/* 2026-12-12 18:2x 道友：「不需要显示什么音色选择这些」。
 * 原来人物上方那排「跟随情绪 / 嗓音A/B/C」已移除：音色由后方设置固定，
 * 情绪只走韵律，用户不需要在通话界面做这个选择。保留 hideVoicePicker 空实现，
 * 免得 exitCall 里还有调用点报 ReferenceError。
 */
function hideVoicePicker() {
  var box = document.getElementById('voicePick');
  if (box) { try { box.parentNode.removeChild(box); } catch (e) { } }
}

function exitCall() {
  if (!talking) return;
  talking = false;
  hideVoicePicker();
  if (vpoll) { clearInterval(vpoll); vpoll = null; }
  setStatus('');
  if (stage) stage.classList.remove('on');
  setTimeout(function () { if (pet) pet.stop(); }, 220);
  if (orbHost) orbHost.classList.remove('pet-hidden');
  try { if (pet) pet.setLipAuto(0); } catch (e) { }
  try { C.call('voice', 'stop', {}); } catch (e) { }
}

/* ===== 移窗（拖人物） ===== */
function petSetPos(x, y) {
  const W = innerWidth, H = innerHeight;
  x = Math.max(4, Math.min(W - 104, x));
  y = Math.max(60, Math.min(H - 154, y));
  if (stage) {
    stage.style.right = 'auto'; stage.style.bottom = 'auto';
    stage.style.left = x + 'px'; stage.style.top = y + 'px';
  }
  if (orbHost) {
    orbHost.style.right = 'auto'; orbHost.style.bottom = 'auto';
    orbHost.style.left = x + 'px'; orbHost.style.top = (y + 50) + 'px';
    try { localStorage.setItem('ywzj_orb_pos', JSON.stringify({ x: x, y: y + 50 })); } catch (e) { }
  }
}

function init() {
  stage = document.getElementById('petStage');
  petCanvas = document.getElementById('petCanvas');
  fx = document.getElementById('fx');
  orbHost = document.getElementById('orb');
  if (!stage || !petCanvas || !fx || !orbHost) return;
  fctx = fx.getContext('2d');
  sizeFx();
  addEventListener('resize', sizeFx);
  addEventListener('resize', function () { if (pet) pet.resize(); });

  // 太极球轻点 → 进/出通话（orb.js 派发 ywzj-orb-tap）
  addEventListener('ywzj-orb-tap', function () {
    if (!talking) enterCall(); else exitCall();
  });
  // 原生 ASR 检测「再见/结束/挂断」→ 挂断
  addEventListener('ywzj-hangup', function () { if (talking) exitCall(); });

  // 语音态驱动 3D + 脚下状态文字（事件靠谱，引擎每次变都推）
  addEventListener('ywzj-voice-state', function (e) {
    const st = (e && e.detail) || '';
    if (talking) {
      if (st === 'LISTENING') setStatus('在听…');
      else if (st === 'PROCESSING') setStatus('在想…');
      else if (st === 'SPEAKING') setStatus('在说话…');
      else if (st === 'IDLE') setStatus('');
    }
    if (!pet || !petReady) return;
    if (st === 'LISTENING') pet.setEmotion('relaxed');
    else if (st === 'PROCESSING') pet.setEmotion('neutral');
    else if (st === 'SPEAKING') pet.setEmotion('happy');
  });

  // 拖动人物窗 → 移窗
  let pdrag = false, psx = 0, psy = 0, pox = 0, poy = 0;
  stage.addEventListener('touchstart', function (e) {
    pdrag = true;
    const t0 = e.touches[0]; psx = t0.clientX; psy = t0.clientY;
    const r = stage.getBoundingClientRect(); pox = r.left; poy = r.top;
  }, { passive: true });
  stage.addEventListener('touchmove', function (e) {
    if (!pdrag) return;
    const t0 = e.touches[0];
    petSetPos(pox + (t0.clientX - psx), poy + (t0.clientY - psy));
  }, { passive: true });
  stage.addEventListener('touchend', function () { pdrag = false; }, { passive: true });
}

Y.pet = { init: init, enter: enterCall, exit: exitCall };
if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
else init();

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
  fx.width = innerWidth; fx.height = innerHeight;
}
let particles = [];
function burstTo(rect, onDone) {
  const cx = orbHost.getBoundingClientRect();
  const ox = cx.left + cx.width / 2, oy = cx.top + cx.height / 2;
  const tx = rect.x + rect.w / 2, ty = rect.y + rect.h / 2;
  particles = [];
  for (let i = 0; i < 90; i++) {
    const a = Math.random() * Math.PI * 2, rad = Math.random() * 22;
    particles.push({
      x: ox + Math.cos(a) * rad, y: oy + Math.sin(a) * rad,
      vx: (Math.random() - 0.5) * 6, vy: (Math.random() - 0.5) * 6,
      tx: tx + (Math.random() - 0.5) * rect.w * 0.7,
      ty: ty + (Math.random() - 0.5) * rect.h * 0.7,
      life: 0, max: 0.9 + Math.random() * 0.4,
      col: Math.random() < 0.5 ? '205,127,50' : '230,220,200'
    });
  }
  const t0 = performance.now();
  (function step() {
    const elapsed = (performance.now() - t0) / 1000;
    fctx.clearRect(0, 0, fx.width, fx.height);
    let alive = 0;
    for (const p of particles) {
      p.life += 0.016;
      if (p.life < p.max) {
        alive++;
        p.x += p.vx; p.y += p.vy; p.vx *= 0.92; p.vy *= 0.92;
        p.x += (p.tx - p.x) * (p.life > 0.2 ? 0.08 : 0);
        p.y += (p.ty - p.y) * (p.life > 0.2 ? 0.08 : 0);
        const alpha = 1 - p.life / p.max;
        fctx.fillStyle = 'rgba(' + p.col + ',' + (alpha * 0.9) + ')';
        fctx.beginPath(); fctx.arc(p.x, p.y, 2.2 * alpha + 0.5, 0, 7); fctx.fill();
      }
    }
    if (alive > 0) requestAnimationFrame(step);
    else { fctx.clearRect(0, 0, fx.width, fx.height); if (onDone) onDone(); }
  })();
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
    burstTo({ x: r.left, y: r.top, w: r.width, h: r.height }, function () { });
    stage.classList.add('on');
    if (orbHost) orbHost.classList.add('pet-hidden');
    pet.start();
    pet.setEmotion('happy');
    pet.play('idle');
    startVoice();
  }).catch(function (e) {
    talking = false;
    setStatus('形象加载失败: ' + (e && e.message));
  });
}

/* ===== 语音启动 + 状态可视化（道友 2026-12-07：点球“没反应没出声”） ===== */
let vpoll = null;
function startVoice() {
  setStatus('语音启动中…');
  let r;
  try { r = C.call('voice', 'start', {}); } catch (e) { setStatus('语音调用失败: ' + (e && e.message)); return; }
  if (r && r.needMic) {
    setStatus('需要麦克风权限，请在弹窗允许');
    // 授权后 MainActivity 会自动重启引擎；这里过会再拉状态轮询，确保能看到后续
    setTimeout(function () { if (talking) startVoicePollOnly(); }, 1500);
    return;
  }
  startVoicePollOnly();
}

function startVoicePollOnly() {
  let ticks = 0;
  if (vpoll) clearInterval(vpoll);
  vpoll = setInterval(function () {
    if (!talking) { clearInterval(vpoll); vpoll = null; return; }
    ticks++;
    let info;
    try { info = C.call('voice', 'info', {}); } catch (e) { return; }
    if (!info) return;
    if (info.error) { setStatus('语音错误: ' + info.error); return; }
    if (info.loading) { setStatus('模型加载中…（首次较慢）'); return; }
    if (!info.ready) { setStatus('语音未就绪'); return; }
    const s = info.state || '';
    if (info.partial) setStatus('听到：' + info.partial);
    else if (s === 'LISTENING') setStatus('在听…请说话');
    else if (s === 'PROCESSING') setStatus('在想…');
    else if (s === 'SPEAKING') setStatus('在说话…');
    else setStatus('就绪');
  }, 700);
}

function setStatus(t) {
  if (!stage) return;
  let el = document.getElementById('petStatus');
  if (!el) {
    el = document.createElement('div');
    el.id = 'petStatus';
    el.style.cssText = 'position:fixed;left:50%;bottom:8px;transform:translateX(-50%);' +
      'max-width:92%;font-size:12px;line-height:1.3;color:#f0e6d2;background:rgba(30,24,16,.82);' +
      'border:1px solid rgba(205,127,50,.4);border-radius:10px;padding:4px 10px;z-index:60;' +
      'text-align:center;pointer-events:none;white-space:nowrap;overflow:hidden;text-overflow:ellipsis';
    document.body.appendChild(el);
  }
  el.textContent = t || '';
  el.style.display = t ? 'block' : 'none';
}

function exitCall() {
  if (!talking) return;
  talking = false;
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

  // 语音态驱动 3D：听/想/说 → 表情（S4 语音接好后自动生效）
  addEventListener('ywzj-voice-state', function (e) {
    if (!pet || !petReady) return;
    const st = (e && e.detail) || '';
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

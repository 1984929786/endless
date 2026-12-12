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
    showVoicePicker();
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

/* ===== 语音风格选择（2026-12-12 道友：要带感情的语音） =====
 * 选项：
 *   跟随情绪（默认）= 引擎按每句情绪切音色/语速；
 *   嗓音 A/B/C = 锁一个声音，语速恒定。
 * 设置走 C.call('voice','style',{...})，原生落盘，下次进通话仍生效。
 * 为什么直接列数字：离线模型各说话人真实性别/年龄无文档，只能靠听；
 * 先给三档「听感差异最大」的，听出偏好后再细化。
 */
var VOICE_OPTIONS = [
  { key: 'emotion', label: '跟随情绪', emotion: true, sp: -1 },
  { key: 'v0', label: '嗓音A', emotion: false, sp: 0 },
  { key: 'v1', label: '嗓音B', emotion: false, sp: 1 },
  { key: 'v5', label: '嗓音C', emotion: false, sp: 5 }
];
var voicePick = 'emotion';

function loadVoicePref() {
  try {
    var info = C.call('voice', 'info', {});
    if (!info) return;
    if (info.emotionVoice === false) {
      var sp = (info.fixedSpeaker === undefined) ? 0 : info.fixedSpeaker;
      voicePick = 'v' + sp;
      // 后端给了不在选项里的说话人 → 兜底给 A
      if (!VOICE_OPTIONS.some(function (o) { return o.key === voicePick; })) voicePick = 'v0';
    } else {
      voicePick = 'emotion';
    }
  } catch (e) { }
}

function showVoicePicker() {
  if (!stage) return;
  loadVoicePref();
  var box = document.getElementById('voicePick');
  if (!box) {
    box = document.createElement('div');
    box.id = 'voicePick';
    // 放在人物上方，不挡脚下状态文字，也不挡聊天条
    box.style.cssText = 'position:absolute;left:50%;top:6px;transform:translateX(-50%);' +
      'display:flex;gap:4px;z-index:3;padding:3px;border-radius:10px;' +
      'background:rgba(30,24,16,.72)';
    stage.appendChild(box);
  }
  box.innerHTML = '';
  VOICE_OPTIONS.forEach(function (o) {
    var b = document.createElement('button');
    var on = o.key === voicePick;
    b.textContent = o.label;
    b.setAttribute('data-key', o.key);
    b.style.cssText = 'border:0;padding:3px 8px;border-radius:8px;font-size:11px;' +
      'color:' + (on ? '#1a1410' : '#e8dcc8') + ';' +
      'background:' + (on ? '#e8c98a' : 'transparent') + ';';
    b.addEventListener('click', function (ev) {
      ev.stopPropagation();
      pickVoice(o);
    });
    box.appendChild(b);
  });
  box.style.display = 'flex';
}

function pickVoice(o) {
  voicePick = o.key;
  try { C.call('voice', 'style', { emotionVoice: o.emotion, speaker: o.sp }); } catch (e) { }
  setStatus(o.emotion ? '语音：跟随情绪' : ('语音：' + o.label));
  showVoicePicker();
}

function hideVoicePicker() {
  var box = document.getElementById('voicePick');
  if (box) box.style.display = 'none';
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

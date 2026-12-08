/**
 * pet3d.js — 3D 桌宠人物内核（VRM + VRMA 动作）
 * 封装 three.js / three-vrm / three-vrm-animation 全部细节，对外只暴露简洁接口。
 *
 * 用法：
 *   import { createPet } from './modules/pet3d.js';
 *   const pet = createPet({ canvas, basePath: './' });
 *   await pet.load((pct)=>console.log(pct));
 *   pet.start();
 *   pet.play('greeting');            // 播放动作（默认循环）
 *   pet.play('jump', {once:true});   // 播放一次
 *   pet.setEmotion('happy');         // 情绪表情
 *   pet.setLip({aa:1, oh:0.3});      // 口型（0~1，可多值叠加）
 *   pet.setLipAuto(1);               // 自动随机口型（模拟说话），0 关闭
 *   pet.setYawDeg(30);               // 手动转向（拖动）
 *   pet.resize();                    // 容器变化时调用
 *   pet.stop();                      // 暂停渲染（后台省电）
 *
 * 设计约束（可搬迁）：不依赖宿主任何类/DOM 结构，只吃一个 canvas 元素 + basePath。
 */
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { VRMLoaderPlugin } from 'three-vrm';
import { VRMAnimationLoaderPlugin, createVRMAnimationClip } from 'three-vrm-animation';

// 动作短名 → 文件（相对于 basePath/model/）
// 只保留真动画：ARPAHLS(VRMA_01~07) + MayaVE(GL B)，全部有真实时长
const ACTION_FILES = {
  idle:      'VRMA_01.vrma',
  greeting:  'VRMA_02.vrma',
  peace:     'VRMA_03.vrma',
  shoot:     'VRMA_04.vrma',
  spin:      'VRMA_05.vrma',
  pose:      'VRMA_06.vrma',
  squat:     'VRMA_07.vrma',
  // MayaVE 真动画（GLB，53 通道，已验证）
  wave:      'anim_waving.vrma',
  clap:      'anim_clapping.vrma',
  think:     'anim_cute_think.vrma',
  nod:       'anim_hard_nod.vrma',
  shrug:     'anim_shrug.vrma',
  excited:   'anim_excited.vrma',
  handraise: 'anim_hand_raise.vrma',
  shakehead: 'anim_head_shake.vrma',
  thanks:    'anim_thankful.vrma',
  shift:     'anim_weight_shift.vrma',
  bashful:   'anim_bashful.vrma',
};

// three-vrm 标准表情名（VRM1，不是 VRM0 presetName）
const EMOTIONS = ['happy', 'angry', 'sad', 'relaxed', 'surprised'];
const VISEMES = ['aa', 'ih', 'ou', 'ee', 'oh'];
const MODEL_FILE = 'avA.vrm';

export function createPet(opt) {
  opt = opt || {};
  const canvas = opt.canvas;
  const basePath = opt.basePath || './';
  const modelUrl = basePath + 'model/' + MODEL_FILE;
  const animBase = basePath + 'model/';

  let renderer, scene, camera;
  let vrm = null, em = null, mixer = null, currentAction = null;
  let modelH = 1.5;
  const root = new THREE.Group();
  let yaw = 0;             // 当前目标朝向（弧度）
  let clock = null;
  let running = false, raf = null;
  let lipAuto = 0;         // >0 时自动口型强度
  let talkMode = false;
  let idleMode = true;     // 待机微呼吸（不播 clip 时生效）
  let idleNodes = null;    // {spine,chest,head,hips} 归一化骨节点
  let idleT = 0;
  let idle2Idle = true;    // 当前是否处于待机（自动插播小动作的前提）
  let idlePool = [];       // 待机随机小动作候选（真动画名）
  let idleTimer = null;
  let errCb = null;

  const animCache = new Map();
  const loader = new GLTFLoader(); loader.register(p => new VRMLoaderPlugin(p));
  const animLoader = new GLTFLoader(); animLoader.register(p => new VRMAnimationLoaderPlugin(p));

  function setup() {
    // 2026-12-09 s26：诊断 + 降级。若 high-performance 上下文建失败（GPU 被占/驱动受限），
    // 旧代码直接抛 → 整个人物不显示且无提示。这里先试 high-performance，失败退回默认。
    try {
      renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    } catch (e1) {
      try { window.YWZJ && YWZJ.core && YWZJ.core.call('diag','note',{text:'WebGL hp 失败: '+e1.message+'，退默认'}); } catch(_){}
      renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true });
    }
    try { window.YWZJ && YWZJ.core && YWZJ.core.call('diag','note',{text:'WebGL ok ctx='+(renderer.getContext()?'yes':'no')+' canvas='+canvas.clientWidth+'x'+canvas.clientHeight}); } catch(_){}
    // 2026-12-07：dpr 封顶从 2 降到 1.5。手机 dpr=3，100×150 小窗封顶2时是 200×300 像素，
    // 降到 1.5 → 150×225，填充率少约 44%，视觉几乎无差（本来就小）。减 GPU 压力。
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 1.5));
    renderer.setSize(canvas.clientWidth || window.innerWidth, canvas.clientHeight || window.innerHeight, false);
    renderer.outputColorSpace = THREE.SRGBColorSpace;
    renderer.toneMapping = THREE.ACESFilmicToneMapping;

    scene = new THREE.Scene();
    camera = new THREE.PerspectiveCamera(30, (canvas.clientWidth || window.innerWidth) / (canvas.clientHeight || window.innerHeight), 0.05, 100);

    const key = new THREE.DirectionalLight(0xffffff, 2.4); key.position.set(1.5, 3, 3); scene.add(key);
    const fill = new THREE.DirectionalLight(0xaaccff, 0.9); fill.position.set(-2, 1.5, 1); scene.add(fill);
    const rim = new THREE.DirectionalLight(0xffddaa, 1.2); rim.position.set(0, 2, -3); scene.add(rim);
    scene.add(new THREE.AmbientLight(0xffffff, 0.9));
    scene.add(root);

    clock = new THREE.Clock();
  }

  function fitCamera() {
    const W = canvas.clientWidth || window.innerWidth;
    const H = canvas.clientHeight || window.innerHeight;
    const vFov = camera.fov * Math.PI / 180;
    const fillRatio = H >= W ? 0.86 : 0.74;
    const dist = (modelH / fillRatio) / (2 * Math.tan(vFov / 2));
    const cy = modelH * 0.50;
    camera.position.set(0, cy, dist);
    camera.lookAt(0, cy - modelH * 0.02, 0);
  }

  function resize() {
    if (!renderer) return;
    const W = canvas.clientWidth || window.innerWidth;
    const H = canvas.clientHeight || window.innerHeight;
    renderer.setSize(W, H, false);
    camera.aspect = W / H;
    camera.updateProjectionMatrix();
    fitCamera();
  }

  function load(onProgress) {
    setup();
    return new Promise((resolve, reject) => {
      loader.load(modelUrl, (g) => {
        try {
          vrm = g.userData.vrm;
          em = vrm.expressionManager;
          const meta = vrm.meta && vrm.meta.metaVersion;
          const isVRM0 = meta === '0' || meta === 0 || !(vrm.meta && vrm.meta.metaVersion);
          if (isVRM0) vrm.scene.rotation.y = Math.PI;
          root.add(vrm.scene);
          try {
            const bb = new THREE.Box3().setFromObject(root);
            modelH = bb.getSize(new THREE.Vector3()).y || 1.5;
          } catch (_) { }
          fitCamera();
          mixer = new THREE.AnimationMixer(vrm.scene);
          if (errCb) errCb('load ok exprs=' + (em ? em.expressions.length : 'null') + ' modelH=' + modelH.toFixed(3) + ' children=' + vrm.scene.children.length + ' vis=' + vrm.scene.visible);
          resolve({ expressions: em ? em.expressions.length : 0 });
        } catch (ex) {
          if (errCb) errCb('load callback 抛错: ' + (ex && ex.message) + ' @ ' + (ex && ex.stack ? String(ex.stack).split('\n')[1] : ''));
          reject(ex);
        }
      },
        (p) => { if (onProgress && p.total) onProgress(Math.round(p.loaded / p.total * 100)); },
        (e) => {
          if (errCb) errCb('模型加载失败: ' + (e && (e.message || e.type || String(e))));
          reject(e);
        }
      );
    });
  }

  async function loadAnim(name) {
    const file = ACTION_FILES[name] || name;
    const url = animBase + file;
    if (animCache.has(url)) return animCache.get(url);
    const gltf = await animLoader.loadAsync(url);
    const anim = gltf.userData.vrmAnimations && gltf.userData.vrmAnimations[0];
    if (!anim) throw new Error('no vrmAnimation in ' + url);
    animCache.set(url, anim);
    return anim;
  }

  async function play(name, o) {
    o = o || {};
    if (!vrm || !mixer) return;
    idle2Idle = (name === 'idle');   // 只有播 idle 才算“在待机”，否则暂停自动插播
    try {
      const anim = await loadAnim(name);
      const clip = createVRMAnimationClip(anim, vrm);
      const action = mixer.clipAction(clip);
      action.reset();
      const isStatic = !(clip.duration > 0.15);   // duration~0 = 单帧静态姿势
      if (isStatic) { action.setLoop(THREE.LoopOnce, 1); action.clampWhenFinished = true; }
      else if (o.once) { action.setLoop(THREE.LoopOnce, 1); action.clampWhenFinished = true; }
      else { action.setLoop(THREE.LoopRepeat, Infinity); action.clampWhenFinished = false; }
      // 播完回待机：监听该 action 的 finished（静态姿势不回，保持）
      if (o.once && o.then && !isStatic) {
        const onFin = (e) => {
          if (e.action === action) {
            mixer.removeEventListener('finished', onFin);
            try { o.then(); } catch (_) { }
          }
        };
        mixer.addEventListener('finished', onFin);
      }
      if (currentAction && currentAction !== action) currentAction.fadeOut(0.5);
      action.setEffectiveWeight(1).fadeIn(0.5).play();
      currentAction = action;
    } catch (e) { if (errCb) errCb('VRMA ERR: ' + e.message); }
  }

  function setEmotion(name) {
    if (!em) return;
    EMOTIONS.forEach(e => { try { em.setValue(e, 0); } catch (_) { } });
    try { em.setValue(name, 1); } catch (_) { }
  }

  // 直接设口型；传 {aa:1,oh:0.5}，未列出的 viseme 归零
  function setLip(vals) {
    if (!em) return;
    VISEMES.forEach(v => { try { em.setValue(v, (vals && vals[v]) || 0); } catch (_) { } });
  }

  function setLipAuto(v) {
    lipAuto = v > 0 ? Math.min(v, 1) : 0;
    talkMode = lipAuto > 0;
    if (!talkMode) setLip({});
  }

  function setYawDeg(deg) { yaw = deg * Math.PI / 180; }

  // 限帧：3D 桌面宠不需要 60fps，30fps 视觉上完全够，GPU/CPU 负载减半，
  // 减少和聊天流式渲染抢主线程/GPU（道友 2026-12-07 报「卡顿+回复延迟」）。
  let lastRender = 0;
  const MIN_FRAME = 1000 / 30;
  function tick() {
    if (!running) return;
    raf = requestAnimationFrame(tick);
    const now = performance.now();
    if (now - lastRender < MIN_FRAME) return;   // 限帧：未到下一帧就先回去
    const dt = Math.min(clock.getDelta(), 0.05), t = clock.elapsedTime;
    lastRender = now;
    try {
      if (vrm) {
        root.rotation.y += (yaw - root.rotation.y) * (1 - Math.exp(-8 * dt));
        if (talkMode && lipAuto > 0) {
          const idx = Math.floor(t * 4) % VISEMES.length;
          VISEMES.forEach((v, i) => { try { em.setValue(v, i === idx ? lipAuto : 0); } catch (_) { } });
        }
        if (mixer) mixer.update(dt);
        // 待机微呼吸：只对整个模型做极小的整体起伏+缩放，不碰骨骼（避骨骼旋转累积导致姿势扭曲）
        const clipRunning = currentAction && currentAction.isRunning && currentAction.isRunning();
        if (idleMode && !clipRunning) {
          idleT += dt;
          const breathe = Math.sin(idleT * 1.15);
          root.position.y = breathe * 0.006;              // 整体轻微上下浮（米）
          const s = 1 + breathe * 0.004;                    // 胸腔呼吸的极微小缩放
          root.scale.set(s, s, s);
        } else {
          root.position.y = 0; root.scale.set(1, 1, 1);
        }
        vrm.update(dt);
      }
      renderer.render(scene, camera);
    } catch (e) { if (errCb) errCb('ERR: ' + e.message); }
  }

  // 眨眼（非说话时）
  let blinkTimer = null;
  function startBlink() {
    stopBlink();
    blinkTimer = setInterval(() => {
      if (!em || talkMode) return;
      try { em.setValue('blink', 1); setTimeout(() => { try { em.setValue('blink', 0); } catch (_) { } }, 110); } catch (_) { }
    }, 3400);
  }
  function stopBlink() { if (blinkTimer) { clearInterval(blinkTimer); blinkTimer = null; } }

  function setIdleMode(on) { idleMode = on !== false; }

  // 待机自动插播：每隔 8~20s 从池里随机挑一个真动画播一次，播完回 idle
  function setIdleActions(pool) {
    idlePool = (pool || []).slice();
    scheduleIdleAction();
  }
  function scheduleIdleAction() {
    if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; }
    if (!idlePool.length) return;
    const wait = 8000 + Math.random() * 12000;
    idleTimer = setTimeout(() => {
      if (idle2Idle && !talkMode) {
        const pick = idlePool[Math.floor(Math.random() * idlePool.length)];
        play(pick, { once: true, then: () => { play('idle', { once: false }); scheduleIdleAction(); } });
      } else {
        scheduleIdleAction();
      }
    }, wait);
  }
  function stopIdleActions() { if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; } }

  // 页面不可见时自动停渲染，回来再继续（省电，不抢后台）
  let visBound = false;
  function bindVis() {
    if (visBound) return; visBound = true;
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) {
        if (raf) { cancelAnimationFrame(raf); raf = null; }
      } else if (running && !raf) {
        lastRender = 0; tick();
      }
    });
  }
  function start() {
    if (running) return;
    running = true; clock.start(); startBlink(); bindVis(); tick();
  }
  function stop() {
    running = false; if (raf) { cancelAnimationFrame(raf); raf = null; }
    stopBlink(); stopIdleActions();
  }

  return {
    load, play, setEmotion, setLip, setLipAuto, setYawDeg, start, stop, resize, setIdleMode, setIdleActions, stopIdleActions,
    onError(cb) { errCb = cb; },
    get ready() { return !!vrm; },
    get height() { return modelH; },
  };
}

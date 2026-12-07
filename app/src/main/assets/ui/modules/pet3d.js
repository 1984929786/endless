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
const ACTION_FILES = {
  idle:      'VRMA_01.vrma',
  greeting:  'VRMA_02.vrma',
  peace:     'VRMA_03.vrma',
  shoot:     'VRMA_04.vrma',
  spin:      'VRMA_05.vrma',
  pose:      'VRMA_06.vrma',
  squat:     'VRMA_07.vrma',
  angry:     'anim_Angry.vrma',
  blush:     'anim_Blush.vrma',
  goodbye:   'anim_Goodbye.vrma',
  jump:      'anim_Jump.vrma',
  look:      'anim_LookAround.vrma',
  relax:     'anim_Relax.vrma',
  sleepy:    'anim_Sleepy.vrma',
  surprised: 'anim_Surprised.vrma',
  thinking:  'anim_Thinking.vrma',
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
  let errCb = null;

  const animCache = new Map();
  const loader = new GLTFLoader(); loader.register(p => new VRMLoaderPlugin(p));
  const animLoader = new GLTFLoader(); animLoader.register(p => new VRMAnimationLoaderPlugin(p));

  function setup() {
    renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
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
        vrm = g.userData.vrm;
        em = vrm.expressionManager;
        const meta = vrm.meta && vrm.meta.metaVersion;
        const isVRM0 = meta === '0' || meta === 0 || !(vrm.meta && vrm.meta.metaVersion);
        if (isVRM0) vrm.scene.rotation.y = Math.PI;
        root.add(vrm.scene);
        // 缓存待机微动需要的人化骨节点
        try {
          const hn = (n) => vrm.humanoid.getNormalizedBoneNode(n);
          idleNodes = { spine: hn('spine'), chest: hn('chest'), head: hn('head'), hips: hn('hips') };
        } catch (_) { idleNodes = null; }
        try {
          const bb = new THREE.Box3().setFromObject(root);
          modelH = bb.getSize(new THREE.Vector3()).y || 1.5;
        } catch (_) { }
        fitCamera();
        mixer = new THREE.AnimationMixer(vrm.scene);
        // 不自动播 idle clip：待机走程序化呼吸微动（避免循环播全身动作显得机械）
        resolve({ expressions: em.expressions.length });
      },
        (p) => { if (onProgress && p.total) onProgress(Math.round(p.loaded / p.total * 100)); },
        (e) => reject(e)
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
    try {
      const anim = await loadAnim(name);
      const clip = createVRMAnimationClip(anim, vrm);
      const action = mixer.clipAction(clip);
      action.reset();
      if (o.once) { action.setLoop(THREE.LoopOnce, 1); action.clampWhenFinished = true; }
      else { action.setLoop(THREE.LoopRepeat, Infinity); action.clampWhenFinished = false; }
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

  function tick() {
    if (!running) return;
    raf = requestAnimationFrame(tick);
    const dt = Math.min(clock.getDelta(), 0.05), t = clock.elapsedTime;
    try {
      if (vrm) {
        root.rotation.y += (yaw - root.rotation.y) * (1 - Math.exp(-8 * dt));
        if (talkMode && lipAuto > 0) {
          const idx = Math.floor(t * 4) % VISEMES.length;
          VISEMES.forEach((v, i) => { try { em.setValue(v, i === idx ? lipAuto : 0); } catch (_) { } });
        }
        if (mixer) mixer.update(dt);
        // 待机微呼吸：仅在 idleMode 且没有正在跑的全身 clip 动作时施加（正弦微动，不机械重复）
        const clipRunning = currentAction && currentAction.isRunning && currentAction.isRunning();
        if (idleMode && idleNodes && !clipRunning) {
          idleT += dt;
          const br = Math.sin(idleT * 1.6) * 0.018;         // 胸胅呼吸
          const sway = Math.sin(idleT * 0.7) * 0.03;         // 整体微摆
          const bob = Math.sin(idleT * 1.1) * 0.04;          // 头轻点头
          try { if (idleNodes.chest) idleNodes.chest.rotation.x += br; } catch (_) { }
          try { if (idleNodes.spine) idleNodes.spine.rotation.z += sway; } catch (_) { }
          try { if (idleNodes.head) { idleNodes.head.rotation.x += bob; idleNodes.head.rotation.y += sway * 0.6; } } catch (_) { }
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

  function start() {
    if (running) return;
    running = true; clock.start(); startBlink(); tick();
  }
  function stop() {
    running = false; if (raf) { cancelAnimationFrame(raf); raf = null; }
    stopBlink();
  }

  return {
    load, play, setEmotion, setLip, setLipAuto, setYawDeg, start, stop, resize, setIdleMode,
    onError(cb) { errCb = cb; },
    get ready() { return !!vrm; },
    get height() { return modelH; },
  };
}

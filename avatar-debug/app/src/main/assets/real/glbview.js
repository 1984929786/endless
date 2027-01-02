/**
 * glbview.js — GLB 展示器（带动作交叉淡入淡出）
 * 接口：createGlbView({ canvas, url, onActionChange }) → { load(), start(), stop(), resize(), setYaw(deg), playClip(name) }
 *
 * 2027-01-02 连贯性改造：
 *  - 动作切换走 crossfade（旧动作 fadeOut + 新动作 fadeIn），不再 stop 后瞬跳
 *  - 手势类动作一律 one-shot：播完自动淡回待机（原来全部 LoopRepeat，按一次会永远挥下去）
 *  - 同一个动作连点防抖（0.4s 内不重启），避免反复回到首帧
 *  - 去掉 30fps 节流，改为每帧渲染 + 自适应 pixelRatio（掉帧才降分辨率）
 */
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { MeshoptDecoder } from 'three/addons/libs/meshopt_decoder.module.js';

const ONESHOT = new Set([
  'waving', 'clapping', 'turn', 'thankful', 'excited', 'cute_think',
  'hand_raise', 'bashful', 'weight_shift', 'hard_nod', 'head_shake', 'shrug',
]);
const FADE_IN = 0.45, FADE_OUT = 0.6;
const IDLE = 'stand';

export function createGlbView(opt) {
  const canvas = opt.canvas;
  const url = opt.url;
  const onActionChange = opt.onActionChange;

  let renderer, scene, camera, root, clock;
  let modelH = 1.5;
  let running = false, raf = null;
  let yaw = 0.15, pitch = 0;
  let drag = false, lastX = 0, lastY = 0;
  let mixer = null, clipMap = {}, curAction = null, curName = null;
  let autoSpin = false; // 无骨骼动画的静态模型：自动缓慢转圈
  const actionByName = {};
  // 权重层：{act, w, target, dur}。每帧手动线性推进权重，保证任意时刻权重连续（无瞬跳）
  const layers = [];
  let prCap = Math.min(window.devicePixelRatio || 1, 1.5), pr = prCap;
  let perfAcc = 0, perfN = 0;

  function setSize() {
    const W = canvas.clientWidth || window.innerWidth;
    const H = canvas.clientHeight || window.innerHeight;
    renderer.setPixelRatio(pr);
    renderer.setSize(W, H, false);
    camera.aspect = W / H;
    camera.updateProjectionMatrix();
    fit();
  }

  function fit() {
    const vFov = camera.fov * Math.PI / 180;
    const dist = (modelH / 1.0) / (2 * Math.tan(vFov / 2)); // 2027-01-02: 0.9 → 1.0，角色撑满画面（道友：画面里显得更大）
    const cy = modelH * 0.5;
    camera.position.set(0, cy, dist);
    camera.lookAt(0, cy, 0);
  }

  function setup() {
    renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    renderer.setPixelRatio(pr);
    renderer.outputColorSpace = THREE.SRGBColorSpace;
    renderer.toneMapping = THREE.ACESFilmicToneMapping;
    renderer.toneMappingExposure = 0.98;

    scene = new THREE.Scene();
    camera = new THREE.PerspectiveCamera(30, 1, 0.01, 200);

    scene.add(new THREE.HemisphereLight(0xfff4e4, 0x8a8f99, 1.25));
    const key = new THREE.DirectionalLight(0xfff1de, 1.9); key.position.set(1.2, 2.0, 2.4); scene.add(key);
    const fill = new THREE.DirectionalLight(0xbfd4ff, 0.75); fill.position.set(-2, 1.0, 1.5); scene.add(fill);
    const rim = new THREE.DirectionalLight(0xffe2c0, 0.9); rim.position.set(0, 1.8, -2.4); scene.add(rim);

    root = new THREE.Group();
    scene.add(root);
    clock = new THREE.Clock();

    canvas.addEventListener('pointerdown', (e) => { drag = true; lastX = e.clientX; lastY = e.clientY; try { canvas.setPointerCapture(e.pointerId); } catch (_) {} });
    canvas.addEventListener('pointermove', (e) => {
      if (!drag) return;
      yaw += (e.clientX - lastX) * 0.008;
      pitch = Math.max(-0.5, Math.min(0.5, pitch + (e.clientY - lastY) * 0.004));
      lastX = e.clientX; lastY = e.clientY;
    });
    const end = () => { drag = false; };
    canvas.addEventListener('pointerup', end);
    canvas.addEventListener('pointercancel', end);
  }

  function load() {
    setup();
    return new Promise((resolve, reject) => {
      const gl = new GLTFLoader();
      try { gl.setMeshoptDecoder(MeshoptDecoder); } catch (_) {}
      gl.load(url, (g) => {
        const m = g.scene;
        root.add(m);
        m.traverse((o) => { if (o.material && o.material.color) o.material.color.setRGB(1.06, 0.985, 0.88); if (o.material && o.material.map) { o.material.map.anisotropy = 8; o.material.map.needsUpdate = true; } });
        if (g.animations && g.animations.length) {
          autoSpin = false;
          mixer = new THREE.AnimationMixer(m);
          for (const c of g.animations) clipMap[c.name] = c;
          // 动作播完 → 淡回待机
          mixer.addEventListener('finished', (e) => {
            const a = e.action;
            if (a === curAction && curName && ONESHOT.has(curName)) {
              // 手势播完 → 淡回待机（权重层会把它 fade 到 0 后自动 stop）
              playClip(IDLE, { fade: FADE_OUT });
            }
          });
        }
        try {
          root.updateMatrixWorld(true);
          const geomBB = (o) => { const box = new THREE.Box3(); o.traverse(x => { if (x.isMesh && x.geometry) { x.geometry.computeBoundingBox(); box.union(x.geometry.boundingBox.clone().applyMatrix4(x.matrixWorld)); } }); return box; };
          let bb = geomBB(root);
          let size = bb.getSize(new THREE.Vector3());
          // 自动摆正：最高轴在 Z 就绕 X 转 -90°（Z-up → Y-up）
          if (size.z > size.y * 1.2) {
            const qx = new THREE.Quaternion().setFromAxisAngle(new THREE.Vector3(1, 0, 0), -Math.PI / 2);
            const qy = new THREE.Quaternion().setFromAxisAngle(new THREE.Vector3(0, 1, 0), -Math.PI / 2);
            m.quaternion.copy(qy.multiply(qx));  // Z-up → Y-up，正面朝 +Z
            root.updateMatrixWorld(true);
            bb = geomBB(root);
            size = bb.getSize(new THREE.Vector3());
          }
          modelH = size.y || 1.5;
          const c = bb.getCenter(new THREE.Vector3());
          m.position.x -= c.x;
          m.position.y -= c.y - modelH * 0.5;
          m.position.z -= c.z;
        } catch (_) {}
        autoSpin = !(g.animations && g.animations.length);
        setSize();
        resolve();
      }, undefined, (e) => reject(e));
    });
  }

  function tick() {
    if (!running) return;
    raf = requestAnimationFrame(tick);
    const dt = Math.min(clock.getDelta(), 0.05);
    // 静态模型自动转圈；有动画时由手指拖动控制视角（yaw/pitch）
    if (autoSpin && !drag) yaw += dt * 0.55;
    root.rotation.y = yaw;
    root.rotation.x = pitch;
    // 权重线性交叉淡入淡出（按各自 duration 计速）
    for (let i = layers.length - 1; i >= 0; i--) {
      const l = layers[i];
      const step = dt / Math.max(0.001, l.dur);
      if (l.w < l.target) l.w = Math.min(l.target, l.w + step);
      else if (l.w > l.target) l.w = Math.max(l.target, l.w - step);
      l.act.setEffectiveWeight(l.w);
      if (l.target === 0 && l.w <= 0) { try { l.act.stop(); } catch (_) {} layers.splice(i, 1); }
    }
    if (mixer) mixer.update(dt);
    renderer.render(scene, camera);
    // 自适应分辨率：持续掉帧就降 pixelRatio（只降不升，防抖）
    perfAcc += dt; perfN++;
    if (perfN >= 45) {
      const avg = perfAcc / perfN;
      if (avg > 0.024 && pr > 0.8) {
        pr = Math.max(0.8, pr - 0.15);
        setSize();
      }
      perfAcc = 0; perfN = 0;
    }
  }

  function start() { if (running) return; running = true; clock.start(); tick(); }
  function stop() { running = false; if (raf) { cancelAnimationFrame(raf); raf = null; } }
  function resize() { if (renderer) setSize(); }
  function setYaw(deg) { yaw = deg * Math.PI / 180; }

  /**
   * playClip(name, {fade}) — 交叉淡入播放
   * 手势类 one-shot，播完自动淡回 stand；stand 循环。
   * 0.4s 内连点同一动作忽略（避免重启闪回首帧）。
   */
  function playClip(name, o) {
    if (!mixer) return false;
    const clip = clipMap[name];
    if (!clip) return false;
    const opt2 = o || {};
    const fadeIn = opt2.fade !== undefined ? opt2.fade : FADE_IN;
    const fadeOut = opt2.fade !== undefined ? opt2.fade : FADE_OUT;
    const one = ONESHOT.has(name);

    // 同一动作连点 = 忽略（避免把正在播的动作拽回首帧）
    if (curName === name) return true;

    let next = actionByName[name];
    if (!next) { next = mixer.clipAction(clip); actionByName[name] = next; }
    next.stop();
    next.reset();
    next.enabled = true;
    next.setEffectiveTimeScale(1);
    next.clampWhenFinished = true;
    next.setLoop(one ? THREE.LoopOnce : THREE.LoopRepeat, one ? 1 : Infinity);
    next.setEffectiveWeight(0);
    next.play();

    // 其余层全部淡出
    for (const l of layers) { if (l.act !== next) { l.target = 0; l.dur = fadeOut; } }
    const old = layers.find(l => l.act === next);
    if (old) { old.w = 0; old.target = 1; old.dur = fadeIn; } // 复用残留层：从 0 起淡入
    else layers.push({ act: next, w: 0, target: 1, dur: fadeIn });

    curAction = next;
    curName = name;
    if (typeof onActionChange === 'function') { try { onActionChange(name); } catch (_) {} }
    return true;
  }

  function listClips() { return Object.keys(clipMap); }

  function currentClip() { return curName; }

  return { load, start, stop, resize, setYaw, playClip, listClips, currentClip };
}

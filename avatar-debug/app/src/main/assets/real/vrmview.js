/**
 * vrmview.js — VRM + VRMA 展示器（跟主 APP pet3d 同一套 three-vrm 管线）
 * 接口：createVrmView({ canvas, url, animBase, actions, oneshot, idle })
 *   → { load(), start(), stop(), resize(), setYaw(deg), playClip(name), listClips() }
 *
 * 视图控制（2026-12-28 重做）：
 *  - 相机绕人物环视（水平拖动=转模型，竖直拖动=俯仰），人物不倾倒（之前 root.rotation.x 会把整个人扳倒）
 *  - 灯光跟相机同转 → 背面也是同一套打光，不会转到背面变黑
 *  - 拖动用目标值+指数平滑，不跟手发抖
 *  - canvas touch-action:none（WebView 不再把滑动当页面手势抢走）
 *  - 自适应分辨率：帧率低自动降 pixelRatio（1.25 → 0.8）
 */
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { VRMLoaderPlugin } from 'three-vrm';
import { VRMAnimationLoaderPlugin, createVRMAnimationClip } from 'three-vrm-animation';

export function createVrmView(opt) {
  const canvas = opt.canvas, url = opt.url;
  const animBase = opt.animBase || './model/';
  const actions = opt.actions || {};
  const oneshot = new Set(opt.oneshot || []);   // 一段式动作（播完回待机，避免循环点跳帧）
  const idleName = opt.idle || 'idle';
  let renderer, scene, camera, lightRig, root, clock, vrm = null, mixer = null;
  let modelH = 1.5, running = false, raf = null, curAction = null;
  const view = { yaw: -0.15, pitch: 0.02, yawT: -0.15, pitchT: 0.02, dist: 3 }; // 相机方位角/俯仰（弧度）
  let drag = false, lastX = 0, lastY = 0;
  const YAW0 = -0.15, PITCH0 = 0.02, PITCH_MIN = -0.22, PITCH_MAX = 0.42;
  const animCache = {}, clipCache = {}, bakedClips = {};
  let prCap = Math.min((typeof window !== 'undefined' && window.devicePixelRatio) || 1, 1.25);
  let pr = prCap, perfAcc = 0, perfN = 0;
  const loader = new GLTFLoader(); loader.register(p => new VRMLoaderPlugin(p));
  const animLoader = new GLTFLoader(); animLoader.register(p => new VRMAnimationLoaderPlugin(p));

  function setSize() {
    const W = canvas.clientWidth || innerWidth, H = canvas.clientHeight || innerHeight;
    renderer.setSize(W, H, false); camera.aspect = W / H; camera.updateProjectionMatrix();
    fit();
  }
  function updateCam() {
    // 相机绕中心 (0, modelH/2, 0) 球面环视
    const cy = modelH * 0.5;
    const cp = Math.cos(view.pitch), sp = Math.sin(view.pitch);
    camera.position.set(
      view.dist * Math.sin(view.yaw) * cp,
      cy + view.dist * sp,
      view.dist * Math.cos(view.yaw) * cp
    );
    camera.lookAt(0, cy, 0);
    if (lightRig) lightRig.rotation.y = view.yaw; // 灯光跟着相机，背面同样打光
  }
  function fit() {
    const vFov = camera.fov * Math.PI / 180;
    view.dist = (modelH / 0.9) / (2 * Math.tan(vFov / 2));
    updateCam();
  }
  function setup() {
    renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    renderer.setPixelRatio(pr);
    renderer.outputColorSpace = THREE.SRGBColorSpace;
    renderer.toneMapping = THREE.ACESFilmicToneMapping; renderer.toneMappingExposure = 1.06;
    scene = new THREE.Scene();
    camera = new THREE.PerspectiveCamera(30, 1, 0.01, 200);
    scene.add(new THREE.HemisphereLight(0xfff7f0, 0x8a8f99, 1.45));
    lightRig = new THREE.Group(); scene.add(lightRig);
    const key = new THREE.DirectionalLight(0xfff8f0, 2.0); key.position.set(0.9, 1.6, 2.8); lightRig.add(key);
    const fill = new THREE.DirectionalLight(0xc9d8ff, 0.85); fill.position.set(-2, 1.0, 1.5); lightRig.add(fill);
    const rim = new THREE.DirectionalLight(0xffe2c0, 0.75); rim.position.set(0, 1.8, -2.4); lightRig.add(rim);
    root = new THREE.Group(); scene.add(root); clock = new THREE.Clock();
    try { canvas.style.touchAction = 'none'; } catch (_) {}
    // 一段式动作播完 → 自动回待机
    // (mixer 在 load() 里创建，见下)
    canvas.addEventListener('pointerdown', (e) => {
      drag = true; lastX = e.clientX; lastY = e.clientY;
      try { canvas.setPointerCapture(e.pointerId); } catch (_) {}
      if (e.cancelable) e.preventDefault();
    });
    canvas.addEventListener('pointermove', (e) => {
      if (!drag) return;
      view.yawT -= (e.clientX - lastX) * 0.008;
      view.pitchT = Math.max(PITCH_MIN, Math.min(PITCH_MAX, view.pitchT + (e.clientY - lastY) * 0.003));
      lastX = e.clientX; lastY = e.clientY;
      if (e.cancelable) e.preventDefault();
    });
    const end = () => { drag = false; };
    canvas.addEventListener('pointerup', end); canvas.addEventListener('pointercancel', end);
  }
  function load() {
    setup();
    return new Promise((resolve, reject) => {
      loader.load(url, (g) => {
        vrm = g.userData.vrm;
        root.add(vrm.scene);
        for (const c of (g.animations || [])) { if (c && c.name) bakedClips[c.name] = c; }
        try {
          const maxA = renderer.capabilities && renderer.capabilities.getMaxAnisotropy ? renderer.capabilities.getMaxAnisotropy() : 1;
          if (maxA > 1) vrm.scene.traverse((o) => {
            if (o.isMesh && o.material) for (const k of ['map', 'normalMap']) {
              const t = o.material[k];
              if (t) { t.anisotropy = Math.min(maxA, 8); t.needsUpdate = true; }
            }
          });
        } catch (_) {}
        try {
          root.updateMatrixWorld(true);
          const bb = new THREE.Box3().setFromObject(root);
          const sz = bb.getSize(new THREE.Vector3()); modelH = sz.y || 1.5;
          const c = bb.getCenter(new THREE.Vector3());
          vrm.scene.position.x -= c.x; vrm.scene.position.y -= c.y - modelH * 0.5; vrm.scene.position.z -= c.z;
        } catch (_) {}
        mixer = new THREE.AnimationMixer(vrm.scene);
        mixer.addEventListener('finished', (e) => {
          if (e.action === curAction && oneShotName && oneshot.has(oneShotName)) { oneShotName = null; playClip(idleName); }
        });
        setSize(); resolve();
      }, undefined, (e) => reject(e));
    });
  }
  async function loadAnim(name) {
    const file = actions[name]; if (!file) throw new Error('no action ' + name);
    if (animCache[name]) return animCache[name];
    const g = await animLoader.loadAsync(animBase + file);
    const a = g.userData.vrmAnimations && g.userData.vrmAnimations[0];
    if (!a) throw new Error('no vrmAnimation ' + file);
    animCache[name] = a; return a;
  }
  let oneShotName = null; // 当前播放的一段式动作名
  async function playClip(name) {
    if (!vrm || !mixer) return false;
    try {
      if (!clipCache[name]) {
        const cname = actions[name] || name;
        if (bakedClips[cname]) clipCache[name] = bakedClips[cname];
        else { const a = await loadAnim(name); clipCache[name] = createVRMAnimationClip(a, vrm); }
      }
      const clip = clipCache[name];
      const act = mixer.clipAction(clip); act.reset();
      if (oneshot.has(name)) { act.setLoop(THREE.LoopOnce, 1); act.clampWhenFinished = true; oneShotName = name; }
      else { act.setLoop(THREE.LoopRepeat, Infinity); oneShotName = null; }
      // 首个动作直接满权重（避免开场 0.25s 停在 T-pose）
      if (curAction && curAction !== act) { curAction.fadeOut(0.25); act.setEffectiveWeight(1).fadeIn(0.25).play(); }
      else { act.setEffectiveWeight(1).play(); }
      curAction = act;
      return true;
    } catch (e) { console.error(e); return false; }
  }
  function tick() {
    if (!running) return;
    raf = requestAnimationFrame(tick);
    const dt = Math.min(clock.getDelta(), 0.05);
    // 相机视角平滑跟随（拖动目标值 → 当前值），避免一抖一抖
    const k = 1 - Math.exp(-dt * 18);
    view.yaw += (view.yawT - view.yaw) * k;
    view.pitch += (view.pitchT - view.pitch) * k;
    updateCam();
    if (mixer) mixer.update(dt);
    if (vrm) vrm.update(dt);
    renderer.render(scene, camera);
    // 自适应分辨率：持续掉帧就降 pixelRatio（1.25 → 0.8，只降不升，防抖）
    perfAcc += dt; perfN++;
    if (perfN >= 30) {
      const avg = perfAcc / perfN;
      if (avg > 0.034 && pr > 0.8) {
        pr = Math.max(0.8, pr - 0.15);
        renderer.setPixelRatio(pr);
        setSize();
      }
      perfAcc = 0; perfN = 0;
    }
  }
  function start() { if (running) return; running = true; clock.start(); tick(); }
  function stop() { running = false; if (raf) { cancelAnimationFrame(raf); raf = null; } }
  function resize() { // 重置：视角回正 + 重新适配尺寸
    view.yawT = YAW0; view.pitchT = PITCH0;
    if (renderer) setSize();
  }
  function setYaw(deg) { view.yawT = deg * Math.PI / 180; }
  function listClips() { return Object.keys(actions); }
  return { load, start, stop, resize, setYaw, playClip, listClips };
}

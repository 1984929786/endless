/**
 * vrmview.js — VRM + VRMA 展示器（跟主 APP pet3d 同一套 three-vrm 管线）
 * 接口：createVrmView({ canvas, url, animBase, actions }) → { load(), start(), stop(), resize(), setYaw(deg), playClip(name), listClips() }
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
  let renderer, scene, camera, root, clock, vrm = null, mixer = null;
  let modelH = 1.5, running = false, raf = null, yaw = 0.15, pitch = 0;
  let drag = false, lastX = 0, lastY = 0, curAction = null;
  const animCache = {}, clipCache = {};
  const loader = new GLTFLoader(); loader.register(p => new VRMLoaderPlugin(p));
  const animLoader = new GLTFLoader(); animLoader.register(p => new VRMAnimationLoaderPlugin(p));

  function setSize() {
    const W = canvas.clientWidth || innerWidth, H = canvas.clientHeight || innerHeight;
    renderer.setSize(W, H, false); camera.aspect = W / H; camera.updateProjectionMatrix(); fit();
  }
  function fit() {
    const vFov = camera.fov * Math.PI / 180;
    const dist = (modelH / 0.9) / (2 * Math.tan(vFov / 2));
    camera.position.set(0, modelH * 0.5, dist); camera.lookAt(0, modelH * 0.5, 0);
  }
  function setup() {
    renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 1.25));
    renderer.outputColorSpace = THREE.SRGBColorSpace;
    renderer.toneMapping = THREE.ACESFilmicToneMapping; renderer.toneMappingExposure = 0.98;
    scene = new THREE.Scene();
    camera = new THREE.PerspectiveCamera(30, 1, 0.01, 200);
    scene.add(new THREE.HemisphereLight(0xfff4e4, 0x8a8f99, 1.25));
    const key = new THREE.DirectionalLight(0xfff1de, 1.9); key.position.set(1.2, 2.0, 2.4); scene.add(key);
    const fill = new THREE.DirectionalLight(0xbfd4ff, 0.75); fill.position.set(-2, 1.0, 1.5); scene.add(fill);
    const rim = new THREE.DirectionalLight(0xffe2c0, 0.9); rim.position.set(0, 1.8, -2.4); scene.add(rim);
    root = new THREE.Group(); scene.add(root); clock = new THREE.Clock();
    // 一段式动作播完 → 自动回待机
    // (mixer 在 load() 里创建，见下)
    canvas.addEventListener('pointerdown', (e) => { drag = true; lastX = e.clientX; lastY = e.clientY; try { canvas.setPointerCapture(e.pointerId); } catch (_) {} });
    canvas.addEventListener('pointermove', (e) => {
      if (!drag) return;
      yaw += (e.clientX - lastX) * 0.008;
      pitch = Math.max(-0.5, Math.min(0.5, pitch + (e.clientY - lastY) * 0.004));
      lastX = e.clientX; lastY = e.clientY;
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
      if (!clipCache[name]) { const a = await loadAnim(name); clipCache[name] = createVRMAnimationClip(a, vrm); }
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
    root.rotation.y = yaw; root.rotation.x = pitch;
    if (mixer) mixer.update(dt);
    if (vrm) vrm.update(dt);
    renderer.render(scene, camera);
  }
  function start() { if (running) return; running = true; clock.start(); tick(); }
  function stop() { running = false; if (raf) { cancelAnimationFrame(raf); raf = null; } }
  function resize() { if (renderer) setSize(); }
  function setYaw(deg) { yaw = deg * Math.PI / 180; }
  function listClips() { return Object.keys(actions); }
  return { load, start, stop, resize, setYaw, playClip, listClips };
}

/**
 * glbview.js — 极简 GLB 展示器（无骨骼、无动作，只看模型）
 * 接口：createGlbView({ canvas, url }) → { load(), start(), stop(), resize(), setYaw(deg) }
 */
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';

export function createGlbView(opt) {
  const canvas = opt.canvas;
  const url = opt.url;

  let renderer, scene, camera, root, clock;
  let modelH = 1.5;
  let running = false, raf = null;
  let yaw = 0.15, pitch = 0;
  let drag = false, lastX = 0, lastY = 0;
  let lastRender = 0;
  let mixer = null, clipMap = {}, curAction = null;
  const MIN_FRAME = 1000 / 30;

  function setSize() {
    const W = canvas.clientWidth || window.innerWidth;
    const H = canvas.clientHeight || window.innerHeight;
    renderer.setSize(W, H, false);
    camera.aspect = W / H;
    camera.updateProjectionMatrix();
    fit();
  }

  function fit() {
    const W = canvas.clientWidth || window.innerWidth;
    const H = canvas.clientHeight || window.innerHeight;
    const vFov = camera.fov * Math.PI / 180;
    const dist = (modelH / 0.9) / (2 * Math.tan(vFov / 2));
    const cy = modelH * 0.5;
    camera.position.set(0, cy, dist);
    camera.lookAt(0, cy, 0);
  }

  function setup() {
    renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: 'high-performance' });
    renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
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
      new GLTFLoader().load(url, (g) => {
        const m = g.scene;
        root.add(m);
        m.traverse((o) => { if (o.material && o.material.color) o.material.color.setRGB(1.06, 0.985, 0.88); if (o.material && o.material.map) { o.material.map.anisotropy = 8; o.material.map.needsUpdate = true; } });
        if (g.animations && g.animations.length) {
          mixer = new THREE.AnimationMixer(m);
          for (const c of g.animations) clipMap[c.name] = c;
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
        setSize();
        resolve();
      }, undefined, (e) => reject(e));
    });
  }

  function tick() {
    if (!running) return;
    raf = requestAnimationFrame(tick);
    const now = performance.now();
    if (now - lastRender < MIN_FRAME) return;
    const dt = Math.min(clock.getDelta(), 0.05);
    lastRender = now;
    if (!drag) yaw += dt * 0.35;                 // 自动慢转
    root.rotation.y = yaw;
    root.rotation.x = pitch;
    if (mixer) mixer.update(dt);
    renderer.render(scene, camera);
  }

  function start() { if (running) return; running = true; clock.start(); tick(); }
  function stop() { running = false; if (raf) { cancelAnimationFrame(raf); raf = null; } }
  function resize() { if (renderer) setSize(); }
  function setYaw(deg) { yaw = deg * Math.PI / 180; }

  function playClip(name) {
    if (!mixer) return false;
    const clip = clipMap[name];
    if (!clip) return false;
    if (curAction) curAction.stop();
    curAction = mixer.clipAction(clip);
    curAction.reset();
    curAction.setLoop(THREE.LoopRepeat, Infinity);
    curAction.play();
    return true;
  }
  function listClips() { return Object.keys(clipMap); }

  return { load, start, stop, resize, setYaw, playClip, listClips };
}

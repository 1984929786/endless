// 用 playwright + three.js 渲染 GLB 截图（CI 里跑）
// 用法: node avatar3d/preview_glb.mjs <glb相对路径> [输出目录]
import http from 'http';
import fs from 'fs';
import path from 'path';
import { chromium } from 'playwright';

const ROOT = process.cwd();
const GLB = process.argv[2] || 'out/gen.glb';
const ANIMS=(process.argv[4]||'stand').split(',');
const TIMES=(process.argv[5]||'0.8').split(',').map(Number);
const OUT = process.argv[3] || 'out';
fs.mkdirSync(OUT, { recursive: true });

const HTML = `<!doctype html><html><head><meta charset="utf-8"><style>html,body{margin:0;height:100%;background:#e9edf3;overflow:hidden}canvas{display:block}</style>
<script type="importmap">{"imports":{"three":"/app/src/main/assets/ui/lib/three.module.min.js","three/addons/loaders/GLTFLoader.js":"/app/src/main/assets/ui/lib/GLTFLoader.js"}}</script>
</head><body>
<script type="module">
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
window.__done = false; window.__err = '';
const W = window.innerWidth, H = window.innerHeight;
const renderer = new THREE.WebGLRenderer({antialias:true, preserveDrawingBuffer:true});
renderer.setPixelRatio(1); renderer.setSize(W, H);
renderer.outputColorSpace = THREE.SRGBColorSpace;
renderer.toneMapping = THREE.ACESFilmicToneMapping;
renderer.toneMappingExposure = 0.98;
document.body.appendChild(renderer.domElement);
const scene = new THREE.Scene(); scene.background = new THREE.Color(0xe9edf3);
const camera = new THREE.PerspectiveCamera(30, W/H, 0.01, 200);
scene.add(new THREE.HemisphereLight(0xfff4e4, 0x8a8f99, 1.25));
const key=new THREE.DirectionalLight(0xfff1de, 1.9); key.position.set(1.2, 2.0, 2.4); scene.add(key);
const fill=new THREE.DirectionalLight(0xbfd4ff, 0.75); fill.position.set(-2, 1.0, 1.5); scene.add(fill);
const rim=new THREE.DirectionalLight(0xffe2c0, 0.9); rim.position.set(0, 1.8, -2.4); scene.add(rim);
const root = new THREE.Group(); scene.add(root);
window.__setYaw = (deg) => { root.rotation.y = deg * Math.PI / 180; };
window.__setAuto = (on) => { root.rotation.y += on ? 0.01 : 0; };
const loader = new GLTFLoader();
const glb = new URLSearchParams(location.search).get('glb');
loader.load(glb, (g) => {
  root.add(g.scene); window.__g=g;
  g.scene.traverse((o) => { if (o.material && o.material.map) { o.material.map.minFilter = THREE.LinearFilter; o.material.map.generateMipmaps = false; o.material.map.needsUpdate = true; } if (o.material && o.material.color) o.material.color.setRGB(1.06, 0.985, 0.88); });
  const geomBB = (o) => { const box = new THREE.Box3(); o.updateMatrixWorld(true); o.traverse(x => { if (x.isMesh && x.geometry) { x.geometry.computeBoundingBox(); box.union(x.geometry.boundingBox.clone().applyMatrix4(x.matrixWorld)); } }); return box; };
  let bb = geomBB(root);
  let size = bb.getSize(new THREE.Vector3());
  // 自动摆正：最高轴在 Z 就绕 X 转 -90°（Z-up → Y-up）
  if (size.z > size.y * 1.2) {
    const qx = new THREE.Quaternion().setFromAxisAngle(new THREE.Vector3(1, 0, 0), -Math.PI / 2);
    const qy = new THREE.Quaternion().setFromAxisAngle(new THREE.Vector3(0, 1, 0), -Math.PI / 2);
    g.scene.quaternion.copy(qy.multiply(qx));  // Z-up → Y-up，正面朝 +Z
    root.updateMatrixWorld(true);
    bb = geomBB(root); size = bb.getSize(new THREE.Vector3());
  }
  const c = bb.getCenter(new THREE.Vector3());
  const Hh = size.y || 1.5;
  const dist = (Hh / 0.9) / (2 * Math.tan(camera.fov * Math.PI / 360));
  camera.near = Math.max(0.01, dist / 1000);
  camera.far = Math.max(200, dist * 10);
  camera.updateProjectionMatrix();
  camera.position.set(c.x, c.y, c.z + dist);
  camera.lookAt(c.x, c.y - Hh * 0.02, c.z);
  console.log('DBG size', size.toArray().join(','), 'center', c.toArray().join(','), 'dist', dist);
  renderer.render(scene, camera);
  window.__done = true;
}, undefined, (e) => { window.__err = String(e && e.message || e); window.__done = true; });
window.__render = () => renderer.render(scene, camera);
window.__show = (name, t) => { const gg=window.__g; const m=new THREE.AnimationMixer(gg.scene); const clip=(gg.animations||[]).find(c=>c.name===name); if(!clip) return 'noc'; const a=m.clipAction(clip); a.reset(); a.play(); m.setTime(t); renderer.render(scene, camera); return String(clip.duration||0); };
</script></body></html>`;

const MIME = { '.html':'text/html; charset=utf-8', '.js':'text/javascript; charset=utf-8', '.glb':'model/gltf-binary', '.png':'image/png', '.jpg':'image/jpeg' };
const server = http.createServer((req, res) => {
  let p = decodeURIComponent(req.url.split('?')[0]);
  if (p === '/preview.html') { res.writeHead(200, {'Content-Type': MIME['.html']}); res.end(HTML); return; }
  const f = path.join(ROOT, p);
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) { res.writeHead(404); res.end('nf'); return; }
  res.writeHead(200, {'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream'});
  fs.createReadStream(f).pipe(res);
});

await new Promise(r => server.listen(0, '127.0.0.1', r));
const port = server.address().port;

const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader'] });
const page = await browser.newPage({ viewport: { width: 900, height: 1200 } });
page.on('console', m => console.log('PAGE', m.text()));
await page.goto(`http://127.0.0.1:${port}/preview.html?glb=${encodeURIComponent('/' + GLB)}`);
await page.waitForFunction(() => window.__done === true, null, { timeout: 120000 });
const err = await page.evaluate(() => window.__err);
if (err) { console.error('LOAD ERR', err); process.exit(1); }
await page.waitForTimeout(300);
for(const a of ANIMS){ for(const t of TIMES){ const dur=await page.evaluate(([n,tt])=>window.__show(n,tt),[a,t]); await page.waitForTimeout(120); await page.screenshot({path:path.join(OUT, 'anim_'+a+'_'+t+'.png')}); console.log('shot',a,t,dur); } }
await browser.close();
server.close();
console.log('done');

// 近距离渲染「手」：T-pose 与 stand t=0 各一张，用于查“手变短”
// 用法: node avatar3d/hand_shot.mjs <glb相对路径> <outDir> [clip] [t]
import http from 'http';
import fs from 'fs';
import path from 'path';
import { chromium } from 'playwright';

const ROOT = process.cwd();
const GLB = process.argv[2];
const OUT = process.argv[3] || 'out';
const CLIP = process.argv[4] || 'stand';
const TT = process.argv[5] || '0';
fs.mkdirSync(OUT, { recursive: true });

const HTML = `<!doctype html><html><head><meta charset="utf-8"><style>html,body{margin:0;height:100%;background:#dfe4ea;overflow:hidden}#c{display:block;width:100vw;height:100vh}</style>
<script type="importmap">{"imports":{
"three":"/app/src/main/assets/ui/lib/three.module.min.js",
"three/addons/loaders/GLTFLoader.js":"/app/src/main/assets/ui/lib/GLTFLoader.js",
"three/addons/libs/meshopt_decoder.module.js":"/app/src/main/assets/ui/lib/meshopt_decoder.module.js"}}</script></head><body><canvas id="c"></canvas>
<script type="module">
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { MeshoptDecoder } from 'three/addons/libs/meshopt_decoder.module.js';
window.__done=false; window.__err='';
const renderer = new THREE.WebGLRenderer({canvas:document.getElementById('c'),antialias:true,preserveDrawingBuffer:true});
renderer.setPixelRatio(1); renderer.setSize(innerWidth,innerHeight);
renderer.outputColorSpace=THREE.SRGBColorSpace; renderer.toneMapping=THREE.ACESFilmicToneMapping;
const scene=new THREE.Scene(); scene.background=new THREE.Color(0xdfe4ea);
scene.add(new THREE.HemisphereLight(0xffffff,0x8a8f99,1.6));
const dl=new THREE.DirectionalLight(0xffffff,2.2); dl.position.set(1,2,3); scene.add(dl);
const camera=new THREE.PerspectiveCamera(20, innerWidth/innerHeight, 0.001, 50);
const loader=new GLTFLoader(); loader.setMeshoptDecoder(MeshoptDecoder);
loader.load(new URLSearchParams(location.search).get('glb'), (g)=>{
  scene.add(g.scene); window.__g=g;
  g.scene.updateMatrixWorld(true);
  let hand=null; g.scene.traverse(o=>{ if(!hand && /^Hand[._]L$/.test(o.name||'')) hand=o; });
  if(!hand){ window.__err='no Hand.L; names='+g.scene.children.length+':'+(g.scene.getObjectByName('Armature')?'hasArm':'noArm'); window.__done=true; return; }
  const p=new THREE.Vector3(); hand.getWorldPosition(p); window.__hand=p.toArray();
  // 相机从正前方略偏外侧看手
  camera.position.set(p.x-0.02, p.y+0.02, p.z+0.30);
  camera.lookAt(p.x-0.05, p.y-0.03, p.z);
  window.__render=()=>renderer.render(scene,camera);
  window.__anim=(name,t)=>{
    const clip=(g.animations||[]).find(c=>c.name===name); if(!clip) return 'noc';
    const m=new THREE.AnimationMixer(g.scene); const a=m.clipAction(clip); a.play(); m.setTime(t);
    g.scene.updateMatrixWorld(true); return String(clip.duration);
  };
  renderer.render(scene,camera);
  window.__done=true;
}, undefined, (e)=>{ window.__err=String(e&&e.message||e); window.__done=true; });
</script></body></html>`;

const MIME = { '.html':'text/html; charset=utf-8', '.js':'text/javascript; charset=utf-8', '.mjs':'text/javascript; charset=utf-8', '.glb':'model/gltf-binary', '.png':'image/png', '.jpg':'image/jpeg' };
const server = http.createServer((req, res) => {
  let p = decodeURIComponent(req.url.split('?')[0]);
  if (p === '/h.html') { res.writeHead(200, {'Content-Type': MIME['.html']}); res.end(HTML); return; }
  const f = path.join(ROOT, p);
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) { res.writeHead(404); res.end('nf'); return; }
  res.writeHead(200, {'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream'});
  fs.createReadStream(f).pipe(res);
});
await new Promise(r => server.listen(0, '127.0.0.1', r));
const port = server.address().port;
const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader'] });
const page = await browser.newPage({ viewport: { width: 700, height: 700 } });
page.on('console', m => console.log('PAGE', m.text().slice(0, 200)));
await page.goto(`http://127.0.0.1:${port}/h.html?glb=${encodeURIComponent(GLB)}`);
await page.waitForFunction(() => window.__done === true, null, { timeout: 180000 });
const err = await page.evaluate(() => window.__err);
if (err) { console.error('ERR', err); await browser.close(); server.close(); process.exit(1); }
console.log('hand at', await page.evaluate(() => window.__hand));
await page.waitForTimeout(300);
await page.screenshot({ path: path.join(OUT, 'hand_tpose.png') }); console.log('shot tpose');
const dur = await page.evaluate(([c, t]) => window.__anim(c, t), [CLIP, Number(TT)]);
console.log('anim', CLIP, dur);
await page.waitForTimeout(200);
await page.screenshot({ path: path.join(OUT, 'hand_' + CLIP + '.png') }); console.log('shot ' + CLIP);
await browser.close(); server.close();

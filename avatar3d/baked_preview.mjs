// 用主 APP 同款 three-vrm + VRMAnimation 管线测试 VRM 模型 + VRMA 动作（A-pose 重定向验证）
// 用法: node avatar3d/vrm_preview.mjs <vrm-相对路径> <输出目录> <vrma文件名1,vrma文件名2,...>
import http from 'http'; import fs from 'fs'; import path from 'path'; import { chromium } from 'playwright';
const ROOT = process.cwd();
const VRM = process.argv[2];
const OUT = process.argv[3] || 'out';
const ANIMS = (process.argv[4] || 'anim_bashful.vrma,anim_waving.vrma').split(',');
const TIMES = (process.argv[5] || '0.4,1.0').split(',').map(Number);
fs.mkdirSync(OUT, { recursive: true });
const LIB = '/app/src/main/assets/ui/lib';
const AMOD = '/app/src/main/assets/ui/model';
const HTML = `<!doctype html><html><head><meta charset="utf-8"><style>html,body{margin:0;height:100%;background:#e9edf3;overflow:hidden}canvas{display:block}</style>
<script type="importmap">{"imports":{"three":"${LIB}/three.module.min.js","three/addons/loaders/GLTFLoader.js":"${LIB}/GLTFLoader.js","three-vrm":"${LIB}/three-vrm.module.min.js","three-vrm-animation":"${LIB}/three-vrm-animation.module.min.js"}}</script>
</head><body>
<script type="module">
import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { VRMLoaderPlugin } from 'three-vrm';
import { VRMAnimationLoaderPlugin, createVRMAnimationClip } from 'three-vrm-animation';
window.__done=false; window.__err='';
const W=innerWidth,H=innerHeight;
const renderer=new THREE.WebGLRenderer({antialias:true,preserveDrawingBuffer:true});
renderer.setPixelRatio(1); renderer.setSize(W,H); renderer.outputColorSpace=THREE.SRGBColorSpace;
renderer.toneMapping=THREE.ACESFilmicToneMapping; renderer.toneMappingExposure=1.06;
document.body.appendChild(renderer.domElement);
const scene=new THREE.Scene(); scene.background=new THREE.Color(0xe9edf3);
const camera=new THREE.PerspectiveCamera(30,W/H,0.01,200);
scene.add(new THREE.HemisphereLight(0xfff7f0,0x8a8f99,1.45));
const key=new THREE.DirectionalLight(0xfff8f0,2.0); key.position.set(0.9,1.6,2.8); scene.add(key);
const fill=new THREE.DirectionalLight(0xc9d8ff,0.85); fill.position.set(-2,1.0,1.5); scene.add(fill);
const rim=new THREE.DirectionalLight(0xffe2c0,0.75); rim.position.set(0,1.8,-2.4); scene.add(rim);
const root=new THREE.Group(); scene.add(root);
const loader=new GLTFLoader(); loader.register(p=>new VRMLoaderPlugin(p));
const animLoader=new GLTFLoader(); animLoader.register(p=>new VRMAnimationLoaderPlugin(p));
let vrm=null, mixer=null, cache={}, g0=null;
async function loadAnim(f){ if(cache[f]) return cache[f]; const g=await animLoader.loadAsync('${AMOD}/'+f); const a=g.userData.vrmAnimations&&g.userData.vrmAnimations[0]; if(!a) throw new Error('no vrmAnimation '+f); cache[f]=a; return a; }
loader.load(new URLSearchParams(location.search).get('vrm'), async (g)=>{
  try{
    vrm=g.userData.vrm; root.add(vrm.scene); g0=g;
    const bb=new THREE.Box3().setFromObject(root); const sz=bb.getSize(new THREE.Vector3()); const c=bb.getCenter(new THREE.Vector3());
    const Hh=sz.y||1.5; const dist=(Hh/0.9)/(2*Math.tan(camera.fov*Math.PI/360));
    camera.position.set(c.x,c.y,c.z+dist); camera.lookAt(c.x,c.y-Hh*0.02,c.z);
    mixer=new THREE.AnimationMixer(vrm.scene);
    window.__show=async(f,t)=>{
      let clip=null;
      if(!/\.vrma$/.test(f)) { const cc=((g0&&g0.animations)||[]).find(c=>c.name===f); if(cc) clip=cc; }
      if(!clip){ const a=await loadAnim(f); clip=createVRMAnimationClip(a,vrm); }
      mixer.stopAllAction(); const act=mixer.clipAction(clip); act.reset(); act.play(); mixer.setTime(t); vrm.update(0);
      renderer.render(scene,camera); return clip.duration.toFixed(2);
    };
    renderer.render(scene,camera); window.__done=true;
  }catch(e){ window.__err=String(e&&e.stack||e); window.__done=true; }
}, undefined, (e)=>{ window.__err='LOAD '+String(e&&e.message||e); window.__done=true; });
</script></body></html>`;
const MIME={'.html':'text/html; charset=utf-8','.js':'text/javascript; charset=utf-8','.glb':'model/gltf-binary','.vrm':'model/gltf-binary','.vrma':'model/gltf-binary'};
const server=http.createServer((req,res)=>{
  let p=decodeURIComponent(req.url.split('?')[0]);
  if(p==='/preview.html'){res.writeHead(200,{'Content-Type':MIME['.html']});res.end(HTML);return;}
  const f=path.join(ROOT,p);
  if(!f.startsWith(ROOT)||!fs.existsSync(f)||fs.statSync(f).isDirectory()){res.writeHead(404);res.end('nf');return;}
  res.writeHead(200,{'Content-Type':MIME[path.extname(f).toLowerCase()]||'application/octet-stream'});
  fs.createReadStream(f).pipe(res);
});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const port=server.address().port;
const browser=await chromium.launch({args:['--use-gl=swiftshader','--enable-unsafe-swiftshader']});
const page=await browser.newPage({viewport:{width:700,height:900}});
page.on('console',m=>console.log('PAGE',m.text()));
await page.goto(`http://127.0.0.1:${port}/preview.html?vrm=${encodeURIComponent('/'+VRM)}`);
await page.waitForFunction(()=>window.__done===true,null,{timeout:180000});
const err=await page.evaluate(()=>window.__err);
if(err){console.error('LOAD ERR',err);process.exit(1);}
if (ANIMS.length === 1 && ANIMS[0] === '-') {
  await page.waitForTimeout(200);
  await page.screenshot({path:path.join(OUT,'vrm_rest.png')});
  console.log('shot rest (no animation)');
} else {
for(const a of ANIMS){
  for(const t of TIMES){
    const dur=await page.evaluate(([f,tt])=>window.__show(f,tt),[a,t]);
    await page.waitForTimeout(150);
    await page.screenshot({path:path.join(OUT,`vrm_${a.replace(/\.vrma$/,'')}_${t}.png`)});
    console.log('shot',a,t,'dur',dur);
  }
}
}
await browser.close(); server.close(); console.log('done');

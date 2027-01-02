// 用 playwright 跑真正的 glbview.js，抓「动作切换过程」的帧（查身体扭曲/穿插）
// 用法: node avatar3d/trans_test.mjs <outDir> [glbPath]
import http from 'http';
import fs from 'fs';
import path from 'path';
import { chromium } from 'playwright';

const ROOT = process.cwd();
const OUT = process.argv[2] || 'out';
const GLB = process.argv[3] || '/avatar-debug/app/src/main/assets/real/real.glb';
fs.mkdirSync(OUT, { recursive: true });

const HTML = `<!doctype html><html><head><meta charset="utf-8"><style>html,body{margin:0;height:100%;background:#e9edf3;overflow:hidden}canvas{display:block;width:100vw;height:100vh}</style>
<script type="importmap">{"imports":{
 "three":"/app/src/main/assets/ui/lib/three.module.min.js",
 "three/addons/loaders/GLTFLoader.js":"/app/src/main/assets/ui/lib/GLTFLoader.js",
 "three/addons/libs/meshopt_decoder.module.js":"/app/src/main/assets/ui/lib/meshopt_decoder.module.js"
}}</script></head><body>
<canvas id="cv"></canvas>
<script type="module">
import { createGlbView } from '/avatar-debug/app/src/main/assets/real/glbview.js';
window.__done = false; window.__err = '';
try {
  const view = createGlbView({ canvas: document.getElementById('cv'), url: new URLSearchParams(location.search).get('glb') });
  window.__view = view;
  await view.load();
  view.start();
  view.playClip('stand');
  window.__done = true;
} catch (e) { window.__err = String(e && e.stack || e); window.__done = true; }
</script></body></html>`;

const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.mjs': 'text/javascript; charset=utf-8', '.glb': 'model/gltf-binary', '.png': 'image/png', '.vrma': 'application/octet-stream' };
const server = http.createServer((req, res) => {
  let p = decodeURIComponent(req.url.split('?')[0]);
  if (p === '/t.html') { res.writeHead(200, { 'Content-Type': MIME['.html'] }); res.end(HTML); return; }
  const f = path.join(ROOT, p);
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) { res.writeHead(404); res.end('nf'); return; }
  res.writeHead(200, { 'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream' });
  fs.createReadStream(f).pipe(res);
});
await new Promise(r => server.listen(0, '127.0.0.1', r));
const port = server.address().port;

const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader'] });
const page = await browser.newPage({ viewport: { width: 640, height: 860 } });
page.on('console', m => console.log('PAGE', m.text().slice(0, 300)));
page.on('pageerror', e => console.log('PAGEERR', String(e).slice(0, 300)));
await page.goto(`http://127.0.0.1:${port}/t.html?glb=${encodeURIComponent(GLB)}`);
await page.waitForFunction(() => window.__done === true, null, { timeout: 180000 });
const err = await page.evaluate(() => window.__err);
if (err) { console.error('LOAD ERR', err); await browser.close(); server.close(); process.exit(1); }
await page.waitForTimeout(600);

async function shot(tag) { await page.screenshot({ path: path.join(OUT, tag + '.png') }); console.log('shot', tag); }
async function go(name, n) { await page.evaluate(nm => window.__view.playClip(nm), name); for (let i = 1; i <= n; i++) { await page.waitForTimeout(150); await shot(name + '_' + (i * 150)); } await shot(name + '_done'); }

await shot('00_stand');
const clips = await page.evaluate(() => window.__view.listClips());
console.log('clips', clips.join(','));
if (!clips.length) {
  for (let i = 1; i <= 6; i++) { await page.waitForTimeout(500); await shot('spin_' + i); }
  await browser.close(); server.close(); console.log('done(static)'); process.exit(0);
}
const ACTS = ['waving', 'clapping', 'turn', 'thankful', 'excited', 'cute_think', 'hand_raise', 'bashful', 'weight_shift'];
for (const a of ACTS) {
  await page.evaluate(nm => window.__view.playClip(nm), a);
  await page.waitForTimeout(250); await shot('a_' + a + '_250');
  await page.waitForTimeout(450); await shot('a_' + a + '_700');
  await page.waitForTimeout(800); await shot('a_' + a + '_1500');
}
// 连点压力：100ms 一切
for (const a of ['waving', 'clapping', 'turn', 'excited']) { await page.evaluate(nm => window.__view.playClip(nm), a); await page.waitForTimeout(100); }
await shot('spam_100');
await page.waitForTimeout(350); await shot('spam_450');
await page.waitForTimeout(700); await shot('spam_1150');
await page.waitForTimeout(2500); await shot('99_back_to_stand');

await browser.close();
server.close();
console.log('done');

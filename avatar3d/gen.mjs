// 用 VRM Avatar Maker 的编辑器（无头 Chromium）生成真人风格 VRM
// 用法：node gen.mjs <vam/web 目录> <输出目录> [face_photo.jpg]
import http from 'http';
import fs from 'fs';
import path from 'path';
import { fileURLToPath } from 'url';
import { chromium } from 'playwright';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const webRoot = process.argv[2];
const outDir = process.argv[3] || 'out';
const photoPath = process.argv[4] || null;
fs.mkdirSync(outDir, { recursive: true });

const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.mjs': 'text/javascript', '.json': 'application/json',
  '.css': 'text/css', '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.webp': 'image/webp',
  '.svg': 'image/svg+xml', '.ico': 'image/x-icon', '.gz': 'application/octet-stream', '.bin': 'application/octet-stream',
  '.wasm': 'application/wasm', '.task': 'application/octet-stream', '.tflite': 'application/octet-stream' };

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  let p = decodeURIComponent(u.pathname);
  if (req.method === 'POST' && p.startsWith('/save/')) {
    const name = path.basename(p).replace(/[^\w.-]/g, '_');
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      fs.writeFileSync(path.join(outDir, name), Buffer.concat(chunks));
      res.writeHead(200, { 'Content-Type': 'text/plain' });
      res.end('ok');
    });
    return;
  }
  let f = path.join(webRoot, p);
  if (p.endsWith('/')) f = path.join(f, 'index.html');
  if (!f.startsWith(path.resolve(webRoot))) { res.writeHead(403); res.end(); return; }
  fs.readFile(f, (err, buf) => {
    if (err) { res.writeHead(404); res.end('not found'); return; }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream' });
    res.end(buf);
  });
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const port = server.address().port;
console.log('server on', port);

const browser = await chromium.launch({ args: ['--no-sandbox', '--enable-unsafe-swiftshader', '--use-angle=swiftshader', '--ignore-gpu-blocklist'] });
const page = await browser.newPage({ viewport: { width: 1000, height: 1400 }, deviceScaleFactor: 1 });
page.on('console', (m) => { const t = m.text(); if (!/THREE/.test(t)) console.log('[page]', t.slice(0, 300)); });
page.on('pageerror', (e) => console.log('[pageerror]', String(e).slice(0, 300)));

try {
  await page.goto(`http://127.0.0.1:${port}/editor/`, { waitUntil: 'load', timeout: 120000 });
  await page.waitForFunction(() => window.avatarEditor && typeof window.avatarEditor.exportVRM === 'function', null, { timeout: 180000 });
  console.log('editor ready');

  const recipe = JSON.parse(fs.readFileSync(path.join(__dirname, 'recipe.json'), 'utf8'));
  await page.evaluate(async (r) => { await window.avatarEditor.applyRecipe(r); }, recipe);
  console.log('recipe applied');

  if (photoPath) {
    try {
      await page.evaluate(() => document.getElementById('photo').click());
      await page.setInputFiles('#photo-file', photoPath);
      await page.waitForFunction(() => /Done \(this is a beta\)/.test(document.body.innerText), null, { timeout: 180000 });
      const msg = await page.evaluate(() => document.body.innerText.match(/Done \(this is a beta\)[^\n]*/)?.[0] || '');
      console.log('photo-fit:', msg);
      const r2 = await page.evaluate(() => window.avatarEditor.recipe);
      fs.writeFileSync(path.join(outDir, 'recipe_after_photo.json'), JSON.stringify(r2, null, 1));
      await page.evaluate(async () => {
        const r = window.avatarEditor.recipe;
        r.skin.tone = 0.12;                       // 照片测得偏黄，改回白暂
        r.hair.color = '#0d0b0a';                 // 近黑
        r.eyes = 'brown';
        r.makeup = { eyeshadow: { amount: 0.18, color: '#8a6a72' }, lips: { amount: 0.5, color: '#b03048' }, nails: { amount: 0, color: '#b0283a' } };
        await window.avatarEditor.applyRecipe(r);
      });
      const r3 = await page.evaluate(() => window.avatarEditor.recipe);
      fs.writeFileSync(path.join(outDir, 'recipe_final.json'), JSON.stringify(r3, null, 1));
      await page.evaluate(() => document.getElementById('photo-done').click());
    } catch (e) {
      console.log('photo-fit failed:', String(e).slice(0, 300));
    }
  }

  const result = await page.evaluate(async () => {
    try {
      const buf = await window.avatarEditor.exportVRM();
      const r = await fetch('/save/avatar-real.vrm', { method: 'POST', body: new Uint8Array(buf) });
      return { ok: r.ok, bytes: buf.byteLength };
    } catch (e) { return { err: String(e && e.stack || e).slice(0, 500) }; }
  });
  console.log('export:', JSON.stringify(result));
  if (!result.ok) throw new Error('export failed');

  // 用编辑器自带的预览（three-vrm 渲染导出的 VRM）截一张
  try {
    await page.evaluate(() => document.getElementById('preview').click());
    await page.waitForFunction(() => document.getElementById('preview').classList.contains('active'), null, { timeout: 240000 });
    await page.waitForTimeout(800);
    await page.evaluate(() => document.querySelector('#poses button[data-pose="standing"]').click());
    await page.waitForTimeout(800);
    await page.waitForFunction(() => document.getElementById('preview').classList.contains('active') && document.getElementById('preview').textContent.trim() !== 'Building…', null, { timeout: 240000 });
    await page.waitForTimeout(2500);
    await page.evaluate(() => document.querySelector('#camera button[data-cam="body"]').click());
    await page.waitForTimeout(1500);
    const view = await page.locator('#view').boundingBox();
    await page.screenshot({ path: path.join(outDir, 'preview_page.png'), clip: view || undefined });
    // 脸部特写
    try {
      await page.evaluate(() => document.querySelector('#camera button[data-cam="face"]').click());
      await page.waitForTimeout(1500);
      await page.screenshot({ path: path.join(outDir, 'preview_face.png'), clip: view || undefined });
    } catch (e2) { console.log('face shot failed:', String(e2).slice(0, 200)); }
    console.log('screenshot saved');
  } catch (e) { console.log('preview screenshot failed:', String(e).slice(0, 300)); }
} finally {
  await browser.close();
  server.close();
}

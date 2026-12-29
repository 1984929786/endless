// 验证：CSP `default-src 'self'` 是否会拦 <video src=blob:>（返回 MEDIA_ERR 4）
// 用法: node avatar3d/csp_media_test.mjs
import http from 'http';
import { chromium } from 'playwright';

const PAGE = `<!doctype html><meta charset="utf-8"><body><script>
(async () => {
  const cv = document.createElement('canvas'); cv.width = 160; cv.height = 120;
  const g = cv.getContext('2d'); g.fillStyle = '#f00'; g.fillRect(0, 0, 160, 120);
  const stream = cv.captureStream(10);
  const rec = new MediaRecorder(stream, { mimeType: 'video/webm' });
  const chunks = [];
  rec.ondataavailable = e => chunks.push(e.data);
  rec.start();
  await new Promise(r => setTimeout(r, 400));
  await new Promise(r => rec.stop());
  const blob = new Blob(chunks, { type: 'video/webm' });
  const url = URL.createObjectURL(blob);
  const v = document.createElement('video'); v.muted = true; v.preload = 'auto';
  window.__res = await new Promise((resolve) => {
    let done = false;
    const fin = (s) => { if (done) return; done = true; resolve(s + ' err=' + (v.error ? v.error.code : '-')); };
    v.addEventListener('loadeddata', () => fin('loaded'), { once: true });
    v.addEventListener('error', () => fin('error'), { once: true });
    document.body.appendChild(v);
    v.src = url;
    v.load();
    setTimeout(() => fin('timeout'), 5000);
  });
})();
</script></body>`;

for (const mode of ['csp', 'nocsp']) {
  const server = http.createServer((req, res) => {
    if (req.url === '/page') {
      res.setHeader('Content-Type', 'text/html; charset=utf-8');
      if (mode === 'csp') res.setHeader('Content-Security-Policy', "default-src 'self'; base-uri 'none'; object-src 'none'; frame-ancestors 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; connect-src 'self' ws: wss:");
      res.end(PAGE);
      return;
    }
    res.statusCode = 404; res.end();
  });
  await new Promise(r => server.listen(0, '127.0.0.1', r));
  const port = server.address().port;
  const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader'] });
  const page = await browser.newPage();
  const msgs = [];
  page.on('console', m => msgs.push(m.text()));
  await page.goto(`http://127.0.0.1:${port}/page`);
  await page.waitForFunction(() => window.__res !== undefined, null, { timeout: 20000 }).catch(() => {});
  const res = await page.evaluate(() => window.__res);
  console.log(mode, '=>', res, '|', msgs.filter(x => /csp|content security|blob/i.test(x)).join(' || ').slice(0, 300));
  await browser.close();
  server.close();
}

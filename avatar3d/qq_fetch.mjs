// 用 playwright 打开 QQ 闪传页面并下载文件
import { chromium } from 'playwright';
import fs from 'fs';

const url = process.argv[2];
const out = process.argv[3] || 'out/model.fbx';
const outDir = out.replace(/[^/]+$/, '') || '.';
fs.mkdirSync(outDir, { recursive: true });
const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 420, height: 900 }, acceptDownloads: true, userAgent: 'Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36' });
const page = await ctx.newPage();
ctx.on('page', p => console.log('NEWPAGE', p.url()));
page.on('console', m => console.log('PAGE', m.text().slice(0, 200)));
await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 60000 }).catch(e => console.log('goto err', e.message));
await page.waitForTimeout(6000);
await page.screenshot({ path: outDir + 'page.png' }).catch(() => {});
const info = await page.evaluate(() => {
  const out = [];
  for (const el of document.querySelectorAll('*')) {
    const t = (el.innerText || '').trim();
    if (t && t.length < 12 && /下载|保存|安装/.test(t)) {
      const r = el.getBoundingClientRect();
      const st = getComputedStyle(el);
      if (r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none') {
        out.push({ tag: el.tagName, cls: el.className && el.className.toString().slice(0, 60), t, x: Math.round(r.x + r.width / 2), y: Math.round(r.y + r.height / 2) });
      }
    }
  }
  return out;
});
console.log('CANDIDATES', JSON.stringify(info));
let got = null;
const tryClick = async (x, y) => {
  const p = page.waitForEvent('download', { timeout: 25000 }).catch(() => null);
  await page.mouse.click(x, y);
  return await p;
};
for (const c of info) {
  console.log('try', c.t, c.cls, c.x, c.y);
  got = await tryClick(c.x, c.y);
  if (got) break;
  await page.waitForTimeout(800);
  // maybe a dialog opened? take screenshot
  await page.screenshot({ path: outDir + 'page_after.png' }).catch(() => {});
}
if (got) {
  const p = await got.path();
  fs.copyFileSync(p, out);
  console.log('DOWNLOAD', got.suggestedFilename(), out, fs.statSync(out).size);
} else {
  console.log('NO DOWNLOAD');
  await page.screenshot({ path: outDir + 'page2.png' }).catch(() => {});
  const html = await page.content();
  console.log('HTML_LEN', html.length, 'URL', page.url());
}
await browser.close();

// 用 playwright 打开 QQ 闪传页面并下载文件
import { chromium } from 'playwright';
import fs from 'fs';

const url = process.argv[2];
const out = process.argv[3] || 'out/model.fbx';
const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 420, height: 900 }, acceptDownloads: true, userAgent: 'Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36' });
const page = await ctx.newPage();
page.on('console', m => console.log('PAGE', m.text().slice(0, 200)));
await page.goto(url, { waitUntil: 'networkidle', timeout: 60000 }).catch(e => console.log('goto err', e.message));
await page.waitForTimeout(3000);
await page.screenshot({ path: 'out/page.png' }).catch(() => {});
const dlPromise = page.waitForEvent('download', { timeout: 90000 }).catch(e => null);
// try several selectors / texts
const cands = [
  '.download-entry',
  '.download-bar-btn',
  '.file-item-dl-btn',
  'text=下载',
  'text=下载文件',
  'button:has-text("下载")',
];
for (const sel of cands) {
  const loc = page.locator(sel).first();
  if (await loc.count() > 0) {
    console.log('click', sel);
    await loc.click({ timeout: 5000 }).catch(e => console.log('click err', e.message));
    await page.waitForTimeout(1500);
    break;
  }
}
const dl = await dlPromise;
if (dl) {
  const p = await dl.path();
  fs.copyFileSync(p, out);
  console.log('DOWNLOAD', dl.suggestedFilename(), out, fs.statSync(out).size);
} else {
  console.log('NO DOWNLOAD; html len', (await page.content()).length);
  await page.screenshot({ path: 'out/page2.png' }).catch(() => {});
}
await browser.close();

// 用 playwright 打开 QQ 闪传页面并下载文件：点「下载全部」→ 弹层里点「下载」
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
await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 60000 }).catch(e => console.log('goto err', e.message));
await page.waitForTimeout(6000);
await page.screenshot({ path: outDir + 'page.png' }).catch(() => {});

async function clickText(text) {
  const handle = await page.evaluateHandle((t) => {
    const els = [...document.querySelectorAll('button,div,span,a')].filter(e => (e.innerText || '').trim() === t);
    for (const e of els) {
      const r = e.getBoundingClientRect(); const st = getComputedStyle(e);
      if (r.width > 0 && r.height > 0 && st.visibility !== 'hidden' && st.display !== 'none') return e;
    }
    return null;
  }, text);
  const el = handle.asElement();
  if (!el) { console.log('no element for', text); return false; }
  const box = await el.boundingBox();
  if (!box) return false;
  await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
  console.log('clicked', text, Math.round(box.x + box.width / 2), Math.round(box.y + box.height / 2));
  return true;
}

const dlPromise = page.waitForEvent('download', { timeout: 120000 }).catch(() => null);
await clickText('下载全部');
await page.waitForTimeout(2500);
await page.screenshot({ path: outDir + 'page_after.png' }).catch(() => {});
await clickText('下载');
const dl = await dlPromise;
if (dl) {
  const p = await dl.path();
  fs.copyFileSync(p, out);
  console.log('DOWNLOAD', dl.suggestedFilename(), out, fs.statSync(out).size);
} else {
  console.log('NO DOWNLOAD');
  await page.screenshot({ path: outDir + 'page2.png' }).catch(() => {});
  console.log('URL', page.url());
}
await browser.close();

// 把蕾丝裙贴图（红底白花）改成白底白花：亮度→奶白渐变，保留蕾丝花纹
// 用法：node whiten_tex.mjs <textures/xxx.jpg>
import fs from 'fs';
import path from 'path';
import sharp from 'sharp';

const file = process.argv[2];
if (!file) { console.error('usage: whiten_tex.mjs <texture.jpg>'); process.exit(1); }

async function whiten(inFile, outFile, size) {
  const img = sharp(inFile);
  if (size) img.resize(size, size, { fit: 'inside' });
  const { data, info } = await img.removeAlpha().raw().toBuffer({ resolveWithObject: true });
  const W = info.width, H = info.height;
  const out = Buffer.alloc(W * H * 3);
  // 暗部（原红底 luma≈0.5）→ 奶茶色；亮部（原白花 luma≈0.93）→ 亮白
  const dark = [217, 201, 184], light = [252, 249, 243];
  for (let i = 0; i < W * H; i++) {
    const r = data[i * 3] / 255, g = data[i * 3 + 1] / 255, b = data[i * 3 + 2] / 255;
    const l = 0.3 * r + 0.59 * g + 0.11 * b;
    let t = (l - 0.42) / (0.90 - 0.42);
    t = Math.max(0, Math.min(1, t));
    out[i * 3] = Math.round(dark[0] + (light[0] - dark[0]) * t);
    out[i * 3 + 1] = Math.round(dark[1] + (light[1] - dark[1]) * t);
    out[i * 3 + 2] = Math.round(dark[2] + (light[2] - dark[2]) * t);
  }
  await sharp(out, { raw: { width: W, height: H, channels: 3 } }).jpeg({ quality: 92 }).toFile(outFile);
  console.log('whitened', path.basename(outFile), W + 'x' + H);
}

const texDir = path.dirname(file);
const base = path.basename(file);
await whiten(file, file + '.tmp.jpg', 0);
fs.renameSync(file + '.tmp.jpg', file);

// 同步改 view（编辑器页面预览用的小图）
const viewDir = path.join(texDir, 'view');
const viewName = base.replace(/\.jpe?g$/i, '.webp');
const viewFile = path.join(viewDir, viewName);
if (fs.existsSync(viewFile)) {
  await whiten(viewFile, viewFile + '.tmp.png', 1024);
  fs.renameSync(viewFile + '.tmp.png', viewFile);
}

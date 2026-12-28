// 修复贴图「岛边界串色」：
//   原图集 UV 岛之间 40% 填充区是生成模型乱糊的邻居色（皮肤旁就是头发色）；
//   掠射角/高 mip 时双线性采样跨过岛边界 → 手臂轮廓出现深色毛边。
//   做法：按 UV 三角形栅格化算出「真正被采样」的像素，其余像素全部按最近覆盖像素颜色 BFS 填满。
//   UV 与覆盖区像素一个不动 → 像素级无损。
// 用法: node tex_fix.js <in.glb> <out.glb> [--scale 1] [--preview out.png]
const fs = require('fs');
const sharp = require('sharp');

const args = process.argv.slice(2);
const IN = args[0], OUT = args[1];
function opt(name, def) { const i = args.indexOf('--' + name); return i >= 0 ? args[i + 1] : def; }
const SCALE = parseFloat(opt('scale', '1')); // 调试用：缩小贴图测试
const PREVIEW = opt('preview', '');

const CT = { 5120: Int8Array, 5121: Uint8Array, 5122: Int16Array, 5123: Uint16Array, 5125: Uint32Array, 5126: Float32Array };
const NC = { SCALAR: 1, VEC2: 2, VEC3: 3, VEC4: 4, MAT4: 16 };

function readGLB(file) {
  const b = fs.readFileSync(file);
  if (b.readUInt32LE(0) !== 0x46546c67) throw new Error('not glb');
  const jl = b.readUInt32LE(12);
  const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
  let off = 20 + jl, bin = null;
  while (off < b.length) {
    const len = b.readUInt32LE(off), type = b.readUInt32LE(off + 4);
    if (type === 0x004e4942) { bin = b.slice(off + 8, off + 8 + len); break; }
    off += 8 + len;
  }
  return { b, j, bin };
}
function acc(j, bin, i) {
  const a = j.accessors[i], bv = j.bufferViews[a.bufferView];
  const T = CT[a.componentType], n = NC[a.type];
  const off = (bv.byteOffset || 0) + (a.byteOffset || 0);
  const stride = bv.byteStride || 0, elem = T.BYTES_PER_ELEMENT;
  const out = [];
  for (let k = 0; k < a.count; k++) {
    const base = off + k * (stride || elem * n);
    const row = new Array(n);
    for (let c = 0; c < n; c++) {
      const p = base + c * elem;
      let v;
      if (T === Uint8Array) v = bin.readUInt8(p);
      else if (T === Uint16Array) v = bin.readUInt16LE(p);
      else if (T === Uint32Array) v = bin.readUInt32LE(p);
      else if (T === Int16Array) v = bin.readInt16LE(p);
      else if (T === Int8Array) v = bin.readInt8(p);
      else v = bin.readFloatLE(p);
      row[c] = v;
    }
    out.push(row);
  }
  return out;
}
function rebuildGLB(j, bin, replacements) {
  const bvs = j.bufferViews, parts = [];
  let off = 0;
  for (let i = 0; i < bvs.length; i++) {
    const bv = bvs[i];
    const rep = replacements.find(r => r.index === i);
    const data = rep ? rep.data : bin.slice(bv.byteOffset || 0, (bv.byteOffset || 0) + bv.byteLength);
    const padLen = (4 - (data.length % 4)) % 4;
    bv.byteOffset = off; bv.byteLength = data.length;
    parts.push(data); if (padLen) parts.push(Buffer.alloc(padLen, 0));
    off += data.length + padLen;
  }
  const newBin = Buffer.concat(parts);
  j.buffers = [{ byteLength: newBin.length }];
  let js = Buffer.from(JSON.stringify(j), 'utf8');
  if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
  const header = Buffer.alloc(20);
  header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
  header.writeUInt32LE(20 + js.length + 8 + newBin.length, 8);
  header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
  const bh = Buffer.alloc(8); bh.writeUInt32LE(newBin.length, 0); bh.write('BIN\0', 4, 'ascii');
  return Buffer.concat([header, js, bh, newBin]);
}

function coverage(uv, idx, W, H) {
  const used = new Uint8Array(W * H);
  let cov = 0, skipped = 0;
  for (let t = 0; t < idx.length; t += 3) {
    const A = uv[idx[t]], B = uv[idx[t + 1]], C = uv[idx[t + 2]];
    const ax = A[0] * W, ay = A[1] * H, bx = B[0] * W, by = B[1] * H, cx = C[0] * W, cy = C[1] * H;
    const den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy);
    if (Math.abs(den) < 1e-9) { skipped++; continue; }
    const x0 = Math.max(0, Math.floor(Math.min(ax, bx, cx))), x1 = Math.min(W - 1, Math.ceil(Math.max(ax, bx, cx)));
    const y0 = Math.max(0, Math.floor(Math.min(ay, by, cy))), y1 = Math.min(H - 1, Math.ceil(Math.max(ay, by, cy)));
    for (let py = y0; py <= y1; py++) {
      const y = py + 0.5;
      for (let px = x0; px <= x1; px++) {
        const o = py * W + px;
        if (used[o]) continue;
        const x = px + 0.5;
        const w0 = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) / den;
        const w1 = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) / den;
        const w2 = 1 - w0 - w1;
        if (w0 < -1e-3 || w1 < -1e-3 || w2 < -1e-3) continue;
        used[o] = 1; cov++;
      }
    }
  }
  return { used, cov, skipped };
}

function bfsFill(rgb, used, W, H, ch) {
  const N = W * H;
  const q = new Int32Array(N);
  let head = 0, tail = 0;
  for (let i = 0; i < N; i++) if (used[i]) q[tail++] = i;
  let filled = 0;
  while (head < tail) {
    const o = q[head++], x = o % W, y = (o - x) / W;
    const r = rgb[o * ch], g = rgb[o * ch + 1], b = rgb[o * ch + 2];
    if (x > 0 && !used[o - 1]) { const n = o - 1; used[n] = 1; rgb[n * ch] = r; rgb[n * ch + 1] = g; rgb[n * ch + 2] = b; q[tail++] = n; filled++; }
    if (x < W - 1 && !used[o + 1]) { const n = o + 1; used[n] = 1; rgb[n * ch] = r; rgb[n * ch + 1] = g; rgb[n * ch + 2] = b; q[tail++] = n; filled++; }
    if (y > 0 && !used[o - W]) { const n = o - W; used[n] = 1; rgb[n * ch] = r; rgb[n * ch + 1] = g; rgb[n * ch + 2] = b; q[tail++] = n; filled++; }
    if (y < H - 1 && !used[o + W]) { const n = o + W; used[n] = 1; rgb[n * ch] = r; rgb[n * ch + 1] = g; rgb[n * ch + 2] = b; q[tail++] = n; filled++; }
  }
  return { filled, left: N - tail };
}

(async () => {
  const t0 = Date.now();
  const R = readGLB(IN), j = R.j, bin = R.bin;
  const prim = j.meshes[0].primitives[0], at = prim.attributes;
  const pos = acc(j, bin, at.POSITION);
  const uv = acc(j, bin, at.TEXCOORD_0);
  const idx = acc(j, bin, prim.indices).map(x => x[0]);
  console.log('verts', pos.length, 'tris', idx.length / 3);
  const mat = j.materials[0];
  const texOf = (info) => info ? j.textures[info.index].source : -1;
  const baseImg = texOf(mat.pbrMetallicRoughness && mat.pbrMetallicRoughness.baseColorTexture);
  const nrmImg = texOf(mat.normalTexture);
  function imgData(ii) { const bv = j.bufferViews[j.images[ii].bufferView]; return bin.slice(bv.byteOffset || 0, (bv.byteOffset || 0) + bv.byteLength); }

  const jobs = [];
  if (baseImg >= 0) jobs.push({ ii: baseImg, name: 'base' });
  if (nrmImg >= 0) jobs.push({ ii: nrmImg, name: 'normal' });
  const replacements = [];
  for (const job of jobs) {
    const raw = imgData(job.ii);
    let pre = sharp(raw).removeAlpha();
    if (SCALE && SCALE !== 1) {
      const meta0 = await sharp(raw).metadata();
      pre = pre.resize(Math.round(meta0.width * SCALE), Math.round(meta0.height * SCALE), { kernel: 'lanczos3' });
    }
    const { data, info } = await pre.raw().toBuffer({ resolveWithObject: true });
    const W = info.width, H = info.height, ch = info.channels;
    console.log(job.name, W + 'x' + H, 'ch', ch);
    const { used, cov, skipped } = coverage(uv, idx, W, H);
    console.log('  covered', cov, (100 * cov / (W * H)).toFixed(1) + '%', 'skipTris', skipped);
    const f = bfsFill(data, used, W, H, ch);
    console.log('  filled', f.filled, 'left', f.left);
    let enc;
    if (job.name === 'base') {
      enc = await sharp(data, { raw: { width: W, height: H, channels: ch } }).jpeg({ quality: 93, chromaSubsampling: '4:4:4' }).toBuffer();
      if (PREVIEW) await sharp(data, { raw: { width: W, height: H, channels: ch } }).resize({ width: 1024 }).png().toFile(PREVIEW);
    } else {
      enc = await sharp(data, { raw: { width: W, height: H, channels: ch } }).png({ compressionLevel: 6 }).toBuffer();
    }
    console.log('  encoded', enc.length);
    if (!(SCALE && SCALE !== 1)) replacements.push({ index: j.images[job.ii].bufferView, data: enc });
  }
  if (!(SCALE && SCALE !== 1)) {
    const buf = rebuildGLB(j, bin, replacements);
    fs.writeFileSync(OUT, buf);
    console.log('wrote', OUT, buf.length, 'in', ((Date.now() - t0) / 1000).toFixed(1) + 's');
  } else {
    console.log('scale mode: skip glb write');
  }
})().catch(e => { console.error('ERR', e && e.stack || e); process.exit(1); });

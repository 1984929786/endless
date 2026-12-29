// 把 GLB 的 baseColor 贴图缩小到指定边长（默认 4096）并重编码 JPEG。
// 原因：新 FBX 自带 8192×8192 JPEG（43MB）→ WebView 里纹理可能超限/爆内存
// 用法: node tex_resize.js in.glb out.glb [size=4096] [quality=88]
const fs = require('fs');
const sharp = require('sharp');

(async () => {
  const [, , inp, outp, sizeArg, qArg] = process.argv;
  const SIZE = parseInt(sizeArg || '4096', 10);
  const Q = parseInt(qArg || '88', 10);
  const b = fs.readFileSync(inp);
  const jl = b.readUInt32LE(12);
  const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
  const binOff = 20 + jl + 8;
  const bin = b.slice(binOff);
  const pad4 = n => (4 - (n % 4)) % 4;
  // 找到 baseColor 贴图对应的 image
  const mat = j.materials[0];
  const tIdx = mat.pbrMetallicRoughness.baseColorTexture.index;
  const sIdx = j.textures[tIdx].source;
  const bvIdx = j.images[sIdx].bufferView;
  const bv = j.bufferViews[bvIdx];
  const img = bin.slice(bv.byteOffset || 0, (bv.byteOffset || 0) + bv.byteLength);
  const meta = await sharp(img).metadata();
  console.log('old tex', meta.width, meta.height, meta.format, img.length);
  const outImg = await sharp(img).resize(SIZE, SIZE, { fit: 'inside' }).jpeg({ quality: Q, chromaSubsampling: '4:4:4' }).toBuffer();
  const meta2 = await sharp(outImg).metadata();
  console.log('new tex', meta2.width, meta2.height, 'bytes', outImg.length);
  const parts = []; let off = 0;
  j.bufferViews.forEach((v, i) => {
    if (i === bvIdx) return;
    const chunk = bin.slice(v.byteOffset || 0, (v.byteOffset || 0) + v.byteLength);
    const p = pad4(off); if (p) { parts.push(Buffer.alloc(p)); off += p; }
    v.byteOffset = off; parts.push(chunk); off += chunk.length;
  });
  let p = pad4(off); if (p) { parts.push(Buffer.alloc(p)); off += p; }
  const newOff = off; parts.push(outImg); off += outImg.length;
  const newBin = Buffer.concat(parts);
  j.bufferViews[bvIdx] = { buffer: 0, byteOffset: newOff, byteLength: outImg.length };
  j.buffers[0].byteLength = newBin.length;
  j.images[sIdx].mimeType = 'image/jpeg';
  let js = Buffer.from(JSON.stringify(j), 'utf8');
  if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(pad4(js.length), 0x20)]);
  const header = Buffer.alloc(20);
  header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
  header.writeUInt32LE(20 + js.length + 8 + newBin.length, 8);
  header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
  const bh = Buffer.alloc(8); bh.writeUInt32LE(newBin.length, 0); bh.write('BIN\0', 4, 'ascii');
  fs.writeFileSync(outp, Buffer.concat([header, js, bh, newBin]));
  console.log('wrote', outp, fs.statSync(outp).size);
})();

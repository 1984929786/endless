// 修复 assimp 导出的 GLB 里 images[].mimeType 为空的问题
import fs from 'fs';

const inp = process.argv[2];
const outp = process.argv[3];
const b = fs.readFileSync(inp);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
const binOff = 20 + jl + 8;
for (const im of j.images || []) {
  if (im.mimeType) continue;
  const bv = j.bufferViews[im.bufferView];
  const off = binOff + (bv.byteOffset || 0);
  const magic = b.slice(off, off + 2).toString('hex');
  im.mimeType = magic === 'ffd8' ? 'image/jpeg' : (magic === '8950' ? 'image/png' : 'application/octet-stream');
  console.log('image mime ->', im.mimeType);
}
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc((4 - js.length % 4), 0x20)]);
const bin = b.slice(20 + jl + 8);
const header = Buffer.alloc(20);
header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
header.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(outp, Buffer.concat([header, js, bh, bin]));
console.log('wrote', outp, fs.statSync(outp).size);

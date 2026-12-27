// 简单安全版：只删 material.normalTexture 引用（不动 bin；GLTFLoader 不会加载未引用的贴图）
import fs from 'fs';
const inp = process.argv[2];
const b = fs.readFileSync(inp);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
let n = 0;
for (const m of j.materials || []) {
  if (m.normalTexture) { delete m.normalTexture; n++; }
}
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc((4 - js.length % 4), 0x20)]);
const bin = b.slice(20 + jl + 8);
const header = Buffer.alloc(20);
header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
header.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(inp, Buffer.concat([header, js, bh, bin]));
console.log('stripped normal refs:', n);

// 补上缺失的 samplers（textures 引用 sampler 索引但 JSON 没有 samplers → gltf-transform 读崩）
// 用法: node fix_samplers.js in.glb out.glb
const fs = require('fs');
const [,, IN, OUT] = process.argv;
const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString());
const boff = 20 + jl, blen = b.readUInt32LE(boff);
const bin = b.slice(boff + 8, boff + 8 + blen);
const tex = j.textures || [];
const need = Math.max(0, ...tex.map(t => (t.sampler === undefined ? -1 : t.sampler) + 1));
if (need > 0 && (!j.samplers || j.samplers.length < need)) {
  j.samplers = Array.from({ length: need }, () => ({ magFilter: 9729, minFilter: 9987, wrapS: 10497, wrapT: 10497 }));
  console.log('patched samplers x', need);
} else console.log('samplers ok');
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const head = Buffer.alloc(20);
head.write('glTF', 0, 'ascii'); head.writeUInt32LE(2, 4);
head.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
head.writeUInt32LE(js.length, 12); head.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([head, js, bh, bin]));
console.log('wrote', OUT, fs.statSync(OUT).size);

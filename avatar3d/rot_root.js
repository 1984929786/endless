// 把 glb 的所有根节点绕 Y 轴旋转指定角度（一次性纠正模型朝向：Tripo 输出面朝 +X，要转成面朝 +Z）
// 用法: node rot_root.js in.glb out.glb <deg>
const fs = require('fs');
const [,, IN, OUT, DEG] = process.argv;
const deg = Number(DEG || 0);
const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString());
const boff = 20 + jl, blen = b.readUInt32LE(boff);
let bin = b.slice(boff + 8, boff + 8 + blen);
const a = deg * Math.PI / 180;
const qy = [0, Math.sin(a / 2), 0, Math.cos(a / 2)];
const qmul = (p, q) => [p[3]*q[0]+p[0]*q[3]+p[1]*q[2]-p[2]*q[1], p[3]*q[1]-p[0]*q[2]+p[1]*q[3]+p[2]*q[0], p[3]*q[2]+p[0]*q[1]-p[1]*q[0]+p[2]*q[3], p[3]*q[3]-p[0]*q[0]-p[1]*q[1]-p[2]*q[2]];
const hasPar = new Array(j.nodes.length).fill(false);
j.nodes.forEach(n => (n.children || []).forEach(c => hasPar[c] = true));
const roots = j.nodes.map((n, i) => i).filter(i => !hasPar[i]);
for (const i of roots) {
  const n = j.nodes[i];
  const r = n.rotation || [0, 0, 0, 1];
  n.rotation = qmul(qy, r);
  console.log('rotated root', n.name, 'deg', deg);
}
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const head = Buffer.alloc(20);
head.write('glTF', 0, 'ascii'); head.writeUInt32LE(2, 4);
head.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
head.writeUInt32LE(js.length, 12); head.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([head, js, bh, bin]));
console.log('wrote', OUT, fs.statSync(OUT).size);

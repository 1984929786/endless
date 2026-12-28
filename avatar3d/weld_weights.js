// 修「UV 接缝裂纹」：同一位置被 UV 拆成多个顶点，Blender 的 vertex_group_smooth 在拓扑上
// 各自平滑 → 接缝两侧权重不一致（最大差 0.28）→ 一动作就撕开露背景成黑缝。
// 做法：按位置（1e-4 量化）分组，组内权重逐骨平均，写回 JOINTS_0/WEIGHTS_0（保留 ≤4 影响并归一）。
// 只改权重，顶点/UV/贴图/骨骼全不动。原地改 bin，文件大小不变。
// 用法: node weld_weights.js <in.glb> <out.glb>
const fs = require('fs');
const [, , IN, OUT] = process.argv;

const b = fs.readFileSync(IN);
if (b.readUInt32LE(0) !== 0x46546c67) throw new Error('not glb');
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
let binOff = 20 + jl;
while (binOff < b.length) {
  const len = b.readUInt32LE(binOff), type = b.readUInt32LE(binOff + 4);
  if (type === 0x004e4942) { binOff += 8; break; }
  binOff += 8 + len;
}
const bin = Buffer.from(b.slice(binOff)); // 可写副本

const CT = { 5121: 'Uint8', 5123: 'Uint16', 5125: 'Uint32', 5126: 'Float' };
function layout(i) {
  const a = j.accessors[i], bv = j.bufferViews[a.bufferView];
  const el = { 5121: 1, 5123: 2, 5125: 4, 5126: 4 }[a.componentType];
  const n = { SCALAR: 1, VEC2: 2, VEC3: 3, VEC4: 4 }[a.type];
  return { a, off: (bv.byteOffset || 0) + (a.byteOffset || 0), stride: bv.byteStride || el * n, el, n, count: a.count, ct: a.componentType };
}
const prim = j.meshes[0].primitives[0], at = prim.attributes;
const Lp = layout(at.POSITION), Lj = layout(at.JOINTS_0), Lw = layout(at.WEIGHTS_0);
if (Lj.n !== 4 || Lw.n !== 4) throw new Error('expect VEC4 joints/weights');

function rdPos(i) { const p = Lp.off + i * Lp.stride; return [bin.readFloatLE(p), bin.readFloatLE(p + 4), bin.readFloatLE(p + 8)]; }
function rdJW(i) {
  const pj = Lj.off + i * Lj.stride, pw = Lw.off + i * Lw.stride;
  const jt = [0, 0, 0, 0], w = [0, 0, 0, 0];
  for (let c = 0; c < 4; c++) {
    jt[c] = Lj.ct === 5121 ? bin.readUInt8(pj + c) : Lj.ct === 5123 ? bin.readUInt16LE(pj + c * 2) : bin.readUInt32LE(pj + c * 4);
    w[c] = bin.readFloatLE(pw + c * 4);
  }
  return { jt, w };
}
function wrJW(i, jt, w) {
  const pj = Lj.off + i * Lj.stride, pw = Lw.off + i * Lw.stride;
  for (let c = 0; c < 4; c++) {
    if (Lj.ct === 5121) bin.writeUInt8(jt[c], pj + c);
    else if (Lj.ct === 5123) bin.writeUInt16LE(jt[c], pj + c * 2);
    else bin.writeUInt32LE(jt[c], pj + c * 4);
    bin.writeFloatLE(w[c], pw + c * 4);
  }
}
const key = (p) => Math.round(p[0] * 1e4) + ',' + Math.round(p[1] * 1e4) + ',' + Math.round(p[2] * 1e4);

const n = Lp.count;
const groups = new Map();
const pos = new Array(n);
for (let i = 0; i < n; i++) {
  const p = rdPos(i); pos[i] = p;
  const k = key(p); let g = groups.get(k); if (!g) { g = []; groups.set(k, g); } g.push(i);
}
console.log('verts', n, 'pos groups', groups.size, 'dup verts', n - groups.size);

function maxDiff(a, b2) {
  // 两个 JW 之间的最大逐骨权重差
  const ma = new Map(); for (let c = 0; c < 4; c++) if (a.w[c] > 1e-5) ma.set(a.jt[c], (ma.get(a.jt[c]) || 0) + a.w[c]);
  const mb = new Map(); for (let c = 0; c < 4; c++) if (b2.w[c] > 1e-5) mb.set(b2.jt[c], (mb.get(b2.jt[c]) || 0) + b2.w[c]);
  let d = 0;
  for (const [k, v] of ma) d = Math.max(d, Math.abs(v - (mb.get(k) || 0)));
  for (const [k, v] of mb) d = Math.max(d, Math.abs(v - (ma.get(k) || 0)));
  return d;
}

// 统计当前接缝差异
let beforeBad = 0, beforeMax = 0;
for (const g of groups.values()) {
  if (g.length < 2) continue;
  const a = rdJW(g[0]);
  for (let k = 1; k < g.length; k++) { const d = maxDiff(a, rdJW(g[k])); if (d > 0.002) { beforeBad++; break; } beforeMax = Math.max(beforeMax, d); }
}
console.log('before: groups diff>0.002:', beforeBad, 'worst diff:', beforeMax.toFixed(3));

// 焊接
let weldedVerts = 0;
for (const g of groups.values()) {
  if (g.length < 2) continue;
  const sum = new Map();
  for (const i of g) {
    const { jt, w } = rdJW(i);
    for (let c = 0; c < 4; c++) if (w[c] > 0) sum.set(jt[c], (sum.get(jt[c]) || 0) + w[c]);
  }
  const arr = [...sum.entries()].sort((x, y) => y[1] - x[1]).slice(0, 4);
  let tot = 0; for (const [, v] of arr) tot += v;
  const jt = [0, 0, 0, 0], w = [0, 0, 0, 0];
  for (let c = 0; c < arr.length; c++) { jt[c] = arr[c][0]; w[c] = arr[c][1] / tot; }
  for (const i of g) { wrJW(i, jt, w); weldedVerts++; }
}
// 复核
let afterBad = 0, afterMax = 0;
for (const g of groups.values()) {
  if (g.length < 2) continue;
  const a = rdJW(g[0]);
  for (let k = 1; k < g.length; k++) { const d = maxDiff(a, rdJW(g[k])); if (d > 0.002) afterBad++; afterMax = Math.max(afterMax, d); }
}
console.log('welded verts', weldedVerts, 'after: groups diff>0.002:', afterBad, 'worst diff:', afterMax.toFixed(4));

const out = Buffer.concat([b.slice(0, binOff), bin]);
fs.writeFileSync(OUT, out);
console.log('wrote', OUT, out.length);

// 纯 node 版权重转移：减面绑骨模型 → 全分辨率模型（替代 Blender apply_rig 的 DataTransfer）
// 用法: node transfer_weights.js full.glb rig.glb out.glb [rotYdeg]
//   full.glb: 全分辨率模型（无骨骼、可带贴图）
//   rig.glb : UniRig 输出的减面绑骨模型（bone_N 命名）
//   rotYdeg : 输出时把 Armature 根节点绕 Y 旋转多少度（Tripo 面朝 +X → -90）
const fs = require('fs');

const [,, FULL, RIG, OUT, ROT] = process.argv;
const rotDeg = Number(ROT || 0);

const RENAME52 = {
  bone_0: 'Hips', bone_1: 'Spine', bone_2: 'Chest', bone_3: 'UpperChest', bone_4: 'Neck', bone_5: 'Head',
  bone_6: 'Shoulder.L', bone_7: 'UpperArm.L', bone_8: 'LowerArm.L', bone_9: 'Hand.L',
  bone_25: 'Shoulder.R', bone_26: 'UpperArm.R', bone_27: 'LowerArm.R', bone_28: 'Hand.R',
  bone_44: 'UpperLeg.L', bone_45: 'LowerLeg.L', bone_46: 'Foot.L', bone_47: 'Toe.L',
  bone_48: 'UpperLeg.R', bone_49: 'LowerLeg.R', bone_50: 'Foot.R', bone_51: 'Toe.R',
};
const qmul = (a, b) => [a[3]*b[0]+a[0]*b[3]+a[1]*b[2]-a[2]*b[1], a[3]*b[1]-a[0]*b[2]+a[1]*b[3]+a[2]*b[0], a[3]*b[2]+a[0]*b[1]-a[1]*b[0]+a[2]*b[3], a[3]*b[3]-a[0]*b[0]-a[1]*b[1]-a[2]*b[2]];

function parse(p) {
  const b = fs.readFileSync(p);
  const jl = b.readUInt32LE(12);
  const j = JSON.parse(b.slice(20, 20 + jl).toString());
  const boff = 20 + jl, blen = b.readUInt32LE(boff);
  return { j, bin: b.slice(boff + 8, boff + 8 + blen) };
}
function accInfo(g, ai) {
  const a = g.j.accessors[ai], bv = g.j.bufferViews[a.bufferView || 0];
  const ncomp = { SCALAR: 1, VEC2: 2, VEC3: 3, VEC4: 4, MAT4: 16 }[a.type];
  const csz = { 5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4 }[a.componentType];
  const base = (bv.byteOffset || 0) + (a.byteOffset || 0);
  const stride = bv.byteStride || csz * ncomp;
  return { a, bv, ncomp, csz, base, stride };
}
function getVals(g, ai, i, k) {
  const { a, csz, base, stride } = accInfo(g, ai);
  const o = base + i * stride + k * csz;
  switch (a.componentType) {
    case 5126: return g.bin.readFloatLE(o);
    case 5123: return g.bin.readUInt16LE(o) / (a.normalized ? 65535 : 1);
    case 5122: { const v = g.bin.readInt16LE(o); return a.normalized ? Math.max(v / 32767, -1) : v; }
    case 5121: return g.bin.readUInt8(o) / (a.normalized ? 255 : 1);
    case 5120: { const v = g.bin.readInt8(o); return a.normalized ? Math.max(v / 127, -1) : v; }
    case 5125: return g.bin.readUInt32LE(o);
  }
  throw new Error('ct ' + a.componentType);
}

const full = parse(FULL), rig = parse(RIG);
const fp = full.j.meshes[0].primitives[0], rp = rig.j.meshes[0].primitives[0];
const fvCount = accInfo(full, fp.attributes.POSITION).a.count;
console.log('full verts', fvCount, 'tris', accInfo(full, fp.indices).a.count / 3);
console.log('rig  verts', accInfo(rig, rp.attributes.POSITION).a.count, 'tris', accInfo(rig, rp.indices).a.count / 3);

// ---- 读全分辨率几何 ----
// 快读：把 accessor 布局提到循环外（2.5M 顶点时 getVals 每次都建对象太慢）
function fastReader(g, ai, ncomp) {
  const { a, csz, base, stride } = accInfo(g, ai);
  const ct = a.componentType, norm = a.normalized, bin = g.bin;
  if (ct === 5126) return (i, k) => bin.readFloatLE(base + i * stride + k * 4);
  if (ct === 5123) return norm ? (i, k) => bin.readUInt16LE(base + i * stride + k * 2) / 65535 : (i, k) => bin.readUInt16LE(base + i * stride + k * 2);
  if (ct === 5122) return norm ? (i, k) => Math.max(bin.readInt16LE(base + i * stride + k * 2) / 32767, -1) : (i, k) => bin.readInt16LE(base + i * stride + k * 2);
  if (ct === 5121) return norm ? (i, k) => bin.readUInt8(base + i * stride + k) / 255 : (i, k) => bin.readUInt8(base + i * stride + k);
  if (ct === 5120) return norm ? (i, k) => Math.max(bin.readInt8(base + i * stride + k) / 127, -1) : (i, k) => bin.readInt8(base + i * stride + k);
  if (ct === 5125) return (i, k) => bin.readUInt32LE(base + i * stride + k * 4);
  return (i, k) => getVals(g, ai, i, k);
}
const fPos = new Float32Array(fvCount * 3), fNor = new Float32Array(fvCount * 3), fUv = new Float32Array(fvCount * 2);
{
  const rP = fastReader(full, fp.attributes.POSITION), rN = fastReader(full, fp.attributes.NORMAL), rU = fastReader(full, fp.attributes.TEXCOORD_0);
  for (let i = 0; i < fvCount; i++) {
    for (let k = 0; k < 3; k++) { fPos[i * 3 + k] = rP(i, k); fNor[i * 3 + k] = rN(i, k); }
    fUv[i * 2] = rU(i, 0); fUv[i * 2 + 1] = rU(i, 1);
  }
}
const fIdx = new Uint32Array(accInfo(full, fp.indices).a.count);
{
  const rI = fastReader(full, fp.indices, 1);
  for (let i = 0; i < fIdx.length; i++) fIdx[i] = rI(i, 0);
}

// ---- 读减面骨架网格 ----
const rvCount = accInfo(rig, rp.attributes.POSITION).a.count;
const rPos = new Float32Array(rvCount * 3);
{
  const rP = fastReader(rig, rp.attributes.POSITION), rI = fastReader(rig, rp.indices);
  for (let i = 0; i < rvCount; i++) for (let k = 0; k < 3; k++) rPos[i * 3 + k] = rP(i, k);
  var rIdxTmp = rI; var rIdxCount = accInfo(rig, rp.indices).a.count;
}
const rIdx = new Uint32Array(rIdxCount);
for (let i = 0; i < rIdx.length; i++) rIdx[i] = rIdxTmp(i, 0);
const rJoints = [], rWeights = [];
const skinJoints = rig.j.skins[0].joints;
{
  const rJ = fastReader(rig, rp.attributes.JOINTS_0), rW = fastReader(rig, rp.attributes.WEIGHTS_0);
  for (let i = 0; i < rvCount; i++) {
    const jn = [], wn = [];
    for (let k = 0; k < 4; k++) {
      jn.push(rig.j.nodes[skinJoints[Math.round(rJ(i, k))]].name);
      wn.push(rW(i, k));
    }
    rJoints.push(jn); rWeights.push(wn);
  }
}

// ---- 网格加速：三角形网格哈希 ----
const triN = rIdx.length / 3;
let bmin = [1e9, 1e9, 1e9], bmax = [-1e9, -1e9, -1e9];
for (let i = 0; i < rvCount; i++) for (let k = 0; k < 3; k++) { const v = rPos[i * 3 + k]; if (v < bmin[k]) bmin[k] = v; if (v > bmax[k]) bmax[k] = v; }
const CS = 0.015;
const GX = Math.ceil((bmax[0] - bmin[0]) / CS) + 1, GY = Math.ceil((bmax[1] - bmin[1]) / CS) + 1, GZ = Math.ceil((bmax[2] - bmin[2]) / CS) + 1;
const cells = new Map();
const ckey = (x, y, z) => (x * 4096 + y) * 4096 + z;
for (let t = 0; t < triN; t++) {
  const a = rIdx[t * 3] * 3, b = rIdx[t * 3 + 1] * 3, c = rIdx[t * 3 + 2] * 3;
  const x0 = Math.floor((Math.min(rPos[a], rPos[b], rPos[c]) - bmin[0]) / CS), x1 = Math.floor((Math.max(rPos[a], rPos[b], rPos[c]) - bmin[0]) / CS);
  const y0 = Math.floor((Math.min(rPos[a + 1], rPos[b + 1], rPos[c + 1]) - bmin[1]) / CS), y1 = Math.floor((Math.max(rPos[a + 1], rPos[b + 1], rPos[c + 1]) - bmin[1]) / CS);
  const z0 = Math.floor((Math.min(rPos[a + 2], rPos[b + 2], rPos[c + 2]) - bmin[2]) / CS), z1 = Math.floor((Math.max(rPos[a + 2], rPos[b + 2], rPos[c + 2]) - bmin[2]) / CS);
  for (let x = x0; x <= x1; x++) for (let y = y0; y <= y1; y++) for (let z = z0; z <= z1; z++) {
    const k = ckey(x, y, z);
    let arr = cells.get(k); if (!arr) cells.set(k, arr = []);
    arr.push(t);
  }
}
// 点到三角形最近点（Ericson）
function closestOnTri(px, py, pz, ax, ay, az, bx, by, bz, cx, cy, cz) {
  const abx = bx - ax, aby = by - ay, abz = bz - az;
  const apx = px - ax, apy = py - ay, apz = pz - az;
  const d1 = abx * apx + aby * apy + abz * apz;
  const acx = cx - ax, acy = cy - ay, acz = cz - az;
  const d2 = acx * apx + acy * apy + acz * apz;
  if (d1 <= 0 && d2 <= 0) return [ax, ay, az, 1, 0, 0];
  const bpx = px - bx, bpy = py - by, bpz = pz - bz;
  const d3 = abx * bpx + aby * bpy + abz * bpz;
  const d4 = acx * bpx + acy * bpy + acz * bpz;
  if (d3 >= 0 && d4 <= d3) return [bx, by, bz, 0, 1, 0];
  const vc = d1 * d4 - d3 * d2;
  if (vc <= 0 && d1 >= 0 && d3 <= 0) { const v = d1 / (d1 - d3); return [ax + v * abx, ay + v * aby, az + v * abz, 1 - v, v, 0]; }
  const cpx = px - cx, cpy = py - cy, cpz = pz - cz;
  const d5 = abx * cpx + aby * cpy + abz * cpz;
  const d6 = acx * cpx + acy * cpy + acz * cpz;
  if (d6 >= 0 && d5 <= d6) return [cx, cy, cz, 0, 0, 1];
  const vb = d5 * d2 - d1 * d6;
  if (vb <= 0 && d2 >= 0 && d6 <= 0) { const w = d2 / (d2 - d6); return [ax + w * acx, ay + w * acy, az + w * acz, 1 - w, 0, w]; }
  const va = d3 * d6 - d5 * d4;
  if (va <= 0 && (d4 - d3) >= 0 && (d5 - d6) >= 0) { const w = (d4 - d3) / ((d4 - d3) + (d5 - d6)); return [bx + w * (cx - bx), by + w * (cy - by), bz + w * (cz - bz), 0, 1 - w, w]; }
  const den = 1 / (va + vb + vc);
  const v = vb * den, w = vc * den;
  return [ax + abx * v + acx * w, ay + aby * v + acy * w, az + abz * v + acz * w, 1 - v - w, v, w];
}

// ---- 逐顶点找最近三角 ----
const outJ = new Uint16Array(fvCount * 4), outW = new Float32Array(fvCount * 4);
const boneNames = Array.from(new Set(skinJoints.map(i => RENAME52[rig.j.nodes[i].name] || rig.j.nodes[i].name)));
const nameIdx = new Map(boneNames.map((n, i) => [n, i]));
let miss = 0;
for (let vi = 0; vi < fvCount; vi++) {
  const px = fPos[vi * 3], py = fPos[vi * 3 + 1], pz = fPos[vi * 3 + 2];
  const cx = Math.floor((px - bmin[0]) / CS), cy = Math.floor((py - bmin[1]) / CS), cz = Math.floor((pz - bmin[2]) / CS);
  let best = null, bestD = 1e9;
  for (let dx = -1; dx <= 1; dx++) for (let dy = -1; dy <= 1; dy++) for (let dz = -1; dz <= 1; dz++) {
    const arr = cells.get(ckey(cx + dx, cy + dy, cz + dz));
    if (!arr) continue;
    for (const t of arr) {
      const a = rIdx[t * 3] * 3, b = rIdx[t * 3 + 1] * 3, c = rIdx[t * 3 + 2] * 3;
      const r = closestOnTri(px, py, pz, rPos[a], rPos[a + 1], rPos[a + 2], rPos[b], rPos[b + 1], rPos[b + 2], rPos[c], rPos[c + 1], rPos[c + 2]);
      const d = (r[0] - px) ** 2 + (r[1] - py) ** 2 + (r[2] - pz) ** 2;
      if (d < bestD) { bestD = d; best = [t, r]; }
    }
  }
  if (!best) { miss++; continue; }
  const [t, r] = best;
  const i0 = rIdx[t * 3], i1 = rIdx[t * 3 + 1], i2 = rIdx[t * 3 + 2];
  const bw = [r[3], r[4], r[5]];
  const acc = new Map();
  [i0, i1, i2].forEach((rv, k) => {
    if (bw[k] <= 0) return;
    for (let q = 0; q < 4; q++) {
      const nm = RENAME52[rJoints[rv][q]] || rJoints[rv][q];
      acc.set(nm, (acc.get(nm) || 0) + bw[k] * rWeights[rv][q]);
    }
  });
  const top = [...acc.entries()].sort((x, y) => y[1] - x[1]).slice(0, 4);
  let sum = top.reduce((s, e) => s + e[1], 0) || 1;
  for (let k = 0; k < 4; k++) {
    outJ[vi * 4 + k] = top[k] ? nameIdx.get(top[k][0]) : 0;
    outW[vi * 4 + k] = top[k] ? top[k][1] / sum : 0;
  }
}
console.log('transfer done, miss', miss);

// ---- 按位置焊接（UV 拆点权重一致） ----
const buckets = new Map();
for (let i = 0; i < fvCount; i++) {
  const k = Math.round(fPos[i * 3] * 1e4) + ',' + Math.round(fPos[i * 3 + 1] * 1e4) + ',' + Math.round(fPos[i * 3 + 2] * 1e4);
  let arr = buckets.get(k); if (!arr) buckets.set(k, arr = []);
  arr.push(i);
}
let welded = 0;
for (const arr of buckets.values()) {
  if (arr.length < 2) continue;
  const acc = new Map();
  for (const i of arr) for (let k = 0; k < 4; k++) { const w = outW[i * 4 + k]; if (w > 0) acc.set(outJ[i * 4 + k], (acc.get(outJ[i * 4 + k]) || 0) + w); }
  const top = [...acc.entries()].sort((x, y) => y[1] - x[1]).slice(0, 4);
  const sum = top.reduce((s, e) => s + e[1], 0) || 1;
  for (const i of arr) {
    for (let k = 0; k < 4; k++) { outJ[i * 4 + k] = top[k] ? top[k][0] : 0; outW[i * 4 + k] = top[k] ? top[k][1] / sum : 0; }
    welded++;
  }
}
console.log('welded', welded);

// ---- 组装输出（以 rig 为骨架底，换入 full 的网格+贴图） ----
const j = rig.j;
let bin = rig.bin;
const pad4 = n => (4 - (n % 4)) % 4;
function pushBuf(buf) {
  const p = pad4(bin.length); if (p) bin = Buffer.concat([bin, Buffer.alloc(p)]);
  const off = bin.length; bin = Buffer.concat([bin, buf]);
  j.bufferViews.push({ buffer: 0, byteOffset: off, byteLength: buf.length });
  return j.bufferViews.length - 1;
}
function f32(arr) { const b = Buffer.alloc(arr.length * 4); for (let i = 0; i < arr.length; i++) b.writeFloatLE(arr[i], i * 4); return b; }
const bvIdx = pushBuf(Buffer.from(fIdx.buffer));
const bvPos = pushBuf(f32(fPos));
const bvNor = pushBuf(f32(fNor));
const bvUv = pushBuf(f32(fUv));
const bvJ = pushBuf(Buffer.from(outJ.buffer));
const bvW = pushBuf(f32(outW));
function addAcc(bvi, type, ct, count, minmax) {
  const a = { bufferView: bvi, componentType: ct, count, type };
  if (minmax) { a.min = minmax[0]; a.max = minmax[1]; }
  j.accessors.push(a); return j.accessors.length - 1;
}
const minP = [1e9, 1e9, 1e9], maxP = [-1e9, -1e9, -1e9];
for (let i = 0; i < fvCount; i++) for (let k = 0; k < 3; k++) { const v = fPos[i * 3 + k]; if (v < minP[k]) minP[k] = v; if (v > maxP[k]) maxP[k] = v; }
const aIdx = addAcc(bvIdx, 'SCALAR', 5125, fIdx.length);
const aPos = addAcc(bvPos, 'VEC3', 5126, fvCount, [minP, maxP]);
const aNor = addAcc(bvNor, 'VEC3', 5126, fvCount);
const aUv = addAcc(bvUv, 'VEC2', 5126, fvCount);
const aJ = addAcc(bvJ, 'VEC4', 5123, fvCount);
const aW = addAcc(bvW, 'VEC4', 5126, fvCount);

// 贴图 + 材质（整份拷贝 full 的 images/textures/material）
const imgMap = [];
(full.j.images || []).forEach(im => {
  const bv = full.j.bufferViews[im.bufferView];
  const raw = full.bin.slice(bv.byteOffset || 0, (bv.byteOffset || 0) + bv.byteLength);
  const nb = pushBuf(raw);
  j.images = j.images || []; j.images.push({ ...im, bufferView: nb });
  imgMap.push(j.images.length - 1);
});
// 采样器必须跟着拷（textures 里引用 sampler 索引，缺了 gltf-transform 会读崩）
j.samplers = JSON.parse(JSON.stringify(full.j.samplers || []));
j.textures = [];
(full.j.textures || []).forEach(t => { j.textures.push({ ...t, source: imgMap[t.source] }); });
j.materials = j.materials || [];
j.materials.push(JSON.parse(JSON.stringify(full.j.materials[0])));
const matIdx = j.materials.length - 1;

// 替换 rig 的 primitive
const newPrim = {
  attributes: { POSITION: aPos, NORMAL: aNor, TEXCOORD_0: aUv, JOINTS_0: aJ, WEIGHTS_0: aW },
  indices: aIdx, material: matIdx,
};
j.meshes[0].primitives = [newPrim];

// 骨名重命名
for (const n of j.nodes) if (n.name && RENAME52[n.name]) n.name = RENAME52[n.name];

// 根节点旋转（朝向纠正）
if (rotDeg) {
  const a = rotDeg * Math.PI / 180;
  const qy = [0, Math.sin(a / 2), 0, Math.cos(a / 2)];
  const par = new Array(j.nodes.length).fill(false);
  j.nodes.forEach(n => (n.children || []).forEach(c => par[c] = true));
  j.nodes.forEach((n, i) => { if (!par[i]) { n.rotation = qmul(qy, n.rotation || [0, 0, 0, 1]); console.log('rot root', n.name, rotDeg); } });
}

j.buffers[0].byteLength = bin.length;
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(pad4(js.length), 0x20)]);
const head = Buffer.alloc(20);
head.write('glTF', 0, 'ascii'); head.writeUInt32LE(2, 4);
head.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
head.writeUInt32LE(js.length, 12); head.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([head, js, bh, bin]));
console.log('wrote', OUT, fs.statSync(OUT).size, 'bones', boneNames.length);

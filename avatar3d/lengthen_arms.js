// 拉长手臂到正常人体比例（只动手臂链：上臂 / 前臂 / 手，按权重平滑过渡，其余部位不动）
// 用法: node lengthen_arms.js in.glb out.glb [ku] [kf] [kh]
//   ku 上臂倍率, kf 前臂倍率, kh 手(掌+指)倍率；默认 1.70 / 1.67 / 1.38 → 臂展 ≈ 0.97×身高
// 假设：模型已用 RENAME52 命名骨骼（UpperArm.L 等），顶点在原始朝向坐标系（手臂沿 ±Z，左=-Z），
//       Armature 根节点带 -90° Y 旋转（世界朝向面朝 +Z）。
const fs = require('fs');
const [,, IN, OUT, KU = '1.70', KF = '1.67', KH = '1.38'] = process.argv;
const ku = Number(KU), kf = Number(KF), kh = Number(KH);

const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString());
const boff = 20 + jl, blen = b.readUInt32LE(boff);
let bin = Buffer.from(b.slice(boff + 8, boff + 8 + blen));
const N = j.nodes;
const par = new Array(N.length).fill(-1);
N.forEach((n, i) => (n.children || []).forEach(c => par[c] = i));
const qmul = (a, b) => [a[3]*b[0]+a[0]*b[3]+a[1]*b[2]-a[2]*b[1], a[3]*b[1]-a[0]*b[2]+a[1]*b[3]+a[2]*b[0], a[3]*b[2]+a[0]*b[1]-a[1]*b[0]+a[2]*b[3], a[3]*b[3]-a[0]*b[0]-a[1]*b[1]-a[2]*b[2]];
const qinv = q => [-q[0], -q[1], -q[2], q[3]];
const qrot = (q, v) => { const [x, y, z, w] = q; const [vx, vy, vz] = v; const ix = w*vx + y*vz - z*vy, iy = w*vy + z*vx - x*vz, iz = w*vz + x*vy - y*vx, iw = -x*vx - y*vy - z*vz; return [ix*w + iw*-x + iy*-z - iz*-y, iy*w + iw*-y + iz*-x - ix*-z, iz*w + iw*-z + ix*-y - iy*-x]; };
const name2i = {}; N.forEach((n, i) => name2i[n.name] = i);
const armRootL = name2i['UpperArm.L'], armRootR = name2i['UpperArm.R'];
if (armRootL === undefined || armRootR === undefined) throw new Error('no UpperArm bones');

// 预-Armature 坐标系（去掉 Armature 节点旋转，和顶点同坐标系）的静止世界位置/旋转
const P = new Array(N.length).fill(null), Q = new Array(N.length).fill(null);
function calc(i) {
  if (P[i]) return;
  const n = N[i];
  let q = n.rotation ? n.rotation.slice() : [0, 0, 0, 1];
  let t = (n.translation || [0, 0, 0]).slice();
  if (par[i] < 0) { // 根（Armature）：忽略其旋转，位置视为原点
    P[i] = [0, 0, 0]; Q[i] = [0, 0, 0, 1]; return;
  }
  calc(par[i]);
  const rp = qrot(Q[par[i]], t);
  P[i] = [P[par[i]][0] + rp[0], P[par[i]][1] + rp[1], P[par[i]][2] + rp[2]];
  Q[i] = qmul(Q[par[i]], q);
}
for (let i = 0; i < N.length; i++) calc(i);

const tOf = p => Math.abs(p[2]);
const b0 = tOf(P[armRootL]);
const b1 = tOf(P[name2i['LowerArm.L']]);
const b2 = tOf(P[name2i['Hand.L']]);
console.log('段边界 t: 肩', b0.toFixed(4), '肘', b1.toFixed(4), '腕', b2.toFixed(4), '倍率', ku, kf, kh);
const b1n = b0 + (b1 - b0) * ku;
const b2n = b1n + (b2 - b1) * kf;
function tmap(t) {
  if (t <= b0) return t;
  if (t <= b1) return b0 + (t - b0) * ku;
  if (t <= b2) return b1n + (t - b1) * kf;
  return b2n + (t - b2) * kh;
}

// 手臂链 = UpperArm 的所有后代（含自己）
function subtree(root) { const out = []; const st = [root]; while (st.length) { const i = st.pop(); out.push(i); for (const c of (N[i].children || [])) st.push(c); } return out; }
const armL = new Set(subtree(armRootL)), armR = new Set(subtree(armRootR));
const stretchBones = new Set([...armL, ...armR]);

// 新世界位置（只改 z → ±tmap(|z|)）
const P2 = P.map(p => p.slice());
for (const i of stretchBones) { const s = P[i][2] < 0 ? -1 : 1; P2[i] = [P[i][0], P[i][1], s * tmap(Math.abs(P[i][2]))]; }

// 重算后代骨骼的 local translation（旋转不变）
for (const i of stretchBones) {
  const p = par[i];
  const d = [P2[i][0] - P2[p][0], P2[i][1] - P2[p][1], P2[i][2] - P2[p][2]];
  const lt = qrot(qinv(Q[p]), d);
  N[i].translation = lt.map(v => +v.toFixed(7));
}

// 顶点：按权重拉伸（只改 z）
const prim = j.meshes[0].primitives[0];
function acc(ai) { const a = j.accessors[ai], bv = j.bufferViews[a.bufferView]; return { a, bv, base: (bv.byteOffset || 0) + (a.byteOffset || 0), stride: bv.byteStride || 0, n: { SCALAR: 1, VEC2: 2, VEC3: 3, VEC4: 4 }[a.type], csz: { 5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4 }[a.componentType] }; }
const AP = acc(prim.attributes.POSITION), AJ = acc(prim.attributes.JOINTS_0), AW = acc(prim.attributes.WEIGHTS_0);
if (AP.a.componentType !== 5126) throw new Error('POSITION not float');
const joints = j.skins[0].joints;
const vCount = AP.a.count;
// joint -> 是否拉伸骨
const jStretch = new Uint8Array(joints.length), jSide = new Int8Array(joints.length);
joints.forEach((nodeIdx, ji) => { if (armL.has(nodeIdx)) { jStretch[ji] = 1; jSide[ji] = -1; } else if (armR.has(nodeIdx)) { jStretch[ji] = 1; jSide[ji] = 1; } });
const rdJ = (i, k) => AJ.csz === 1 ? bin.readUInt8(AJ.base + i * (AJ.stride || 4) + k) : bin.readUInt16LE(AJ.base + i * (AJ.stride || 8) + k * 2);
let moved = 0;
for (let i = 0; i < vCount; i++) {
  const pbase = AP.base + i * (AP.stride || 12);
  const x = bin.readFloatLE(pbase), y = bin.readFloatLE(pbase + 4), z = bin.readFloatLE(pbase + 8);
  let wS = 0, wL = 0, wR = 0;
  const wbase = AW.base + i * (AW.stride || 16);
  for (let k = 0; k < 4; k++) {
    const w = bin.readFloatLE(wbase + k * 4); if (w <= 0) continue;
    const ji = Math.round(rdJ(i, k));
    if (jStretch[ji]) { wS += w; if (jSide[ji] < 0) wL += w; else wR += w; }
  }
  if (wS <= 0) continue;
  const s = z < 0 ? -1 : 1;
  let zt;
  if (s < 0) zt = -1 * tmap(Math.abs(z));
  else zt = tmap(Math.abs(z));
  const nz = z * (1 - wS) + zt * wS;
  if (Math.abs(nz - z) > 1e-9) { bin.writeFloatLE(nz, pbase + 8); moved++; }
}
console.log('moved verts', moved, '/', vCount);

// 重算 POSITION min/max
{
  const mn = [1e9, 1e9, 1e9], mx = [-1e9, -1e9, -1e9];
  for (let i = 0; i < vCount; i++) {
    const pbase = AP.base + i * (AP.stride || 12);
    for (let k = 0; k < 3; k++) { const v = bin.readFloatLE(pbase + k * 4); if (v < mn[k]) mn[k] = v; if (v > mx[k]) mx[k] = v; }
  }
  AP.a.min = mn; AP.a.max = mx;
  console.log('new bbox z', mn[2].toFixed(3), mx[2].toFixed(3), 'span/height', ((mx[2] - mn[2]) / (mx[1] - mn[1])).toFixed(3));
}

// 重算 inverseBindMatrices：IBM 是「预 Armature 坐标系」（和顶点同坐标系）下的逆绑定，
// 已实测原文件满足 inv(W_pre) = IBM（含 Armature 旋转会错）
function wq(i) { return Q[i]; }
function wp(i) { return P2[i]; }
function rotToMat(q) { const [x, y, z, w] = q; const x2=x+x,y2=y+y,z2=z+z; const xx=x*x2,xy=x*y2,xz=x*z2,yy=y*y2,yz=y*z2,zz=z*z2,wx=w*x2,wy=w*y2,wz=w*z2; return [1-(yy+zz), xy+wz, xz-wy, 0, xy-wz, 1-(xx+zz), yz+wx, 0, xz+wy, yz-wx, 1-(xx+yy), 0, 0, 0, 0, 1]; }
const aI = j.accessors[j.skins[0].inverseBindMatrices];
const bvI = j.bufferViews[aI.bufferView], offI = (bvI.byteOffset || 0) + (aI.byteOffset || 0);
joints.forEach((nodeIdx, ji) => {
  const R = rotToMat(wq(nodeIdx)), p = wp(nodeIdx);
  // 逆刚体：rot = R^T，trans = -(R^T p)。按行明确写，避免列主序索引混淆
  const Rr = [[R[0], R[4], R[8]], [R[1], R[5], R[9]], [R[2], R[6], R[10]]]; // 行
  const Rt = [[Rr[0][0], Rr[1][0], Rr[2][0]], [Rr[0][1], Rr[1][1], Rr[2][1]], [Rr[0][2], Rr[1][2], Rr[2][2]]];
  const t = [0, 1, 2].map(i => -(Rt[i][0] * p[0] + Rt[i][1] * p[1] + Rt[i][2] * p[2]));
  // 写回列主序
  const m = [Rt[0][0], Rt[1][0], Rt[2][0], 0, Rt[0][1], Rt[1][1], Rt[2][1], 0, Rt[0][2], Rt[1][2], Rt[2][2], 0, t[0], t[1], t[2], 1];
  for (let k = 0; k < 16; k++) bin.writeFloatLE(m[k], offI + ji * 64 + k * 4);
});
console.log('IBMs updated', joints.length);

j.buffers[0].byteLength = bin.length;
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const head = Buffer.alloc(20);
head.write('glTF', 0, 'ascii'); head.writeUInt32LE(2, 4);
head.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
head.writeUInt32LE(js.length, 12); head.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([head, js, bh, bin]));
console.log('wrote', OUT, fs.statSync(OUT).size);

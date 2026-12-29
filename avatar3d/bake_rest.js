// 把 VRMA 站姿「烘焙」进 GLB 的节点静止姿态：不再需要任何动画，模型默认就是自然站姿。
// 原理（three-vrm 的 normalized humanoid 映射，见 three-vrm.module.min.js VRMHumanoidRig.update）：
//   rawLocal = r⁻¹ ⊗ Q ⊗ r ⊗ a
//   Q = VRMA humanoid 轨道四元数（归一化空间：以世界轴为静止方向）
//   r = 父骨骼静止世界旋转, a = 本骨骼静止局部旋转
// 用法: node bake_rest.js in_rigged.glb anim_stand.vrma out_rigged.glb
const fs = require('fs');
const [, , IN, ANIM, OUT] = process.argv;

const HB = {
  hips: 'Hips', spine: 'Spine', chest: 'Chest', upperChest: 'UpperChest', neck: 'Neck', head: 'Head',
  leftShoulder: 'Shoulder.L', leftUpperArm: 'UpperArm.L', leftLowerArm: 'LowerArm.L', leftHand: 'Hand.L',
  rightShoulder: 'Shoulder.R', rightUpperArm: 'UpperArm.R', rightLowerArm: 'LowerArm.R', rightHand: 'Hand.R',
  leftUpperLeg: 'UpperLeg.L', leftLowerLeg: 'LowerLeg.L', leftFoot: 'Foot.L', leftToes: 'Toe.L',
  rightUpperLeg: 'UpperLeg.R', rightLowerLeg: 'LowerLeg.R', rightFoot: 'Foot.R', rightToes: 'Toe.R',
  leftIndexProximal: 'bone_10', leftIndexIntermediate: 'bone_11', leftIndexDistal: 'bone_12',
  rightIndexProximal: 'bone_17', rightIndexIntermediate: 'bone_18', rightIndexDistal: 'bone_19',
};

const qmul = (a, b) => { const [ax, ay, az, aw] = a, [bx, by, bz, bw] = b; return [aw * bx + ax * bw + ay * bz - az * by, aw * by - ax * bz + ay * bw + az * bx, aw * bz + ax * by - ay * bx + az * bw, aw * bw - ax * bx - ay * by - az * bz]; };
const qconj = (a) => [-a[0], -a[1], -a[2], a[3]];
const qnorm = (q) => { const l = Math.hypot(...q) || 1; return q.map(x => x / l); };

// ---- 读 VRMA 的四元数（t=0 帧） ----
function loadGlb(p) {
  const b = fs.readFileSync(p);
  const jl = b.readUInt32LE(12);
  const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
  let off = 20 + jl;
  while (off < b.length) {
    const len = b.readUInt32LE(off), type = b.readUInt32LE(off + 4);
    if (type === 0x004e4942) return { j, bin: b.slice(off + 8, off + 8 + len) };
    off += 8 + len;
  }
  throw new Error('no BIN chunk');
}
const A = loadGlb(ANIM);
const hb = A.j.extensions.VRMC_vrm_animation.humanoid.humanBones;
const nameOf = (ni) => { for (const [k, v] of Object.entries(hb)) if (v.node === ni) return k; return null; };
const readAcc = (i, k) => { const a = A.j.accessors[i], bv = A.j.bufferViews[a.bufferView]; const n = { SCALAR: 1, VEC3: 3, VEC4: 4 }[a.type]; const o = (bv.byteOffset || 0) + (a.byteOffset || 0); const r = []; for (let c = 0; c < n; c++) r.push(A.bin.readFloatLE(o + (k * n + c) * 4)); return r; };
const Q = {};
for (const ch of A.j.animations[0].channels) {
  const nm = nameOf(ch.target.node);
  if (!nm || ch.target.path !== 'rotation') continue;
  const smp = A.j.animations[0].samplers[ch.sampler];
  Q[nm] = readAcc(smp.output, 0);
}

// ---- 读 rigged.glb ----
const { j, bin } = loadGlb(IN);
const byName = {};
j.nodes.forEach((n, i) => { if (n.name) byName[n.name] = i; });
if (byName['bone_33'] !== undefined) { // 34 骨版（20261229 新模型）
  HB.leftIndexProximal = 'bone_13'; HB.leftIndexIntermediate = 'bone_14'; HB.leftIndexDistal = 'bone_15';
  HB.rightIndexProximal = 'bone_23'; HB.rightIndexIntermediate = 'bone_24'; HB.rightIndexDistal = 'bone_25';
  HB.leftThumbMetacarpal = 'bone_10'; HB.leftThumbProximal = 'bone_11'; HB.leftThumbDistal = 'bone_12';
  HB.rightThumbMetacarpal = 'bone_20'; HB.rightThumbProximal = 'bone_21'; HB.rightThumbDistal = 'bone_22';
}
const parentOf = new Array(j.nodes.length).fill(-1);
j.nodes.forEach((n, i) => (n.children || []).forEach(c => parentOf[c] = i));
const localQ = (i) => j.nodes[i].rotation ? j.nodes[i].rotation.slice() : [0, 0, 0, 1];
const localT = (i) => j.nodes[i].translation || [0, 0, 0];
const worldQ = new Array(j.nodes.length).fill(null);
function wq(i) {
  if (worldQ[i]) return worldQ[i];
  const p = parentOf[i];
  worldQ[i] = p < 0 ? localQ(i) : qmul(wq(p), localQ(i));
  return worldQ[i];
}
const I = [0, 0, 0, 1];
// 先快照静态世界旋转（烘焙会改节点，不能边改边算）
const restLocal = j.nodes.map((n, i) => localQ(i));
const restWorld = (() => {
  const N = j.nodes.length, R = new Array(N).fill(null);
  for (let i = 0; i < N; i++) {
    const chain = []; let k = i;
    while (k >= 0 && !R[k]) { chain.push(k); k = parentOf[k]; }
    for (let t = chain.length - 1; t >= 0; t--) {
      const x = chain[t]; const p = parentOf[x];
      R[x] = p < 0 ? restLocal[x] : qmul(R[p], restLocal[x]);
    }
  }
  return R;
})();
let baked = 0;
for (const [k, nm] of Object.entries(HB)) {
  const ni = byName[nm];
  if (ni === undefined) { console.error('MISSING bone', nm); process.exit(1); }
  const q = Q[k] || I;
  if (!Q[k]) console.log('warn: no track for', k);
  const a = restLocal[ni];
  const p = parentOf[ni];
  const r = p < 0 ? I : restWorld[p];
  const newLocal = qnorm(qmul(qmul(qconj(r), qmul(q, r)), a));
  j.nodes[ni].rotation = newLocal.map(x => +x.toFixed(7));
  baked++;
}
console.log('baked', baked, 'bones');

// ---- FK 校验：烘焙后各关节静止世界位置（独立重算，不用上面的缓存） ----
const rotv=(q,v)=>{const [x,y,z,w]=q,[vx,vy,vz]=v;const ix=w*vx+y*vz-z*vy,iy=w*vy+z*vx-x*vz,iz=w*vz+x*vy-y*vx,iw=-x*vx-y*vy-z*vz;return [ix*w+iw*-x+iy*-z-iz*-y,iy*w+iw*-y+iz*-x-ix*-z,iz*w+iw*-z+ix*-y-iy*-x];};
const WQ=new Array(j.nodes.length).fill(null), WP=new Array(j.nodes.length).fill(null);
function wq2(i){ if(WQ[i]) return WQ[i]; const p=parentOf[i]; WQ[i]= p<0? localQ(i) : qmul(wq2(p), localQ(i)); return WQ[i]; }
function wp2(i){ if(WP[i]) return WP[i]; const p=parentOf[i]; const t=localT(i); if(p<0){ WP[i]=t; return t; } const pp=wp2(p); const off=rotv(wq2(p), t); WP[i]=[pp[0]+off[0],pp[1]+off[1],pp[2]+off[2]]; return WP[i]; }
for (const nm of ['Head','LowerLeg.L','Foot.L','Toe.L','LowerLeg.R','Foot.R','Toe.R','Hand.L','Hand.R']) {
  const i=byName[nm]; console.log('joint',nm,wp2(i).map(x=>+x.toFixed(2)));
}

// ---- 写回 GLB ----
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const header = Buffer.alloc(20);
header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
header.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([header, js, bh, bin]));
console.log('wrote', OUT, fs.statSync(OUT).size);

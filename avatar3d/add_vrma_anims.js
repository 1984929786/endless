// VRMA（开源 VRM 动画）→ 我们骨架：世界增量重定向
// 原理：VRMA 动画是 T-pose 归一化人形空间（骨骼 rest 旋转=单位四元数）的全局旋转 G_anim(t)。
//       把 G_anim(t) 当作“世界空间旋转增量”乘到我们骨骼 rest 全局朝向上：G_new = G_anim * G_rest，
//       再换成局部旋转 local = inv(G_new_parent) * G_new。
const fs = require('fs');

function parseGLB(p) {
  const b = fs.readFileSync(p);
  const jl = b.readUInt32LE(12);
  const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
  const binOff = 20 + jl + 8;
  const binLen = b.readUInt32LE(20 + jl);
  return { b, j, bin: b.slice(binOff, binOff + binLen), jl, binOff };
}
function readAcc(g, ai) {
  const a = g.j.accessors[ai];
  const bv = g.j.bufferViews[a.bufferView];
  const off = (bv.byteOffset || 0) + (a.byteOffset || 0);
  const comp = { 5120: 1, 5121: 1, 5122: 2, 5123: 2, 5125: 4, 5126: 4 }[a.componentType];
  const n = { SCALAR: 1, VEC2: 2, VEC3: 3, VEC4: 4, MAT4: 16 }[a.type];
  const stride = bv.byteStride || comp * n;
  const out = [];
  for (let i = 0; i < a.count; i++) {
    for (let k = 0; k < n; k++) {
      const o = off + i * stride + k * comp;
      let v;
      if (a.componentType === 5126) v = g.bin.readFloatLE(o);
      else if (a.componentType === 5123) v = g.bin.readUInt16LE(o);
      else if (a.componentType === 5125) v = g.bin.readUInt32LE(o);
      else if (a.componentType === 5121) v = g.bin.readUInt8(o);
      out.push(v);
    }
  }
  return { n, count: a.count, out };
}
const qmul = (a, b) => [
  a[3]*b[0]+a[0]*b[3]+a[1]*b[2]-a[2]*b[1],
  a[3]*b[1]-a[0]*b[2]+a[1]*b[3]+a[2]*b[0],
  a[3]*b[2]+a[0]*b[1]-a[1]*b[0]+a[2]*b[3],
  a[3]*b[3]-a[0]*b[0]-a[1]*b[1]-a[2]*b[2],
];
const qinv = (q) => [-q[0], -q[1], -q[2], q[3]];
const qnorm = (q) => { const l = Math.hypot(q[0], q[1], q[2], q[3]) || 1; return q.map(v => v / l); };
const qid = [0, 0, 0, 1];
// 模型 rest 是 A-pose 分腿（大腿外展 ~8°、小腿外展 ~15°）。VRMA 的站姿是双腿并拢，
// 只算旋转增量会把分腿原样保留 → 看起来一直劈腿。给大小腿加一个常值内收（绕前向轴=z），
// 脚保持原世界朝向（不内收），这样脚底仍然水平贴地。
const LEG_IN = 11 * Math.PI / 180;
const HIP_UP = 0.07; // 腿收直后竖直投影变长，髋部抬高同等量避免脚陷地
const qz = a => [0, 0, Math.sin(a / 2), Math.cos(a / 2)];
const LEG_FIX = { 'UpperLeg.L': qz(-LEG_IN), 'LowerLeg.L': qz(-LEG_IN), 'UpperLeg.R': qz(LEG_IN), 'LowerLeg.R': qz(LEG_IN) };
// 同一道理：VRMA rest 是 T-pose（手臂水平）。我们的 mesh/骨骼 rest 是 A-pose（手臂下垂 ~30°）。
// 不做修正时每个动作的手臂都少抬 ~30° → 往身体里钻（穿模）。按 rest 骨向到水平的角度补回。
// 角度从 urig-20261227-1418 的骨位量出：clavicle 25.3°，upperarm 29.9°，lowerarm 6.9°，hand 26.6°。
const deg = d => d * Math.PI / 180;
const ARM_FIX = {
  'Shoulder.L': qz(deg(25.3)), 'UpperArm.L': qz(deg(29.9)), 'LowerArm.L': qz(deg(6.9)), 'Hand.L': qz(deg(26.6)),
  'Shoulder.R': qz(-deg(25.3)), 'UpperArm.R': qz(-deg(29.9)), 'LowerArm.R': qz(-deg(6.9)), 'Hand.R': qz(-deg(26.6)),
};

const MAP = {
  'hips': 'Hips', 'spine': 'Spine', 'chest': 'Chest', 'upperChest': 'UpperChest', 'neck': 'Neck', 'head': 'Head',
  'leftShoulder': 'Shoulder.L', 'leftUpperArm': 'UpperArm.L', 'leftLowerArm': 'LowerArm.L', 'leftHand': 'Hand.L',
  'rightShoulder': 'Shoulder.R', 'rightUpperArm': 'UpperArm.R', 'rightLowerArm': 'LowerArm.R', 'rightHand': 'Hand.R',
  'leftUpperLeg': 'UpperLeg.L', 'leftLowerLeg': 'LowerLeg.L', 'leftFoot': 'Foot.L',
  'rightUpperLeg': 'UpperLeg.R', 'rightLowerLeg': 'LowerLeg.R', 'rightFoot': 'Foot.R',
};
const NAMES = {
  'anim_waving': 'waving', 'anim_thankful': 'thankful', 'anim_clapping': 'clapping',
  'anim_hand_raise': 'hand_raise', 'anim_head_shake': 'head_shake', 'anim_bashful': 'bashful',
  'anim_weight_shift': 'weight_shift', 'anim_shrug': 'shrug', 'anim_hard_nod': 'hard_nod',
  'anim_cute_think': 'cute_think', 'anim_excited': 'excited',
};

const base = parseGLB(process.argv[2]);
const vrmaDir = process.argv[3];
const outPath = process.argv[4];

// 我们的节点：名字、父、rest 局部/全局旋转
const ourN = base.j.nodes.length;
const ourName = {}, ourParent = new Int32Array(ourN).fill(-1);
base.j.nodes.forEach((n, i) => { if (n.name) ourName[n.name] = i; (n.children || []).forEach(c => ourParent[c] = i); });
const ourRestLocal = base.j.nodes.map(n => qnorm(n.rotation ? n.rotation.slice() : qid));
const ourRestGlobal = new Array(ourN).fill(null);
function restGlobal(i) {
  if (ourRestGlobal[i]) return ourRestGlobal[i];
  const p = ourParent[i];
  ourRestGlobal[i] = qnorm(p >= 0 ? qmul(restGlobal(p), ourRestLocal[i]) : ourRestLocal[i]);
  return ourRestGlobal[i];
}
for (let i = 0; i < ourN; i++) restGlobal(i);

// bin 追加
let binParts = [base.bin];
let binLen = base.bin.length;
const pad4 = n => (4 - (n % 4)) % 4;
function appendBuf(buf, target) {
  const p = pad4(binLen); if (p) { binParts.push(Buffer.alloc(p)); binLen += p; }
  const off = binLen;
  binParts.push(buf); binLen += buf.length;
  base.j.bufferViews.push({ buffer: 0, byteOffset: off, byteLength: buf.length });
  return base.j.bufferViews.length - 1;
}
function addAccessor(arr, type, ncomp, minmax) {
  const buf = Buffer.alloc(arr.length * 4);
  for (let i = 0; i < arr.length; i++) buf.writeFloatLE(arr[i], i * 4);
  const bvi = appendBuf(buf);
  const a = { bufferView: bvi, componentType: 5126, count: arr.length / ncomp, type };
  if (minmax) { const mn = [], mx = []; for (let k = 0; k < ncomp; k++) { mn.push(Math.min(...arr.filter((_, i) => i % ncomp === k))); mx.push(Math.max(...arr.filter((_, i) => i % ncomp === k))); } a.min = mn; a.max = mx; }
  base.j.accessors.push(a);
  return base.j.accessors.length - 1;
}

const animations = [];
for (const f of fs.readdirSync(vrmaDir).filter(x => x.endsWith('.vrma')).sort()) {
  const stem = f.replace(/\.vrma$/, '');
  if (!NAMES[stem]) continue;
  const v = parseGLB(vrmaDir + '/' + f);
  const anim = (v.j.animations || [])[0];
  if (!anim) continue;
  const vN = v.j.nodes.length;
  const vParent = new Int32Array(vN).fill(-1);
  v.j.nodes.forEach((n, i) => (n.children || []).forEach(c => vParent[c] = i));
  const vName = v.j.nodes.map(n => n.name || '');
  // 旋转通道
  const rot = new Array(vN).fill(null); // flat quats
  let times = null, count = 0;
  for (const ch of anim.channels) {
    if (ch.target.path !== 'rotation') continue;
    const s = anim.samplers[ch.sampler];
    const inp = readAcc(v, s.input), out = readAcc(v, s.output);
    if (!times) { times = Array.from(inp.out); count = inp.count; }
    rot[ch.target.node] = out.out;
  }
  if (!times) continue;
  const vGlobal = (i, k, cache) => {
    if (cache[i]) return cache[i];
    const q = rot[i] ? qnorm(rot[i].slice(k * 4, k * 4 + 4)) : qid;
    const p = vParent[i];
    cache[i] = qnorm(p >= 0 ? qmul(vGlobal(p, k, cache), q) : q);
    return cache[i];
  };
  // 对每个映射骨骼生成 track
  const outByNode = {}; // our node idx → flat quats
  for (let k = 0; k < count; k++) {
    const gCache = new Array(vN).fill(null);
    const newGlobal = {}; // our idx → global quat for mapped bones
    for (const [hb, ourBoneName] of Object.entries(MAP)) {
      const oi = ourName[ourBoneName];
      if (oi === undefined) continue;
      const vi = vName.indexOf(hb);
      if (vi < 0) continue;
      let gq = qnorm(qmul(vGlobal(vi, k, gCache), restGlobal(oi)));
      if (LEG_FIX[ourBoneName]) gq = qnorm(qmul(LEG_FIX[ourBoneName], gq));
      if (ARM_FIX[ourBoneName]) gq = qnorm(qmul(ARM_FIX[ourBoneName], gq));
      newGlobal[oi] = gq;
      if (!outByNode[oi]) outByNode[oi] = [];
    }
    for (const [oiStr, gq] of Object.entries(newGlobal)) {
      const oi = +oiStr;
      const p = ourParent[oi];
      const pg = (p >= 0 && newGlobal[p]) ? newGlobal[p] : (p >= 0 ? restGlobal(p) : qid);
      const lq = qnorm(qmul(qinv(pg), gq));
      outByNode[oi].push(...lq);
    }
  }
  // 写 animation（先按拓扑顺序保证父在子前不影响，直接遍历即可）
  const channels = [], samplers = [];
  const timeAcc = addAccessor(times, 'SCALAR', 1, true);
  for (const [oiStr, arr] of Object.entries(outByNode)) {
    const oi = +oiStr;
    const outAcc = addAccessor(arr, 'VEC4', 4, false);
    samplers.push({ input: timeAcc, output: outAcc, interpolation: 'LINEAR' });
    channels.push({ sampler: samplers.length - 1, target: { node: oi, path: 'rotation' } });
  }
  if (channels.length) {
    // 髋部固定抬高（腿收直的补偿）
    const hipsOi = ourName['Hips'];
    if (hipsOi !== undefined) {
      const t = base.j.nodes[hipsOi].translation || [0, 0, 0];
      const arr = [];
      for (let k = 0; k < count; k++) arr.push(t[0], t[1] + HIP_UP, t[2]);
      const outAcc = addAccessor(arr, 'VEC3', 3, false);
      samplers.push({ input: timeAcc, output: outAcc, interpolation: 'LINEAR' });
      channels.push({ sampler: samplers.length - 1, target: { node: hipsOi, path: 'translation' } });
    }
    animations.push({ name: NAMES[stem], channels, samplers });
    console.log('added', NAMES[stem], 'channels', channels.length, 'keys', count);
  }
}

base.j.animations = animations;
base.j.buffers[0].byteLength = binLen;
const bin = Buffer.concat(binParts);
let js = Buffer.from(JSON.stringify(base.j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(pad4(js.length), 0x20)]);
const header = Buffer.alloc(20);
header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
header.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(outPath, Buffer.concat([header, js, bh, bin]));
console.log('wrote', outPath, fs.statSync(outPath).size, 'anims', animations.map(a => a.name).join(','));

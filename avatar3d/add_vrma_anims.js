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
const deg = d => d * Math.PI / 180;
const qz = a => [0, 0, Math.sin(a / 2), Math.cos(a / 2)];
let ARM_FIX = {}, LEG_FIX = {}, HIP_UP = 0;

const MAP = {
  'hips': 'Hips', 'spine': 'Spine', 'chest': 'Chest', 'upperChest': 'UpperChest', 'neck': 'Neck', 'head': 'Head',
  'leftShoulder': 'Shoulder.L', 'leftUpperArm': 'UpperArm.L', 'leftLowerArm': 'LowerArm.L', 'leftHand': 'Hand.L',
  'rightShoulder': 'Shoulder.R', 'rightUpperArm': 'UpperArm.R', 'rightLowerArm': 'LowerArm.R', 'rightHand': 'Hand.R',
  'leftUpperLeg': 'UpperLeg.L', 'leftLowerLeg': 'LowerLeg.L', 'leftFoot': 'Foot.L',
  'rightUpperLeg': 'UpperLeg.R', 'rightLowerLeg': 'LowerLeg.R', 'rightFoot': 'Foot.R',
};
const NAMES = {
  'VRMA_01': 'vrma01', 'VRMA_02': 'vrma02', 'VRMA_03': 'vrma03', 'VRMA_04': 'vrma04', 'VRMA_05': 'vrma05', 'VRMA_06': 'vrma06', 'VRMA_07': 'vrma07',
  'anim_stand': 'stand', 'anim_waving': 'waving', 'anim_thankful': 'thankful', 'anim_clapping': 'clapping',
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
// ---- 自动测 A-pose 夹角（针对当前模型）----
const qrotv = (q, v) => { const [x, y, z, w] = q; const [vx, vy, vz] = v;
  const ix = w*vx + y*vz - z*vy, iy = w*vy + z*vx - x*vz, iz = w*vz + x*vy - y*vx, iw = -x*vx - y*vy - z*vz;
  return [ix*w + iw*-x + iy*-z - iz*-y, iy*w + iw*-y + iz*-x - ix*-z, iz*w + iw*-z + ix*-y - iy*-x]; };
const ourPos = new Array(ourN).fill(null);
function getPos(i) {
  if (ourPos[i]) return ourPos[i];
  const n = base.j.nodes[i]; const t = n.translation || [0,0,0]; const par = ourParent[i];
  if (par < 0) { ourPos[i] = t; return t; }
  const pp = getPos(par); const rp = qrotv(restGlobal(par), t);
  ourPos[i] = [pp[0]+rp[0], pp[1]+rp[1], pp[2]+rp[2]];
  return ourPos[i];
}
function boneDir(name) {
  const i = ourName[name]; if (i === undefined) return null;
  const ch = (base.j.nodes[i].children || [])[0]; if (ch === undefined) return null;
  const a = getPos(i), b = getPos(ch);
  return [b[0]-a[0], b[1]-a[1], b[2]-a[2]];
}
function armAngle(name) {
  const d = boneDir(name); if (!d) return 0;
  const side = name.endsWith('.L') ? 1 : -1;
  return Math.atan2(-d[1], side * d[0]); // 低于水平的角度
}
for (const [bn, fix] of [['Shoulder.L',1],['UpperArm.L',1],['LowerArm.L',1],['Hand.L',1],
                         ['Shoulder.R',-1],['UpperArm.R',-1],['LowerArm.R',-1],['Hand.R',-1]]) {
  const a = armAngle(bn);
  if (a > 0.02) ARM_FIX[bn] = qz(fix * a);
}
for (const bn of ['UpperLeg.L','LowerLeg.L','UpperLeg.R','LowerLeg.R']) {
  const d = boneDir(bn); if (!d) continue;
  const side = bn.endsWith('.L') ? 1 : -1;
  const spread = Math.atan2(side * d[0], -d[1]); // 偏离竖直向外的角度
  if (spread > 0.01) LEG_FIX[bn] = qz(-side * spread);
}

// ---- 3D 最短弧修正：把每个映射骨 rest 朝向转到 T-pose 目标方向 ----
function qarc(a, b) { // a->b shortest arc quaternion
  const d = a[0]*b[0] + a[1]*b[1] + a[2]*b[2];
  if (d > 0.99999) return [0, 0, 0, 1];
  const c = [a[1]*b[2] - a[2]*b[1], a[2]*b[0] - a[0]*b[2], a[0]*b[1] - a[1]*b[0]];
  const n = Math.hypot(c[0], c[1], c[2]) || 1e-9;
  const ang = Math.min(Math.PI, Math.acos(Math.max(-1, Math.min(1, d))));
  const s2 = Math.sin(ang / 2);
  return qnorm([c[0]/n*s2, c[1]/n*s2, c[2]/n*s2, Math.cos(ang / 2)]);
}
const FIX3 = {};
const TARGET = {
  Spine: [0,1,0], Chest: [0,1,0], UpperChest: [0,1,0], Neck: [0,1,0],
  Shoulder: [1,0,0], UpperArm: [1,0,0], LowerArm: [1,0,0], Hand: [1,0,0],
  UpperLeg: [0,-1,0], LowerLeg: [0,-1,0], Foot: [0,0,1],
};
for (const [bn, tgt] of Object.entries(TARGET)) {
  for (const side of ['.L', '.R']) {
    if (bn === 'Spine' || bn === 'Chest' || bn === 'UpperChest' || bn === 'Neck') {
      if (side === '.R') continue;
      var nm = bn, tg = tgt;
    } else {
      var nm = bn + side, tg = bn.endsWith('Leg')||bn==='Foot' ? tgt : (side === '.L' ? tgt : [-tgt[0], tgt[1], tgt[2]]);
    }
    const i = ourName[nm]; if (i === undefined) continue;
    const dir = qrotv(restGlobal(i), [0,1,0]);
    const L = Math.hypot(dir[0], dir[1], dir[2]) || 1;
    const q = qarc([dir[0]/L, dir[1]/L, dir[2]/L], tg);
    const ang = Math.atan2(Math.hypot(q[0],q[1],q[2]), q[3]) * 2;
    if (ang > 0.02) FIX3[nm] = q;
  }
}
console.log('FIX3', Object.fromEntries(Object.entries(FIX3).map(([k,v]) => [k, +(Math.atan2(Math.hypot(v[0],v[1],v[2]), v[3])*2*180/Math.PI).toFixed(0)])));
console.log('auto ARM_FIX', Object.fromEntries(Object.entries(ARM_FIX).map(([k,v]) => [k, +(Math.atan2(v[2],v[3])*2).toFixed(1)])), 'LEG', Object.fromEntries(Object.entries(LEG_FIX).map(([k,v]) => [k, +(Math.atan2(v[2],v[3])*2).toFixed(1)])));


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
  const _hbExt = (v.j.extensions && v.j.extensions.VRMC_vrm_animation && v.j.extensions.VRMC_vrm_animation.humanoid && v.j.extensions.VRMC_vrm_animation.humanoid.humanBones) || {};
  const vHB = {}; for (const [k, o] of Object.entries(_hbExt)) { if (o && o.node !== undefined) vHB[k] = o.node; }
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
      const vi = (vHB[hb] !== undefined) ? vHB[hb] : vName.indexOf(hb);
      if (vi < 0) continue;
      const _fx = FIX3[ourBoneName];
      let gq = _fx ? qnorm(qmul(qmul(vGlobal(vi, k, gCache), _fx), restGlobal(oi))) : qnorm(qmul(vGlobal(vi, k, gCache), restGlobal(oi)));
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

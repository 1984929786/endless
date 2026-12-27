// 把 VRMA（开源 VRM 动画）重定向到我们的骨架：用 rest 差分把 VRMA 旋转转成我们骨骼的 local 旋转，写回 GLB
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
// quat [x,y,z,w]
const qmul = (a, b) => [
  a[3]*b[0]+a[0]*b[3]+a[1]*b[2]-a[2]*b[1],
  a[3]*b[1]-a[0]*b[2]+a[1]*b[3]+a[2]*b[0],
  a[3]*b[2]+a[0]*b[1]-a[1]*b[0]+a[2]*b[3],
  a[3]*b[3]-a[0]*b[0]-a[1]*b[1]-a[2]*b[2],
];
const qinv = (q) => [-q[0], -q[1], -q[2], q[3]];
const qnorm = (q) => { const l = Math.hypot(q[0], q[1], q[2], q[3]) || 1; return q.map(v => v / l); };
const qid = [0, 0, 0, 1];

// VRMA humanoid 名字 → 我们骨架的节点名
const MAP = {
  'hips': 'Hips', 'spine': 'Spine', 'chest': 'Chest', 'neck': 'Neck', 'head': 'Head',
  'leftShoulder': 'Shoulder.L', 'leftUpperArm': 'UpperArm.L', 'leftLowerArm': 'LowerArm.L', 'leftHand': 'Hand.L',
  'rightShoulder': 'Shoulder.R', 'rightUpperArm': 'UpperArm.R', 'rightLowerArm': 'LowerArm.R', 'rightHand': 'Hand.R',
  'leftUpperLeg': 'UpperLeg.L', 'leftLowerLeg': 'LowerLeg.L', 'leftFoot': 'Foot.L',
  'rightUpperLeg': 'UpperLeg.R', 'rightLowerLeg': 'LowerLeg.R', 'rightFoot': 'Foot.R',
};
// 动画文件名 → 我们的 clip 名
const NAMES = {
  'anim_waving': 'waving', 'anim_thankful': 'thankful', 'anim_clapping': 'clapping',
  'anim_hand_raise': 'hand_raise', 'anim_head_shake': 'head_shake', 'anim_bashful': 'bashful',
  'anim_weight_shift': 'weight_shift', 'anim_shrug': 'shrug', 'anim_hard_nod': 'hard_nod',
  'anim_cute_think': 'cute_think', 'anim_excited': 'excited',
};

const base = parseGLB(process.argv[2]);
const vrmaDir = process.argv[3];
const outPath = process.argv[4];

// 我们节点的名字→index & rest rotation
const ourNode = {};
for (let i = 0; i < base.j.nodes.length; i++) {
  const n = base.j.nodes[i];
  if (n.name) ourNode[n.name] = { idx: i, rest: n.rotation ? n.rotation.slice() : qid };
}

// 追加数据到 base.bin
let binParts = [base.bin];
let binLen = base.bin.length;
const pad4 = n => (4 - (n % 4)) % 4;
function appendBuf(buf, target) {
  const p = pad4(binLen); if (p) { binParts.push(Buffer.alloc(p)); binLen += p; }
  const off = binLen;
  binParts.push(buf); binLen += buf.length;
  base.j.bufferViews.push({ buffer: 0, byteOffset: off, byteLength: buf.length, ...(target ? { target } : {}) });
  return base.j.bufferViews.length - 1;
}
function addAccessor(arr, type, ncomp, minmax) {
  const buf = Buffer.alloc(arr.length * 4);
  for (let i = 0; i < arr.length; i++) buf.writeFloatLE(arr[i], i * 4);
  const bvi = appendBuf(buf);
  const a = { bufferView: bvi, componentType: 5126, count: arr.length / ncomp, type };
  if (minmax) { const mn = [Infinity, Infinity, Infinity, Infinity], mx = [-Infinity, -Infinity, -Infinity, -Infinity]; for (let i = 0; i < arr.length; i++) { if (arr[i] < mn[i % ncomp]) mn[i % ncomp] = arr[i]; if (arr[i] > mx[i % ncomp]) mx[i % ncomp] = arr[i]; } a.min = mn.slice(0, ncomp); a.max = mx.slice(0, ncomp); }
  base.j.accessors.push(a);
  return base.j.accessors.length - 1;
}

const animations = [];
const files = fs.readdirSync(vrmaDir).filter(f => f.endsWith('.vrma')).sort();
for (const f of files) {
  const stem = f.replace(/\.vrma$/, '');
  if (!NAMES[stem]) continue;
  const v = parseGLB(vrmaDir + '/' + f);
  const anim = (v.j.animations || [])[0];
  if (!anim) continue;
  const vnodes = v.j.nodes;
  const channels = [], samplers = [];
  for (const ch of anim.channels) {
    if (ch.target.path !== 'rotation') continue;
    const vn = vnodes[ch.target.node];
    const targetName = MAP[vn.name];
    if (!targetName) continue;
    const tn = ourNode[targetName];
    if (!tn) continue;
    const samp = anim.samplers[ch.sampler];
    const times = readAcc(v, samp.input);
    const quats = readAcc(v, samp.output);
    const restAnim = vn.rotation ? vn.rotation.slice() : qid;
    const invRest = qinv(qnorm(restAnim));
    const restOurs = qnorm(tn.rest);
    const out = [];
    for (let i = 0; i < quats.count; i++) {
      const k = qnorm(quats.out.slice(i * 4, i * 4 + 4));
      let d = qnorm(qmul(invRest, k));
      let q = qnorm(qmul(restOurs, d));
      // 保持半球连续（相对上一帧）
      if (i > 0) { const prev = out.slice((i - 1) * 4, i * 4); if (q[0]*prev[0]+q[1]*prev[1]+q[2]*prev[2]+q[3]*prev[3] < 0) q = q.map(x => -x); }
      out.push(...q);
    }
    const inAcc = addAccessor(Array.from(times.out), 'SCALAR', 1, true);
    const outAcc = addAccessor(out, 'VEC4', 4, false);
    samplers.push({ input: inAcc, output: outAcc, interpolation: 'LINEAR' });
    channels.push({ sampler: samplers.length - 1, target: { node: tn.idx, path: 'rotation' } });
  }
  if (channels.length) {
    animations.push({ name: NAMES[stem], channels, samplers });
    console.log('added', NAMES[stem], 'channels', channels.length);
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

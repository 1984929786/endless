// 重建「转身」：缓入缓出旋转 + 全身沿用待机呼吸（不再只有 Armature 一根轨道）
// 全身轨道从 stand 克隆采样（wrapped），这样转身时身体不是僵住的人台；起止姿态 == 待机，淡入淡出零跳变。
const fs = require('fs');
const [,, IN, OUT] = process.argv;
const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString());
const boff = 20 + jl;
const blen = b.readUInt32LE(boff);
let bin = b.slice(boff + 8, boff + 8 + blen);
const armIdx = j.nodes.findIndex(n => n.name === 'Armature');
if (armIdx < 0) throw new Error('no Armature');
const rest = j.nodes[armIdx].rotation || [0, 0, 0, 1];
const qmul = (a, b2) => [a[3]*b2[0]+a[0]*b2[3]+a[1]*b2[2]-a[2]*b2[1], a[3]*b2[1]-a[0]*b2[2]+a[1]*b2[3]+a[2]*b2[0], a[3]*b2[2]+a[0]*b2[1]-a[1]*b2[0]+a[2]*b2[3], a[3]*b2[3]-a[0]*b2[0]-a[1]*b2[1]-a[2]*b2[2]];
const qy = a => [0, Math.sin(a / 2), 0, Math.cos(a / 2)];
const ease = u => u * u * (3 - 2 * u);
const T1 = 1.1, HOLD = 0.4, T2 = 1.1;
const total = T1 + HOLD + T2;
const FPS = 30;
const times = [], angles = [];
for (let f = 0; f <= Math.round(total * FPS); f++) {
  const t = Math.min(total, f / FPS);
  let a;
  if (t <= T1) a = Math.PI * ease(t / T1);
  else if (t <= T1 + HOLD) a = Math.PI;
  else a = Math.PI + Math.PI * ease(Math.min(1, (t - T1 - HOLD) / T2));
  times.push(t); angles.push(a);
}
const nKeys = times.length;

function readAcc(ai) {
  const a = j.accessors[ai], bv = j.bufferViews[a.bufferView];
  const off = (bv.byteOffset || 0) + (a.byteOffset || 0);
  const n = { SCALAR: 1, VEC3: 3, VEC4: 4, MAT4: 16 }[a.type];
  return { n, count: a.count, data: bin.subarray(off, off + a.count * n * 4) };
}
function sampleVec(acc, t, outN) {
  const { n, count, data } = acc;
  const tAt = i => data.readFloatLE(i * 4);
  let i = 0;
  while (i < count - 1 && tAt(i + 1) <= t) i++;
  const t0 = tAt(i), t1 = i < count - 1 ? tAt(i + 1) : t0 + 1e-6;
  const u = t1 > t0 ? Math.max(0, Math.min(1, (t - t0) / (t1 - t0))) : 0;
  const out = new Array(outN);
  for (let k = 0; k < outN; k++) {
    const v0 = data.readFloatLE((i * n + k) * 4);
    const v1 = i < count - 1 ? data.readFloatLE(((i + 1) * n + k) * 4) : v0;
    out[k] = v0 + (v1 - v0) * u;
  }
  return out;
}
function nlerp(a, bb) { const o = a.map((v, i) => v + (bb[i] - v) * 0); return o; }

const stand = (j.animations || []).find(a => a.name === 'stand');
if (!stand) throw new Error('no stand anim');
const standDur = (() => { let d = 0; for (const s of stand.samplers) { const acc = readAcc(s.input); d = Math.max(d, acc.data.readFloatLE((acc.count - 1) * 4)); } return d; })();

// 新时间轴 accessor
function pad4(n) { return (4 - (n % 4)) % 4; }
function pushBuf(buf) {
  const p = pad4(bin.length);
  if (p) bin = Buffer.concat([bin, Buffer.alloc(p)]);
  const off = bin.length;
  bin = Buffer.concat([bin, buf]);
  j.bufferViews.push({ buffer: 0, byteOffset: off, byteLength: buf.length });
  return j.bufferViews.length - 1;
}
function addAcc(arr, type, ncomp, minmax) {
  const buf = Buffer.alloc(arr.length * 4);
  arr.forEach((v, i) => buf.writeFloatLE(v, i * 4));
  const bv = pushBuf(buf);
  const a = { bufferView: bv, componentType: 5126, count: arr.length / ncomp, type };
  if (minmax) { const mn = [], mx = []; for (let k = 0; k < ncomp; k++) { const col = arr.filter((_, i) => i % ncomp === k); mn.push(Math.min(...col)); mx.push(Math.max(...col)); } a.min = mn; a.max = mx; }
  j.accessors.push(a);
  return j.accessors.length - 1;
}
const timeAcc = addAcc(times, 'SCALAR', 1, true);
const channels = [], samplers = [];
function addChannel(node, path, values, ncomp) {
  const acc = addAcc(values, ncomp === 4 ? 'VEC4' : 'VEC3', ncomp, false);
  samplers.push({ input: timeAcc, output: acc, interpolation: 'LINEAR' });
  channels.push({ sampler: samplers.length - 1, target: { node, path } });
}
// 1) 全身：克隆 stand 的每条通道，按 turn 时间采样（循环包裹）
for (const ch of stand.channels) {
  const s = stand.samplers[ch.sampler];
  const src = readAcc(s.output);
  const ncomp = src.n;
  const vals = [];
  for (const t of times) {
    const tt = t % standDur;
    const v = sampleVec(src, tt, ncomp);
    if (ncomp === 4) { // 四元数归一化
      const L = Math.hypot(...v) || 1; for (let k = 0; k < 4; k++) v[k] /= L;
    }
    vals.push(...v);
  }
  addChannel(ch.target.node, ch.target.path, vals, ncomp);
}
// 2) Armature：缓入缓出转体
{
  const vals = [];
  times.forEach((t, i) => { const q = qmul(qy(angles[i]), rest); vals.push(...q); });
  addChannel(armIdx, 'rotation', vals, 4);
}

j.animations = (j.animations || []).filter(a => a.name !== 'turn');
j.animations.push({ name: 'turn', channels, samplers });
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const head = Buffer.alloc(20);
head.write('glTF', 0, 'ascii'); head.writeUInt32LE(2, 4);
head.writeUInt32LE(20 + js.length + 8 + bin.length, 8);
head.writeUInt32LE(js.length, 12); head.write('JSON', 16, 'ascii');
const bh = Buffer.alloc(8); bh.writeUInt32LE(bin.length, 0); bh.write('BIN\0', 4, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([head, js, bh, bin]));
console.log('wrote', OUT, 'turn channels', channels.length, 'keys', nKeys, 'total', total.toFixed(2));

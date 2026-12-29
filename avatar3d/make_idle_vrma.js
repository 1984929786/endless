// 生成「自然站姿」待机 VRMA：anim_stand.vrma
// 以 anim_weight_shift.vrma 为模板（保留骨架/humanoid 映射/采样时间），改写所有旋转通道：
//  - 手臂/肩/手/手指等上半身：冻结在 weight_shift 第 0 帧姿势（手臂自然下垂）
//  - 腿/脚：用 FK 解算成「站直、双脚并拢朝前」（模型 T-pose rest 是前后错步的，必须掰回来）
//  - 呼吸：spine/chest/upperChest 加 ±0.6~1° 的慢正弦，neck/head 反向微动（无缝循环）
// 用法: node make_idle_vrma.js <in anim_weight_shift.vrma> <out anim_stand.vrma>
const fs = require('fs');
const [, , IN, OUT] = process.argv;

const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
let binOff = 20 + jl;
while (binOff < b.length) {
  const len = b.readUInt32LE(binOff), type = b.readUInt32LE(binOff + 4);
  if (type === 0x004e4942) { binOff += 8; break; }
  binOff += 8 + len;
}
const bin = Buffer.from(b.slice(binOff));

const hb = j.extensions.VRMC_vrm_animation.humanoid.humanBones;
const nameOf = (ni) => { for (const [k, v] of Object.entries(hb)) if (v.node === ni) return k; return null; };

// ---------- 四元数工具 ----------
function qmul(a, b) { const [ax, ay, az, aw] = a, [bx, by, bz, bw] = b; return [aw * bx + ax * bw + ay * bz - az * by, aw * by - ax * bz + ay * bw + az * bx, aw * bz + ax * by - ay * bx + az * bw, aw * bw - ax * bx - ay * by - az * bz]; }
const DEG = Math.PI / 180;
const qx = (deg) => [Math.sin(deg * DEG / 2), 0, 0, Math.cos(deg * DEG / 2)];
function qnorm(q) { const l = Math.hypot(...q) || 1; return q.map(x => x / l); }

// ---------- 腿部目标姿态（由 tmp/legsolve2.js 解出；T-pose rest 的腿是错步的 + 偏外） ----------
// 站直、膝/踝对称、脚朝前略外八、双脚并拢
const LEG = {
  leftUpperLeg: [0.0567, -0.0041, -0.0069, 0.9984],
  leftLowerLeg: [0.0106, -0.0019, -0.0495, 0.9987],
  leftFoot: [-0.1387, -0.1082, 0.0136, 0.9843],
  leftToes: [0, 0, 0, 1],
  rightUpperLeg: [-0.1415, -0.007, -0.0001, 0.9899],
  rightLowerLeg: [0.0258, -0.0085, 0.07, 0.9972],
  rightFoot: [-0.0372, 0.3002, 0.1227, 0.9452],
  rightToes: [0, 0, 0, 1],
};
// 手臂：由 tmp/armsolve2.js 用 FK 解出 —— 两侧对称、贴身下垂微向前，手落在大腿旁
const ARM = {
  leftUpperArm: [0, -0.0332, -0.6547, 0.7552],
  leftLowerArm: [0.1613, 0.0686, 0.0085, 0.9845],
  leftHand: [0, 0, 0, 1],
  rightUpperArm: [0, 0.0332, 0.6547, 0.7552],
  rightLowerArm: [0.1613, -0.0686, -0.0085, 0.9845],
  rightHand: [0, 0, 0, 1],
};
// 手指：稍微卷起（参考图里手是放松微握，不是张开扇子）
const FINGER = {
  leftIndexProximal: [0, 0, -0.0872, 0.9962],
  leftIndexIntermediate: [0, 0, -0.0523, 0.9986],
  leftIndexDistal: [0, 0, -0.0349, 0.9994],
  rightIndexProximal: [0, 0, 0.0872, 0.9962],
  rightIndexIntermediate: [0, 0, 0.0523, 0.9986],
  rightIndexDistal: [0, 0, 0.0349, 0.9994],
};
// 躯干/头/肩归零（weight_shift 第 0 帧本身是歪的 → 两侧手臂不对称），只保留呼吸
const ZERO = new Set(['spine', 'chest', 'upperChest', 'neck', 'head', 'leftShoulder', 'rightShoulder']);
// 呼吸：通道名 → [幅度(度), 相位符号]（在 q0 之后叠加 Rx）
const BREATH = { spine: 0.6, chest: 1.0, upperChest: 0.6, neck: -0.4, head: -0.5 };

function accInfo(i) {
  const a = j.accessors[i], bv = j.bufferViews[a.bufferView];
  const n = { SCALAR: 1, VEC3: 3, VEC4: 4 }[a.type];
  return { off: (bv.byteOffset || 0) + (a.byteOffset || 0), count: a.count, n };
}
const anim = j.animations[0];
let changed = 0;
for (const ch of anim.channels) {
  const nm = nameOf(ch.target.node);
  const smp = anim.samplers[ch.sampler];
  const inp = accInfo(smp.input), out = accInfo(smp.output);
  const times = [];
  for (let k = 0; k < inp.count; k++) times.push(bin.readFloatLE(inp.off + k * 4));
  const T = times[times.length - 1] || 1;
  const getQ0 = () => [0, 1, 2, 3].map(c => bin.readFloatLE(out.off + c * 4));
  if (ch.target.path === 'translation') {
    // 保持 first frame 常量（原采样基本恒定）
    const v0 = [0, 1, 2].map(c => bin.readFloatLE(out.off + c * 4));
    for (let k = 0; k < out.count; k++) for (let c = 0; c < 3; c++) bin.writeFloatLE(v0[c], out.off + (k * 3 + c) * 4);
    continue;
  }
  if (ch.target.path !== 'rotation' || !nm) continue;
  const q0 = getQ0();
  let fn;
  if (LEG[nm]) {
    const q = LEG[nm]; fn = () => q;
  } else if (ARM[nm]) {
    const q = ARM[nm]; fn = () => q;
  } else if (FINGER[nm]) {
    const q = FINGER[nm]; fn = () => q;
  } else if (nm === 'hips') {
    fn = () => [0, 0, 0, 1];
  } else if (BREATH[nm] !== undefined) {
    const amp = BREATH[nm];
    fn = (t) => qx(amp * Math.sin(2 * Math.PI * t / T));
  } else if (ZERO.has(nm)) {
    fn = () => [0, 0, 0, 1];
  } else {
    fn = () => q0; // 其余（手指等）冻结在第 0 帧
  }
  for (let k = 0; k < out.count; k++) {
    const q = fn(times[k]);
    for (let c = 0; c < 4; c++) bin.writeFloatLE(q[c], out.off + (k * 4 + c) * 4);
  }
  changed++;
}
console.log('channels patched', changed);
fs.writeFileSync(OUT, Buffer.concat([b.slice(0, binOff), bin]));
console.log('wrote', OUT, fs.statSync(OUT).size);

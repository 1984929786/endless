// 把「自然站姿」的下半身（髋/腿/脚）套到任意 VRMA 动作上，只保留动作的上半身。
// 用途：点头/摇头/鞠躬/拍手这些 clip 自带奇葩腿姿，套到本模型上会变怪；钉住站姿后动作都站在自然站姿上。
// 用法: node stand_compose.js <stand.vrma> <src.vrma> <out.vrma>
const fs = require('fs');
const [, , STAND, SRC, OUT] = process.argv;

const LEG = ['leftUpperLeg', 'leftLowerLeg', 'leftFoot', 'leftToes', 'rightUpperLeg', 'rightLowerLeg', 'rightFoot', 'rightToes'];
// 手指放松微握（与 anim_stand 一致；单链手指权重）
const FINGER = {
  leftIndexProximal: [0, 0, -0.1564, 0.9877],
  leftIndexIntermediate: [0, 0, -0.1045, 0.9945],
  leftIndexDistal: [0, 0, -0.0698, 0.9976],
  rightIndexProximal: [0, 0, 0.1564, 0.9877],
  rightIndexIntermediate: [0, 0, 0.1045, 0.9945],
  rightIndexDistal: [0, 0, 0.0698, 0.9976],
};

function readGLB(file) {
  const b = fs.readFileSync(file);
  const jl = b.readUInt32LE(12);
  const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
  let off = 20 + jl;
  while (off < b.length) {
    const len = b.readUInt32LE(off), type = b.readUInt32LE(off + 4);
    if (type === 0x004e4942) { off += 8; break; }
    off += 8 + len;
  }
  return { b, j, binOff: off, bin: Buffer.from(b.slice(off)) };
}
function accInfo(j, bin, i) {
  const a = j.accessors[i], bv = j.bufferViews[a.bufferView];
  const n = { SCALAR: 1, VEC3: 3, VEC4: 4 }[a.type];
  return { off: (bv.byteOffset || 0) + (a.byteOffset || 0), count: a.count, n };
}
function nameOf(j, ni) {
  const hb = j.extensions.VRMC_vrm_animation.humanoid.humanBones;
  for (const [k, v] of Object.entries(hb)) if (v.node === ni) return k;
  return null;
}

const S = readGLB(STAND);
const standQ = {}, standT = {};
for (const ch of S.j.animations[0].channels) {
  const nm = nameOf(S.j, ch.target.node);
  if (!nm) continue;
  const info = accInfo(S.j, S.bin, S.j.animations[0].samplers[ch.sampler].output);
  if (ch.target.path === 'rotation' && LEG.includes(nm)) {
    const k = Math.floor(info.count / 2);
    standQ[nm] = [0, 1, 2, 3].map(c => S.bin.readFloatLE(info.off + (k * 4 + c) * 4));
  }
  if (ch.target.path === 'translation' && nm === 'hips') {
    standT.hips = [0, 1, 2].map(c => S.bin.readFloatLE(info.off + c * 4));
  }
}

const R = readGLB(SRC);
let patched = 0;
for (const ch of R.j.animations[0].channels) {
  const nm = nameOf(R.j, ch.target.node);
  const info = accInfo(R.j, R.bin, R.j.animations[0].samplers[ch.sampler].output);
  if (ch.target.path === 'rotation' && nm && LEG.includes(nm) && standQ[nm]) {
    for (let k = 0; k < info.count; k++) for (let c = 0; c < 4; c++) R.bin.writeFloatLE(standQ[nm][c], info.off + (k * 4 + c) * 4);
    patched++;
  } else if (ch.target.path === 'rotation' && nm && FINGER[nm]) {
    const f = FINGER[nm];
    for (let k = 0; k < info.count; k++) for (let c = 0; c < 4; c++) R.bin.writeFloatLE(f[c], info.off + (k * 4 + c) * 4);
    patched++;
  } else if (ch.target.path === 'rotation' && nm === 'hips') {
    for (let k = 0; k < info.count; k++) { R.bin.writeFloatLE(0, info.off + k * 16); R.bin.writeFloatLE(0, info.off + k * 16 + 4); R.bin.writeFloatLE(0, info.off + k * 16 + 8); R.bin.writeFloatLE(1, info.off + k * 16 + 12); }
    patched++;
  } else if (ch.target.path === 'translation' && nm === 'hips' && standT.hips) {
    for (let k = 0; k < info.count; k++) for (let c = 0; c < 3; c++) R.bin.writeFloatLE(standT.hips[c], info.off + (k * 3 + c) * 4);
    patched++;
  }
}
fs.writeFileSync(OUT, Buffer.concat([R.b.slice(0, R.binOff), R.bin]));
console.log('stand_compose', SRC, '->', OUT, 'channels patched', patched);

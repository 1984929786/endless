// 给已绑骨 GLB 加 VRMC_vrm 1.0 扩展 → 变成 VRM，让 three-vrm(-animation) 的原生重定向可用。
// 用法: node make_vrm.js in_rigged.glb out.vrm
const fs = require('fs');
const [, , IN, OUT] = process.argv;
const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
const bin = b.slice(20 + jl); // 含 8 字节头 + bin

const byName = {};
j.nodes.forEach((n, i) => { if (n.name) byName[n.name] = i; });
const HB = {
  hips: 'Hips', spine: 'Spine', chest: 'Chest', upperChest: 'UpperChest', neck: 'Neck', head: 'Head',
  leftShoulder: 'Shoulder.L', leftUpperArm: 'UpperArm.L', leftLowerArm: 'LowerArm.L', leftHand: 'Hand.L',
  rightShoulder: 'Shoulder.R', rightUpperArm: 'UpperArm.R', rightLowerArm: 'LowerArm.R', rightHand: 'Hand.R',
  leftUpperLeg: 'UpperLeg.L', leftLowerLeg: 'LowerLeg.L', leftFoot: 'Foot.L', leftToes: 'Toe.L',
  rightUpperLeg: 'UpperLeg.R', rightLowerLeg: 'LowerLeg.R', rightFoot: 'Foot.R', rightToes: 'Toe.R',
  // UniRig 每只手只给了一条 3 节指骨链（bone_10-12 / 17-19，权重覆盖整排手指）→ 映射成食指链，
  // VRMA 的食指通道就会带动整排手指（不然手一直是平板，动作像假人）
  leftIndexProximal: 'bone_10', leftIndexIntermediate: 'bone_11', leftIndexDistal: 'bone_12',
  rightIndexProximal: 'bone_17', rightIndexIntermediate: 'bone_18', rightIndexDistal: 'bone_19',
};
if (byName['Hand.L'] !== undefined && byName['bone_23'] !== undefined) {
  // 本模型 UniRig 只给 3 根独立指骨（不是链），当成 index 链会把手指扭开花 → 不映射手指，手保持建模姿势
  delete HB.leftIndexProximal; delete HB.leftIndexIntermediate; delete HB.leftIndexDistal;
  delete HB.rightIndexProximal; delete HB.rightIndexIntermediate; delete HB.rightIndexDistal;
} else if (byName['bone_25'] !== undefined) { // 34 骨版（20261229 新模型）：两条链/手（拇指 10-12/20-22 + 四指 13-15/23-25）
  HB.leftIndexProximal = 'bone_13'; HB.leftIndexIntermediate = 'bone_14'; HB.leftIndexDistal = 'bone_15';
  HB.rightIndexProximal = 'bone_23'; HB.rightIndexIntermediate = 'bone_24'; HB.rightIndexDistal = 'bone_25';
  HB.leftThumbMetacarpal = 'bone_10'; HB.leftThumbProximal = 'bone_11'; HB.leftThumbDistal = 'bone_12';
  HB.rightThumbMetacarpal = 'bone_20'; HB.rightThumbProximal = 'bone_21'; HB.rightThumbDistal = 'bone_22';
}
const humanBones = {};
const OPTIONAL = new Set(['neck']);
for (const [k, nm] of Object.entries(HB)) {
  if (byName[nm] === undefined) { if (OPTIONAL.has(k)) { console.warn('skip optional', k, nm); delete HB[k]; continue; } console.error('MISSING bone', nm); process.exit(1); }
  humanBones[k] = { node: byName[nm] };
}
j.extensionsUsed = Array.from(new Set([...(j.extensionsUsed || []), 'VRMC_vrm']));
j.extensions = j.extensions || {};
j.extensions.VRMC_vrm = {
  specVersion: '1.0',
  meta: {
    name: 'xundao-real',
    version: '1.0',
    authors: ['xundao'],
    licenseUrl: 'https://vrm.dev/licenses/1.0/',
    avatarPermission: 'onlyAuthor',
    allowExcessivelyViolentUsage: false,
    allowExcessivelySexualUsage: false,
    commercialUsage: 'personalNonProfit',
    allowPoliticalOrReligiousUsage: false,
    allowAntisocialOrHateUsage: false,
    creditNotation: 'required',
    allowRedistribution: false,
    modification: 'prohibited',
  },
  humanoid: { humanBones },
};
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const header = Buffer.alloc(20);
header.write('glTF', 0, 'ascii'); header.writeUInt32LE(2, 4);
header.writeUInt32LE(20 + js.length + bin.length, 8);
header.writeUInt32LE(js.length, 12); header.write('JSON', 16, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([header, js, bin]));
console.log('wrote', OUT, fs.statSync(OUT).size, 'bones', Object.keys(humanBones).length);

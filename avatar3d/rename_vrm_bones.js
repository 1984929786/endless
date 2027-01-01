// UniRig 的 bone_0..N → VRM 标准骨名（28 骨版映射，跟 apply_rig.py RENAME 一致）
// 用法: node rename_vrm_bones.js in.glb out.glb
const fs = require('fs');
const [, , IN, OUT] = process.argv;
const MAP = {
  bone_0: 'Hips', bone_1: 'Spine', bone_2: 'Chest', bone_3: 'UpperChest', bone_4: 'Neck', bone_5: 'Head',
  bone_6: 'Shoulder.L', bone_7: 'UpperArm.L', bone_8: 'LowerArm.L', bone_9: 'Hand.L',
  bone_13: 'Shoulder.R', bone_14: 'UpperArm.R', bone_15: 'LowerArm.R', bone_16: 'Hand.R',
  bone_20: 'UpperLeg.L', bone_21: 'LowerLeg.L', bone_22: 'Foot.L', bone_23: 'Toe.L',
  bone_24: 'UpperLeg.R', bone_25: 'LowerLeg.R', bone_26: 'Foot.R', bone_27: 'Toe.R',
};
const b = fs.readFileSync(IN);
const jl = b.readUInt32LE(12);
const j = JSON.parse(b.slice(20, 20 + jl).toString('utf8'));
const rest = b.slice(20 + jl);
let renamed = 0;
for (const n of j.nodes || []) {
  if (n.name && MAP[n.name]) { n.name = MAP[n.name]; renamed++; }
}
console.log('renamed', renamed, 'of', Object.keys(MAP).length);
let js = Buffer.from(JSON.stringify(j), 'utf8');
if (js.length % 4) js = Buffer.concat([js, Buffer.alloc(4 - (js.length % 4), 0x20)]);
const head = Buffer.alloc(20);
head.write('glTF', 0, 'ascii');
head.writeUInt32LE(2, 4);
head.writeUInt32LE(20 + js.length + rest.length, 8);
head.writeUInt32LE(js.length, 12);
head.write('JSON', 16, 'ascii');
fs.writeFileSync(OUT, Buffer.concat([head, js, rest]));
console.log('wrote', OUT, 20 + js.length + rest.length);

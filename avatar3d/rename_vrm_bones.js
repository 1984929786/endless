// UniRig 输出 bone_N → VRM 标准骨名（按几何位置判定的映射，2027-01-01 qq 模型 28 骨版）
// 布局：0 hips → 9 spine → 10 chest → 11 upperChest → 26 neck → 27 head
//       left(+X): leg 1,2,3,4 / arm 19,20,21,22 / fingers 23,24,25
//       right(−X): leg 5,6,7,8 / arm 12,13,14,15 / fingers 16,17,18
// 用法: node rename_vrm_bones.js in.glb out.glb
const fs = require('fs');
const [, , IN, OUT] = process.argv;
const MAP = {
  bone_0: 'Hips', bone_9: 'Spine', bone_10: 'Chest', bone_11: 'UpperChest', bone_26: 'Head', bone_27: 'HeadTop',
  bone_19: 'Shoulder.L', bone_20: 'UpperArm.L', bone_21: 'LowerArm.L', bone_22: 'Hand.L',
  bone_12: 'Shoulder.R', bone_13: 'UpperArm.R', bone_14: 'LowerArm.R', bone_15: 'Hand.R',
  bone_1: 'UpperLeg.L', bone_2: 'LowerLeg.L', bone_3: 'Foot.L', bone_4: 'Toe.L',
  bone_5: 'UpperLeg.R', bone_6: 'LowerLeg.R', bone_7: 'Foot.R', bone_8: 'Toe.R',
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

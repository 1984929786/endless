// meshopt 压缩（带完整错误栈，便于定位 CLI 只打印一句 message 的问题）
// 用法: node meshopt_dbg.mjs in.glb out.glb [level=medium]
import { NodeIO } from '@gltf-transform/core';
import { ALL_EXTENSIONS } from '@gltf-transform/extensions';
import { meshopt } from '@gltf-transform/functions';
import { MeshoptEncoder, MeshoptDecoder, MeshoptSimplifier } from 'meshoptimizer';
import fs from 'fs';

const [,, IN, OUT, LEVEL = 'medium'] = process.argv;
await MeshoptEncoder.ready;
const io = new NodeIO()
  .registerExtensions(ALL_EXTENSIONS)
  .registerDependencies({
    'meshopt.decoder': MeshoptDecoder,
    'meshopt.encoder': MeshoptEncoder,
    'meshopt.simplifier': MeshoptSimplifier,
  });
console.log('reading', IN);
const doc = await io.read(IN);
console.log('root', doc.getRoot().listMeshes().length, 'meshes,', doc.getRoot().listAnimations().length, 'anims');
try {
  await doc.transform(meshopt({ encoder: MeshoptEncoder, level: LEVEL }));
  console.log('transform ok; writing');
  await io.write(OUT, doc);
  console.log('wrote', OUT, fs.statSync(OUT).size);
} catch (e) {
  console.error('STACK:\n' + (e && e.stack || e));
  process.exit(1);
}

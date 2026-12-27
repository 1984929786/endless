"""把模型1的头发（网格+贴图）搬到模型2（A-pose 带手指）上。
用法: blender -b -P merge_hair.py -- model1_4k.glb hair_mask.json model2.glb out.glb
"""
import bpy, sys, json
from mathutils import Vector

argv = sys.argv[sys.argv.index('--') + 1:]
M1, MASK, M2, OUT = argv[0], argv[1], argv[2], argv[3]
MASK2 = argv[4] if len(argv) > 4 else None

mask_data = json.load(open(MASK))
mask = mask_data['mask']
print('mask len', len(mask))

bpy.ops.wm.read_factory_settings(use_empty=True)
# 先导入 model2 (A-pose, 我们的目标身体)
bpy.ops.import_scene.gltf(filepath=M2)
bpy.context.view_layer.update()
objs2 = [o for o in bpy.context.scene.objects if o.type == 'MESH']
m2 = max(objs2, key=lambda o: len(o.data.vertices))
print('m2 verts', len(m2.data.vertices))

# 若给了 mask2：先删掉模型2自己的头发面（只保留模型1的发型）
if MASK2:
    mask2 = json.load(open(MASK2))['mask']
    import bmesh as _bm2
    me2 = m2.data
    bm2 = _bm2.new(); bm2.from_mesh(me2)
    bm2.verts.ensure_lookup_table()
    keep2 = set(i for i, v in enumerate(mask2) if v)
    # 只删头部以下的旧头发（z< 0.78 高度处），保留头顶那层作头皮，避免前额露洞
    zs2 = [v.co.z for v in me2.vertices]
    zlo2, zhi2 = min(zs2), max(zs2)
    H2 = zhi2 - zlo2
    delf2 = [f for f in bm2.faces if sum(1 for v in f.verts if v.index in keep2) >= 3 and ((f.calc_center_median().z - zlo2) / H2) < 0.78]
    print('m2 faces total', len(bm2.faces), 'hair faces del', len(delf2))
    _bm2.ops.delete(bm2, geom=delf2, context='FACES')
    bm2.to_mesh(me2); bm2.free()
    me2.update()
    print('m2 verts after hair delete', len(me2.vertices), 'faces', len(me2.polygons))

# 导入 model1
before = set(bpy.context.scene.objects)
bpy.ops.import_scene.gltf(filepath=M1)
bpy.context.view_layer.update()
new_objs = [o for o in bpy.context.scene.objects if o not in before]
objs1 = [o for o in new_objs if o.type == 'MESH']
m1 = max(objs1, key=lambda o: len(o.data.vertices))
print('m1 verts', len(m1.data.vertices))

# 用 mask 删掉非头发面
import bmesh
me = m1.data
bm = bmesh.new(); bm.from_mesh(me)
bm.verts.ensure_lookup_table()
keep = set(i for i, v in enumerate(mask) if v)
delf = [f for f in bm.faces if sum(1 for v in f.verts if v.index in keep) < 3]
print('faces total', len(bm.faces), 'del', len(delf))
bmesh.ops.delete(bm, geom=delf, context='FACES')
bm.to_mesh(me); bm.free()
me.update()
print('hair verts left', len(me.vertices), 'faces', len(me.polygons))

# 删掉 model1 的其他物体（空节点）
for o in new_objs:
    if o is not m1:
        bpy.data.objects.remove(o, do_unlink=True)

# 应用变换（把 import 带来的旋转/缩放归零）
bpy.ops.object.select_all(action='DESELECT')
m1.select_set(True)
bpy.context.view_layer.objects.active = m1
bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
bpy.context.view_layer.update()

# 检查 bbox 是否对齐
def bbox(o):
    vs = [o.matrix_world @ v.co for v in o.data.vertices]
    return (min(v.x for v in vs), min(v.y for v in vs), min(v.z for v in vs)), (max(v.x for v in vs), max(v.y for v in vs), max(v.z for v in vs))
print('m1 hair bbox', bbox(m1))
print('m2 bbox', bbox(m2))

# 合并
bpy.ops.object.select_all(action='DESELECT')
m1.select_set(True)
m2.select_set(True)
bpy.context.view_layer.objects.active = m2
bpy.ops.object.join()
print('joined; verts', len(m2.data.vertices), 'mats', len(m2.data.materials))

bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', export_animations=False)
print('exported', OUT)

"""把模型1的头发（网格+贴图）搬到模型2上，并删掉模型2自己的头发；
模型2背面因删发留下的洞，用模型1同位置的衣服补上。
用法: blender -b -P merge_hair.py -- model1_4k.glb hair_mask.json model2.glb out.glb [hair_mask2.json]
"""
import bpy, sys, json, bmesh
from mathutils import Vector

argv = sys.argv[sys.argv.index('--') + 1:]
M1, MASK, M2, OUT = argv[0], argv[1], argv[2], argv[3]
MASK2 = argv[4] if len(argv) > 4 else None

def apply_xf(o):
    bpy.ops.object.select_all(action='DESELECT')
    o.select_set(True)
    bpy.context.view_layer.objects.active = o
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
    bpy.context.view_layer.update()

def bbox(o):
    vs = [o.matrix_world @ v.co for v in o.data.vertices]
    return (min(v.x for v in vs), min(v.y for v in vs), min(v.z for v in vs)), (max(v.x for v in vs), max(v.y for v in vs), max(v.z for v in vs))

bpy.ops.wm.read_factory_settings(use_empty=True)

# ---- 模型2 (A-pose 身体) ----
bpy.ops.import_scene.gltf(filepath=M2)
bpy.context.view_layer.update()
m2 = max([o for o in bpy.context.scene.objects if o.type == 'MESH'], key=lambda o: len(o.data.vertices))
apply_xf(m2)
print('m2 verts', len(m2.data.vertices), 'bbox', bbox(m2))

HOLE_PTS = []
if MASK2:
    mask2 = json.load(open(MASK2))['mask']
    me2 = m2.data
    bm2 = bmesh.new(); bm2.from_mesh(me2)
    bm2.verts.ensure_lookup_table()
    keep2 = set(i for i, v in enumerate(mask2) if v)
    zs = [v.co.z for v in me2.vertices]
    zlo, zhi = min(zs), max(zs)
    HH = zhi - zlo
    ys = [v.co.y for v in me2.vertices]
    yy0, yy1 = min(ys), max(ys)
    ythr = yy1 - (yy1 - yy0) * 0.42
    delf2 = [f for f in bm2.faces
             if sum(1 for v in f.verts if v.index in keep2) >= 3
             and (((f.calc_center_median().z - zlo) / HH) < 0.80 or f.calc_center_median().y > ythr)]
    print('ythr', ythr, 'm2 faces', len(bm2.faces), 'hair del', len(delf2))
    bmesh.ops.delete(bm2, geom=delf2, context='FACES')
    # 背面洞边界点（只取背部肩胛区：|x| 小、y 正、z 0.42-0.80H）
    for e in bm2.edges:
        if e.is_boundary:
            m = (e.verts[0].co + e.verts[1].co) * 0.5
            zf = (m.z - zlo) / HH
            if m.y > 0.05 and 0.42 < zf < 0.80 and abs(m.x) < 0.11 * HH:
                HOLE_PTS.append(m.copy())
    print('hole boundary pts', len(HOLE_PTS))
    bm2.to_mesh(me2); bm2.free()
    me2.update()
    print('m2 after del verts', len(me2.vertices), 'faces', len(me2.polygons))

# ---- 模型1 → 头发 + 洞附近的衣服 ----
before = set(bpy.context.scene.objects)
bpy.ops.import_scene.gltf(filepath=M1)
bpy.context.view_layer.update()
new_objs = [o for o in bpy.context.scene.objects if o not in before]
m1 = max([o for o in new_objs if o.type == 'MESH'], key=lambda o: len(o.data.vertices))
apply_xf(m1)
mask1 = json.load(open(MASK))['mask']
me1 = m1.data

# 洞点空间网格（给补衣服用）
CELL = 0.5
grid = {}
for p in HOLE_PTS:
    k = (round(p.x / CELL), round(p.y / CELL), round(p.z / CELL))
    grid.setdefault(k, []).append(p)
THR2 = (0.055 * (max(v.co.z for v in me1.vertices) - min(v.co.z for v in me1.vertices))) ** 2

def near_hole(c):
    kx, ky, kz = round(c.x / CELL), round(c.y / CELL), round(c.z / CELL)
    for dx in (-1, 0, 1):
        for dy in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for p in grid.get((kx + dx, ky + dy, kz + dz), ()):
                    if (c - p).length_squared < THR2:
                        return True
    return False

bm1 = bmesh.new(); bm1.from_mesh(me1)
bm1.verts.ensure_lookup_table()
keep1 = set(i for i, v in enumerate(mask1) if v)

def _keep(f):
    vh = sum(1 for v in f.verts if v.index in keep1)
    if vh >= 3:
        return True
    if vh == 0 and HOLE_PTS:
        c = f.calc_center_median()
        # 补洞：只取模型1 背部肩胛两侧布片（|x| 0.22~0.95, z 4.2~6.6, y>0.05，8-scale 单位）
        if c.y > 0.15 and 0.22 < abs(c.x) < 0.88 and 4.35 < c.z < 6.55:
            return True
    return False

delf1 = [f for f in bm1.faces if not _keep(f)]
print('m1 faces', len(bm1.faces), 'del', len(delf1))
bmesh.ops.delete(bm1, geom=delf1, context='FACES')
bm1.to_mesh(me1); bm1.free()
me1.update()
print('m1 kept verts', len(me1.vertices), 'faces', len(me1.polygons), 'bbox', bbox(m1))
for o in new_objs:
    if o is not m1:
        bpy.data.objects.remove(o, do_unlink=True)

# ---- 合并 ----
bpy.ops.object.select_all(action='DESELECT')
m1.select_set(True)
m2.select_set(True)
bpy.context.view_layer.objects.active = m2
bpy.ops.object.join()
print('joined verts', len(m2.data.vertices), 'mats', len(m2.data.materials))
bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', export_animations=False)
print('exported', OUT)

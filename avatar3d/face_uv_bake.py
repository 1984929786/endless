"""Blender headless: 头部重展 UV（独立 4K 贴图）+ 从旧贴图烘焙。

用法: blender -b -P face_uv_bake.py -- in.glb oldtex.webp out.glb [size]

思路：
  1. 头部（z > zmax - 0.16*H）分离成独立对象。
  2. 给它新的一层 UV（smart project，铺满 0-1），新贴图 4096。
  3. 用旧材质（原 UV + 旧贴图）做 EMIT 源，bake 到新 UV/新图。
  4. 换上 Principled + 新图，join 回身体，导出 GLB。
"""
import bpy, sys, math
import numpy as np

argv = sys.argv[sys.argv.index('--') + 1:]
IN, TEX, OUT = argv[0], argv[1], argv[2]
SIZE = int(argv[3]) if len(argv) > 3 else 4096

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=IN)
objs = [o for o in bpy.data.objects if o.type == 'MESH']
print('meshes', len(objs), [len(o.data.polygons) for o in objs])
obj = max(objs, key=lambda o: len(o.data.polygons))
me = obj.data

zs = np.array([v.co.z for v in me.vertices])
zmax, zmin = float(zs.max()), float(zs.min())
H = zmax - zmin
cut = zmax - 0.16 * H
print('z', zmin, zmax, 'cut', cut)

bpy.context.view_layer.objects.active = obj
obj.select_set(True)
bpy.ops.object.mode_set(mode='OBJECT')
n_head = 0
for p in me.polygons:
    p.select = all(me.vertices[v].co.z > cut for v in p.vertices)
    if p.select:
        n_head += 1
print('head polys', n_head)

bpy.ops.object.mode_set(mode='EDIT')
bpy.ops.mesh.separate(type='SELECTED')
bpy.ops.object.mode_set(mode='OBJECT')
heads = [o for o in bpy.data.objects if o.type == 'MESH' and o is not obj]
head = heads[0] if heads else None
if head is None:
    print('separate failed'); sys.exit(2)
print('head object polys', len(head.data.polygons), 'mats', [m.name for m in head.data.materials])

# 原 UV 名字
old_uv = head.data.uv_layers[0].name if head.data.uv_layers else 'UVMap'
print('old uv', old_uv)

# 新 UV 层
bpy.context.view_layer.objects.active = head
head.select_set(True)
bpy.ops.object.mode_set(mode='EDIT')
bpy.ops.mesh.select_all(action='SELECT')
new_uv_layer = head.data.uv_layers.new(name='HeadUV')
head.data.uv_layers.active = new_uv_layer
bpy.ops.uv.smart_project(angle_limit=math.radians(66), island_margin=0.002, area_weight=0.0,
                         correct_aspect=True, scale_to_bounds=True)
bpy.ops.object.mode_set(mode='OBJECT')
print('new uv ok', [l.name for l in head.data.uv_layers])

# 新贴图
img = bpy.data.images.new('head_tex', SIZE, SIZE)
img.colorspace_settings.name = 'sRGB'
old_img = bpy.data.images.load(TEX)
old_img.colorspace_settings.name = 'sRGB'

# 烘焙材质（EMIT 自旧贴图）
bm = bpy.data.materials.new('BakeTmp')
bm.use_nodes = True
nt = bm.node_tree
for n in list(nt.nodes):
    nt.nodes.remove(n)
outn = nt.nodes.new('ShaderNodeOutputMaterial')
em = nt.nodes.new('ShaderNodeEmission')
t_old = nt.nodes.new('ShaderNodeTexImage'); t_old.image = old_img
uv_old = nt.nodes.new('ShaderNodeUVMap'); uv_old.uv_map = old_uv
nt.links.new(uv_old.outputs['UV'], t_old.inputs['Vector'])
nt.links.new(t_old.outputs['Color'], em.inputs['Color'])
nt.links.new(em.outputs['Emission'], outn.inputs['Surface'])
tgt = nt.nodes.new('ShaderNodeTexImage'); tgt.image = img
nt.nodes.active = tgt
tgt.select = True

head.data.materials.clear()
head.data.materials.append(bm)

bpy.ops.object.select_all(action='DESELECT')
head.select_set(True)
bpy.context.view_layer.objects.active = head
scene = bpy.context.scene
scene.render.engine = 'CYCLES'
scene.cycles.samples = 1
scene.render.bake.margin = 4
bpy.ops.object.bake(type='EMIT')
print('bake done')
# bake 写进 image buffer 的是线性值，但 image 标为 sRGB → 导出会发黑。手动做 sRGB 编码。
nn = SIZE * SIZE
px = np.empty(nn * 4, dtype=np.float32)
img.pixels.foreach_get(px)
px = px.reshape(-1, 4)
rgb = np.clip(px[:, :3], 0.0, 1.0)
srgb = np.where(rgb <= 0.0031308, rgb * 12.92, 1.055 * np.power(rgb, 1 / 2.4) - 0.055)
px[:, :3] = srgb
img.pixels.foreach_set(px.reshape(-1))
img.update()
print('gamma fixed', float(px[:, :3].mean()))

# 新材质
nm = bpy.data.materials.new('HeadMat')
nm.use_nodes = True
nnt = nm.node_tree
bsdf = nnt.nodes.get('Principled BSDF')
th = nnt.nodes.new('ShaderNodeTexImage'); th.image = img
uv_new = nnt.nodes.new('ShaderNodeUVMap'); uv_new.uv_map = 'HeadUV'
nnt.links.new(uv_new.outputs['UV'], th.inputs['Vector'])
nnt.links.new(th.outputs['Color'], bsdf.inputs['Base Color'])
head.data.materials.clear()
head.data.materials.append(nm)

# join 回身体
bpy.ops.object.select_all(action='DESELECT')
obj.select_set(True); head.select_set(True)
bpy.context.view_layer.objects.active = obj
bpy.ops.object.join()
print('joined polys', len(obj.data.polygons), 'mats', [m.name for m in obj.data.materials])

bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', export_materials='EXPORT',
                          export_image_format='AUTO', use_selection=False)
print('exported', OUT)

"""Blender headless: 分离头部 → 新 UV（HeadUV，铺满 0-1）→ 给 HeadMat 一张空白 4096 图 → 导出（不 join）。
用法: blender -b -P face_uv_split.py -- in.glb out.glb [size]
"""
import bpy, sys, math
import numpy as np

argv = sys.argv[sys.argv.index('--') + 1:]
IN, OUT = argv[0], argv[1]
SIZE = int(argv[2]) if len(argv) > 2 else 4096

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=IN)
objs = [o for o in bpy.data.objects if o.type == 'MESH']
print('imported objs', len(objs), [len(o.data.polygons) for o in objs])
obj = max(objs, key=lambda o: len(o.data.polygons))
me = obj.data
zs = np.array([v.co.z for v in me.vertices])
zmax, zmin = float(zs.max()), float(zs.min())
H = zmax - zmin
cut = zmax - 0.16 * H
print('z', round(zmin, 4), round(zmax, 4), 'cut', round(cut, 4))

bpy.ops.object.select_all(action='DESELECT')
bpy.context.view_layer.objects.active = obj
obj.select_set(True)
bpy.ops.object.mode_set(mode='EDIT')
import bmesh
bm = bmesh.from_edit_mesh(me)
n_head = 0
for f in bm.faces:
    sel = all(v.co.z > cut for v in f.verts)
    f.select = sel
    if sel:
        n_head += 1
bm.select_flush(True)
bmesh.update_edit_mesh(me)
print('bm selected head faces', n_head)
bpy.ops.mesh.separate(type='SELECTED')
bpy.ops.object.mode_set(mode='OBJECT')
heads = [o for o in bpy.data.objects if o.type == 'MESH' and o is not obj]
print('after separate: objs', len(bpy.data.objects), 'head-count', len(heads), 'body polys', len(obj.data.polygons))
head = heads[0]
print('head verts', len(head.data.vertices), 'polys', len(head.data.polygons))

# 新 UV（smart project 铺满 0-1）
bpy.ops.object.select_all(action='DESELECT')
bpy.context.view_layer.objects.active = head
head.select_set(True)
bpy.ops.object.mode_set(mode='EDIT')
bpy.ops.mesh.select_all(action='SELECT')
nl = head.data.uv_layers.new(name='HeadUV')
head.data.uv_layers.active = nl
bpy.ops.uv.smart_project(angle_limit=math.radians(89), island_margin=0.0005,
                         area_weight=0.0, correct_aspect=True, scale_to_bounds=True)
bpy.ops.object.mode_set(mode='OBJECT')
print('uv layers', [l.name for l in head.data.uv_layers])

# 空白 4096 图 + HeadMat
img = bpy.data.images.new('head_tex', SIZE, SIZE)
nm = bpy.data.materials.new('HeadMat')
nm.use_nodes = True
nt = nm.node_tree
bsdf = nt.nodes.get('Principled BSDF')
th = nt.nodes.new('ShaderNodeTexImage')
th.image = img
uvn = nt.nodes.new('ShaderNodeUVMap')
uvn.uv_map = 'HeadUV'
nt.links.new(uvn.outputs['UV'], th.inputs['Vector'])
nt.links.new(th.outputs['Color'], bsdf.inputs['Base Color'])
head.data.materials.clear()
head.data.materials.append(nm)
print('mats head', [m.name for m in head.data.materials], 'body', [m.name for m in obj.data.materials])

bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', export_materials='EXPORT',
                          export_image_format='AUTO', use_selection=False)
print('exported', OUT)

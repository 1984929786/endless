"""Blender: 减面到目标三角面数，只导出几何（不导贴图），用于喂 UniRig。
用法: blender -b -P decim.py -- in.glb out.glb 30000
"""
import bpy, sys

argv = sys.argv[sys.argv.index('--') + 1:]
IN, OUT = argv[0], argv[1]
TARGET = int(argv[2]) if len(argv) > 2 else 30000

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=IN)
bpy.context.view_layer.update()

meshes = [o for o in bpy.context.scene.objects if o.type == 'MESH']
print('meshes', len(meshes), [len(o.data.polygons) for o in meshes])
bpy.ops.object.select_all(action='DESELECT')
for o in meshes:
    o.select_set(True)
bpy.context.view_layer.objects.active = meshes[0]
if len(meshes) > 1:
    bpy.ops.object.join()
obj = bpy.context.view_layer.objects.active
bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
me = obj.data
tris = sum(len(p.vertices) - 2 for p in me.polygons)
print('before faces', len(me.polygons), 'tris', tris)
ratio = min(1.0, TARGET / max(1, tris))
mod = obj.modifiers.new('dec', 'DECIMATE')
mod.decimate_type = 'COLLAPSE'
mod.ratio = ratio
bpy.ops.object.modifier_apply(modifier=mod.name)
me = obj.data
after = sum(len(p.vertices) - 2 for p in me.polygons)
print('after faces', len(me.polygons), 'tris', after)

bpy.ops.object.select_all(action='DESELECT')
obj.select_set(True)
bpy.context.view_layer.objects.active = obj
bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', use_selection=True,
                          export_materials='NONE', export_texcoords=False,
                          export_normals=True, export_yup=True)
print('exported', OUT)

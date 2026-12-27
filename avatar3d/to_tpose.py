"""Blender: 把 A-pose 绑好骨的模型烘成 T-pose（VRM 规范要求 rest = T-pose）。
用法: blender -b -P to_tpose.py -- in_rigged.glb out_tpose.glb
"""
import bpy, sys, math
from mathutils import Matrix

argv = sys.argv[sys.argv.index('--') + 1:]
IN, OUT = argv[0], argv[1]

# 角度以 glTF(+Z 前向) 坐标系计；Blender 里绕 Y 轴取反号
# 数值来自 urig 骨位：clavicle 25.3°, upperarm 29.9°, lowerarm 6.9°, hand 26.6°, 腿 11°
DELTAS = [
    ('Shoulder.L', 25.3), ('UpperArm.L', 4.6), ('LowerArm.L', -23.0), ('Hand.L', 19.7),
    ('Shoulder.R', -25.3), ('UpperArm.R', -4.6), ('LowerArm.R', 23.0), ('Hand.R', -19.7),
    ('UpperLeg.L', -11.0), ('Foot.L', 11.0),
    ('UpperLeg.R', 11.0), ('Foot.R', -11.0),
]

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=IN)
bpy.context.view_layer.update()
arms = [o for o in bpy.context.scene.objects if o.type == 'ARMATURE']
meshes = [o for o in bpy.context.scene.objects if o.type == 'MESH']
if len(arms) != 1:
    raise SystemExit('need 1 armature, got %d' % len(arms))
arm = arms[0]
mesh = max(meshes, key=lambda o: len(o.data.vertices))

# 应用对象变换，让骨骼坐标=世界坐标
bpy.ops.object.select_all(action='DESELECT')
arm.select_set(True); mesh.select_set(True)
bpy.context.view_layer.objects.active = arm
bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
bpy.context.view_layer.update()

bpy.context.view_layer.objects.active = arm
bpy.ops.object.mode_set(mode='POSE')

def wrot(name, deg_blender):
    pb = arm.pose.bones.get(name)
    if pb is None:
        print('skip missing', name); return
    head = pb.head.copy()
    M = pb.matrix.copy()
    R = Matrix.Rotation(math.radians(deg_blender), 4, 'Y')
    pb.matrix = Matrix.Translation(head) @ R @ Matrix.Translation(-head) @ M
    bpy.context.view_layer.update()

for nm, dg in DELTAS:
    wrot(nm, -dg)  # Blender Y = -glTF Z

bpy.ops.object.mode_set(mode='OBJECT')
bpy.context.view_layer.update()

# 先把当前 pose 烘进 mesh 顶点
bpy.ops.object.select_all(action='DESELECT')
mesh.select_set(True)
bpy.context.view_layer.objects.active = mesh
for m in list(mesh.modifiers):
    if m.type == 'ARMATURE':
        bpy.ops.object.modifier_apply(modifier=m.name)

# 再把 pose 变成新 rest
bpy.context.view_layer.objects.active = arm
bpy.ops.object.mode_set(mode='POSE')
bpy.ops.pose.armature_apply(selected=False)
bpy.ops.object.mode_set(mode='OBJECT')
bpy.context.view_layer.update()

# 重新挂 Armature 修改器
am = mesh.modifiers.new('Armature', 'ARMATURE')
am.object = arm
mesh.parent = arm

bpy.ops.object.select_all(action='DESELECT')
arm.select_set(True); mesh.select_set(True)
bpy.context.view_layer.objects.active = arm
bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', use_selection=True,
                          export_animations=False, export_skins=True, export_yup=True)
print('exported', OUT)

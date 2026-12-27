"""Blender: 用 Blender 自动权重(bone heat)给全分辨率模型绑骨，再烘 T-pose。
用法: blender -b -P rig_heat.py -- full.glb rigged_decim_Apose.glb out.glb
"""
import bpy, sys

argv = sys.argv[sys.argv.index('--') + 1:]
FULL, RIGD, OUT = argv[0], argv[1], argv[2]
RENAME = {
    'bone_0': 'Hips', 'bone_1': 'Spine', 'bone_2': 'Chest', 'bone_3': 'UpperChest',
    'bone_4': 'Neck', 'bone_5': 'Head',
    'bone_6': 'Shoulder.L', 'bone_7': 'UpperArm.L', 'bone_8': 'LowerArm.L', 'bone_9': 'Hand.L',
    'bone_13': 'Shoulder.R', 'bone_14': 'UpperArm.R', 'bone_15': 'LowerArm.R', 'bone_16': 'Hand.R',
    'bone_20': 'UpperLeg.L', 'bone_21': 'LowerLeg.L', 'bone_22': 'Foot.L', 'bone_23': 'Toe.L',
    'bone_24': 'UpperLeg.R', 'bone_25': 'LowerLeg.R', 'bone_26': 'Foot.R', 'bone_27': 'Toe.R',
}

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=FULL)
bpy.context.view_layer.update()
old = set(bpy.context.scene.objects)
full_meshes = [o for o in old if o.type == 'MESH']
print('full', [(o.name, len(o.data.vertices)) for o in full_meshes])

bpy.ops.import_scene.gltf(filepath=RIGD)
bpy.context.view_layer.update()
new = set(bpy.context.scene.objects) - old
arms = [o for o in new if o.type == 'ARMATURE']
deci = [o for o in new if o.type == 'MESH']
if len(arms) != 1:
    raise SystemExit('need 1 armature')
arm = arms[0]
for o in deci:
    bpy.data.objects.remove(o, do_unlink=True)

bpy.context.view_layer.objects.active = arm
bpy.ops.object.mode_set(mode='EDIT')
for eb in arm.data.edit_bones:
    if eb.name in RENAME:
        eb.name = RENAME[eb.name]
bpy.ops.object.mode_set(mode='OBJECT')

m = max(full_meshes, key=lambda o: len(o.data.vertices))
bpy.ops.object.select_all(action='DESELECT')
m.select_set(True); arm.select_set(True)
bpy.context.view_layer.objects.active = arm
bpy.ops.object.parent_set(type='ARMATURE_AUTO')
covered = sum(1 for v in m.data.vertices if len(v.groups) > 0)
print('heat covered', covered, '/', len(m.data.vertices), 'groups', len(m.vertex_groups))
if covered < len(m.data.vertices) * 0.5:
    raise SystemExit('bone heat failed (coverage %d/%d)' % (covered, len(m.data.vertices)))

bpy.ops.object.select_all(action='DESELECT')
arm.select_set(True); m.select_set(True)
bpy.context.view_layer.objects.active = arm
bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', use_selection=True,
                          export_animations=False, export_skins=True, export_yup=True)
print('exported', OUT)

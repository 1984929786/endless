"""Blender: 把 UniRig 在减面模型上算出的骨架 + 权重，转移到全分辨率模型上。
用法: blender -b -P apply_rig.py -- full.glb rigged_decim.glb out.glb
"""
import bpy, sys

argv = sys.argv[sys.argv.index('--') + 1:]
FULL, RIGD, OUT = argv[0], argv[1], argv[2]

# 本次 UniRig 输出(28 骨) → 我们的命名（与 add_vrma_anims.js 的 MAP 对应）
RENAME = {
    'bone_0': 'Hips', 'bone_1': 'Spine', 'bone_2': 'Chest', 'bone_3': 'UpperChest', 'bone_4': 'Neck', 'bone_5': 'Head',
    'bone_6': 'Shoulder.L', 'bone_7': 'UpperArm.L', 'bone_8': 'LowerArm.L', 'bone_9': 'Hand.L',
    'bone_13': 'Shoulder.R', 'bone_14': 'UpperArm.R', 'bone_15': 'LowerArm.R', 'bone_16': 'Hand.R',
    'bone_20': 'UpperLeg.L', 'bone_21': 'LowerLeg.L', 'bone_22': 'Foot.L', 'bone_23': 'Toe.L',
    'bone_24': 'UpperLeg.R', 'bone_25': 'LowerLeg.R', 'bone_26': 'Foot.R', 'bone_27': 'Toe.R',
}

RENAME34 = {
    'bone_0': 'Hips', 'bone_1': 'Spine', 'bone_2': 'Chest', 'bone_3': 'UpperChest', 'bone_4': 'Neck', 'bone_5': 'Head',
    'bone_6': 'Shoulder.L', 'bone_7': 'UpperArm.L', 'bone_8': 'LowerArm.L', 'bone_9': 'Hand.L',
    'bone_16': 'Shoulder.R', 'bone_17': 'UpperArm.R', 'bone_18': 'LowerArm.R', 'bone_19': 'Hand.R',
    'bone_26': 'UpperLeg.L', 'bone_27': 'LowerLeg.L', 'bone_28': 'Foot.L', 'bone_29': 'Toe.L',
    'bone_30': 'UpperLeg.R', 'bone_31': 'LowerLeg.R', 'bone_32': 'Foot.R', 'bone_33': 'Toe.R',
}
# 34 骨版（20261229 新模型）：多了一条拇指链 bone_10-12 / bone_20-22，其余整体后移

# 52 骨版（20270102 new1 模型）：每手 4 根手指 × 3 节 + 其余后移；手指骨不改名（保持 bone_N，不参与 VRMA 重定向）
RENAME52 = {
    'bone_0': 'Hips', 'bone_1': 'Spine', 'bone_2': 'Chest', 'bone_3': 'UpperChest', 'bone_4': 'Neck', 'bone_5': 'Head',
    'bone_6': 'Shoulder.L', 'bone_7': 'UpperArm.L', 'bone_8': 'LowerArm.L', 'bone_9': 'Hand.L',
    'bone_25': 'Shoulder.R', 'bone_26': 'UpperArm.R', 'bone_27': 'LowerArm.R', 'bone_28': 'Hand.R',
    'bone_44': 'UpperLeg.L', 'bone_45': 'LowerLeg.L', 'bone_46': 'Foot.L', 'bone_47': 'Toe.L',
    'bone_48': 'UpperLeg.R', 'bone_49': 'LowerLeg.R', 'bone_50': 'Foot.R', 'bone_51': 'Toe.R',
}

# 1) 导入全分辨率模型
bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=FULL)
bpy.context.view_layer.update()
old_objs = set(bpy.context.scene.objects)
full_meshes = [o for o in old_objs if o.type == 'MESH']
print('full meshes', [(o.name, len(o.data.vertices)) for o in full_meshes])

# 2) 导入 UniRig 绑好的减面模型
bpy.ops.import_scene.gltf(filepath=RIGD)
bpy.context.view_layer.update()
new_objs = set(bpy.context.scene.objects) - old_objs
arms = [o for o in new_objs if o.type == 'ARMATURE']
deci = [o for o in new_objs if o.type == 'MESH']
print('new', [(o.name, o.type) for o in new_objs])
if len(arms) != 1 or len(deci) < 1:
    raise SystemExit('expected 1 armature + >=1 mesh from rigged file')
arm = arms[0]
if len(arm.data.bones) == 34:
    RENAME = RENAME34
    print('use RENAME34 (34 bones)')
elif len(arm.data.bones) == 52:
    RENAME = RENAME52
    print('use RENAME52 (52 bones)')
dm = max(deci, key=lambda o: len(o.data.vertices))  # Ignore 辅助球等小 mesh
for o in deci:
    if o is not dm:
        bpy.data.objects.remove(o, do_unlink=True)
print('decim mesh', dm.name, len(dm.data.vertices))

# 3) 重命名骨头
bpy.context.view_layer.objects.active = arm
bpy.ops.object.mode_set(mode='EDIT')
for eb in arm.data.edit_bones:
    if eb.name in RENAME:
        eb.name = RENAME[eb.name]
bpy.ops.object.mode_set(mode='OBJECT')
print('bones', [b.name for b in arm.data.bones])

# 4) 每个全分辨率 mesh：建组 → Data Transfer 权重 → Armature

def weld_seam_weights(m, nd=4):
    """按位置把 UV 拆点的权重焊接一致。
    必须在烘 T-pose 之前做：vertex_group_smooth 在拓扑上平滑，拆点互不相连→两侧权重不一致（最大差 0.28）
    → to_tpose 应用骨架时把接缝烘开成 1~20mm 的裂缝；之后再焊就来不及了。"""
    names = {g.index: g.name for g in m.vertex_groups}
    buckets = {}
    for v in m.data.vertices:
        k = (round(v.co.x, nd), round(v.co.y, nd), round(v.co.z, nd))
        buckets.setdefault(k, []).append(v.index)
    changed = 0
    for k, idxs in buckets.items():
        if len(idxs) < 2:
            continue
        acc = {}
        for idx in idxs:
            for g in m.data.vertices[idx].groups:
                nm = names[g.group]
                acc[nm] = acc.get(nm, 0.0) + g.weight
        items = sorted(acc.items(), key=lambda kv: -kv[1])[:4]
        tot = sum(w for _, w in items) or 1.0
        for idx in idxs:
            v = m.data.vertices[idx]
            for g in list(v.groups):
                m.vertex_groups[names[g.group]].remove([idx])
            for nm, w in items:
                m.vertex_groups[nm].add([idx], w / tot, 'REPLACE')
            changed += 1
    print('weld_seam_weights:', changed, 'verts /', len(buckets), 'pos groups')

for m in full_meshes:
    for b in arm.data.bones:
        if b.name not in m.vertex_groups:
            m.vertex_groups.new(name=b.name)
    bpy.ops.object.select_all(action='DESELECT')
    m.select_set(True)
    bpy.context.view_layer.objects.active = m
    mod = m.modifiers.new('dt', 'DATA_TRANSFER')
    mod.object = dm
    mod.use_vert_data = True
    mod.data_types_verts = {'VGROUP_WEIGHTS'}
    mod.vert_mapping = 'POLYINTERP_NEAREST'
    mod.layers_vgroup_select_src = 'ALL'
    mod.layers_vgroup_select_dst = 'NAME'
    bpy.ops.object.modifier_apply(modifier=mod.name)
    covered = sum(1 for v in m.data.vertices if len(v.groups) > 0)
    print('transfer', m.name, covered, '/', len(m.data.vertices))
    # 平滑权重 + 限制 4 影响 + 归一化（减面权重回传后肩/肘容易出尖刺）
    try:
        bpy.ops.object.select_all(action='DESELECT')
        m.select_set(True)
        bpy.context.view_layer.objects.active = m
        bpy.ops.object.mode_set(mode='WEIGHT_PAINT')
        bpy.ops.object.vertex_group_smooth(group_select_mode='ALL', factor=0.5, repeat=2)
        bpy.ops.object.vertex_group_limit_total(group_select_mode='ALL', limit=4)
        bpy.ops.object.vertex_group_normalize_all(group_select_mode='ALL', lock_active=False)
        bpy.ops.object.mode_set(mode='OBJECT')
        print('weights smoothed/limited')
    except Exception as e:
        print('smooth failed', repr(e))
    am = m.modifiers.new('Armature', 'ARMATURE')
    am.object = arm
    m.parent = arm
    # 烘 T-pose 前焊死 UV 拆点的权重，否则接缝会烘开成裂缝
    try:
        weld_seam_weights(m)
    except Exception as e:
        print('weld_seam_weights failed', repr(e))

# 5) 删掉减面 mesh，导出
bpy.data.objects.remove(dm, do_unlink=True)
bpy.ops.object.select_all(action='DESELECT')
arm.select_set(True)
for m in full_meshes:
    m.select_set(True)
bpy.context.view_layer.objects.active = arm
bpy.ops.export_scene.gltf(filepath=OUT, export_format='GLB', use_selection=True,
                          export_animations=False, export_skins=True, export_yup=True)
print('exported', OUT)

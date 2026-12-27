"""Blender: 给 GLB 人物模型建人形骨架 + 自算权重 + 测试姿态 + 动作(动画)。
用法: blender -b -P rig_glb.py -- in.glb out_rigged.glb out_posed.glb
"""
import bpy, sys, math, json
from mathutils import Vector, Matrix

argv = sys.argv[sys.argv.index('--') + 1:]
IN, OUT_RIG, OUT_POSE = argv[0], argv[1], (argv[2] if len(argv) > 2 else None)

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=IN)
bpy.context.view_layer.update()

meshes = [o for o in bpy.context.scene.objects if o.type == 'MESH']
mesh = max(meshes, key=lambda o: len(o.data.vertices))
# 应用变换，保持本地=世界
bpy.ops.object.select_all(action='DESELECT')
mesh.select_set(True)
bpy.context.view_layer.objects.active = mesh
bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
bpy.context.view_layer.update()
mw = mesh.matrix_world
wc = [mw @ v.co for v in mesh.data.vertices]
xs = [p.x for p in wc]; ys = [p.y for p in wc]; zs = [p.z for p in wc]
mn = (min(xs), min(ys), min(zs)); mx = (max(xs), max(ys), max(zs))
print('world bbox', mn, mx)
x0, x1 = mn[0], mx[0]
z0, z1 = mn[2], mx[2]
H = z1 - z0
cx = (x0 + x1) * 0.5
print('H', H, 'cx', cx)

def Z(f): return z0 + f * H
# 由轮廓标定的关键高度
z_hip = Z(0.50)
z_spine = Z(0.58)
z_chest = Z(0.70)
z_neck = Z(0.82)
z_neck_top = Z(0.86)
z_head = Z(0.99)
z_shoulder = Z(0.80)
z_elbow = Z(0.62)
z_wrist = Z(0.48)
z_handend = Z(0.42)
z_knee = Z(0.27)
z_ankle = Z(0.055)
z_toe = Z(0.02)

band = [p for p in wc if abs(p.z - z_shoulder) < 0.02 * H]
half_sw = max([abs(p.x - cx) for p in band]) if band else 0.1 * H
print('shoulder half width', half_sw)
x_sh = cx + half_sw * 0.52
x_elbow = cx + half_sw * 0.82
x_wrist = cx + half_sw * 0.90
x_hand = cx + half_sw * 0.92
x_hip = cx + half_sw * 0.30
x_leg = cx + half_sw * 0.30
print('x_sh', x_sh, 'x_elbow', x_elbow, 'x_wrist', x_wrist, 'x_hip', x_hip)
y_c = (mn[1] + mx[1]) * 0.5
print('y_c', y_c)

bpy.ops.object.select_all(action='DESELECT')
arm_data = bpy.data.armatures.new('Armature')
arm = bpy.data.objects.new('Armature', arm_data)
bpy.context.scene.collection.objects.link(arm)
bpy.context.view_layer.objects.active = arm
bpy.ops.object.mode_set(mode='EDIT')
eb = arm_data.edit_bones

def add(name, head, tail, parent=None):
    b = eb.new(name)
    b.head = Vector(head); b.tail = Vector(tail)
    if parent is not None:
        b.parent = eb[parent]
    return b

add('Hips', (cx, y_c, z_hip), (cx, y_c, z_spine))
add('Spine', (cx, y_c, z_spine), (cx, y_c, z_chest), 'Hips')
add('Chest', (cx, y_c, z_chest), (cx, y_c, z_neck), 'Spine')
add('Neck', (cx, y_c, z_neck), (cx, y_c, z_neck_top), 'Chest')
add('Head', (cx, y_c, z_neck_top), (cx, y_c, z_head), 'Neck')

for side, sgn in (('L', 1), ('R', -1)):
    add(f'Shoulder.{side}', (cx, y_c, z_shoulder), (cx + sgn * x_sh, y_c, z_shoulder), 'Chest')
    add(f'UpperArm.{side}', (cx + sgn * x_sh, y_c, z_shoulder), (cx + sgn * x_elbow, y_c, z_elbow), f'Shoulder.{side}')
    add(f'LowerArm.{side}', (cx + sgn * x_elbow, y_c, z_elbow), (cx + sgn * x_wrist, y_c, z_wrist), f'UpperArm.{side}')
    add(f'Hand.{side}', (cx + sgn * x_wrist, y_c, z_wrist), (cx + sgn * x_hand, y_c, z_handend), f'LowerArm.{side}')
    add(f'UpperLeg.{side}', (cx + sgn * x_hip, y_c, z_hip), (cx + sgn * x_leg, y_c, z_knee), 'Hips')
    add(f'LowerLeg.{side}', (cx + sgn * x_leg, y_c, z_knee), (cx + sgn * x_leg, y_c, z_ankle), f'UpperLeg.{side}')
    add(f'Foot.{side}', (cx + sgn * x_leg, y_c, z_ankle), (cx + sgn * x_leg, y_c + 0.07 * H, z_toe), f'LowerLeg.{side}')

bpy.ops.object.mode_set(mode='OBJECT')
print('bones', len(arm_data.bones))

# ---- 先试 Blender 自动权重（bone heat，能区分紧挨的衣服/手臂）；失败再自算 ----
bpy.ops.object.mode_set(mode='OBJECT')
bpy.ops.object.select_all(action='DESELECT')
mesh.select_set(True)
arm.select_set(True)
bpy.context.view_layer.objects.active = arm
auto_ok = False
try:
    bpy.ops.object.parent_set(type='ARMATURE_AUTO')
    tot = len(mesh.data.vertices)
    covered = 0
    for v in mesh.data.vertices:
        if len(v.groups) > 0:
            covered += 1
    print('boneheat covered', covered, '/', tot, 'groups', len(mesh.vertex_groups))
    if covered > tot * 0.5:
        auto_ok = True
except Exception as e:
    print('boneheat failed:', repr(e))

def seg_dist(p, a, b):
    ab = b - a
    t = (p - a).dot(ab) / max(ab.length_squared, 1e-9)
    t = max(0.0, min(1.0, t))
    q = a + ab * t
    return (p - q).length

if not auto_ok:
    print('fallback to capsule weights')
    for vg in list(mesh.vertex_groups):
        mesh.vertex_groups.remove(vg)
    RAD = {'Hips': 0.30, 'Spine': 0.30, 'Chest': 0.30, 'Neck': 0.10, 'Head': 0.17}
    bones = []
    for b in arm_data.bones:
        nm = b.name
        r = RAD.get(nm)
        if r is None:
            if nm.startswith('Shoulder'): r = 0.14
            elif nm.startswith('UpperArm'): r = 0.10
            elif nm.startswith('LowerArm'): r = 0.085
            elif nm.startswith('Hand'): r = 0.075
            elif nm.startswith('UpperLeg'): r = 0.14
            elif nm.startswith('LowerLeg'): r = 0.11
            elif nm.startswith('Foot'): r = 0.10
            else: r = 0.12
        bones.append((nm, Vector(b.head_local), Vector(b.tail_local), r * H))
    groups = {nm: mesh.vertex_groups.new(name=nm) for nm, _, _, _ in bones}
    for i, p in enumerate(wc):
        ws = []
        for nm, a, b, r in bones:
            d = seg_dist(p, a, b)
            # 限制手臂/腿对远处衣物（裙子、头发）的拉扯
            if nm.startswith(('Shoulder', 'UpperArm', 'LowerArm', 'Hand')) and d > 0.062 * H:
                continue
            if nm.startswith(('UpperLeg', 'LowerLeg', 'Foot')) and d > 0.17 * H:
                continue
            ws.append(((r / (d + 0.01 * H)) ** 4, nm))
        if not ws:
            # 兜底：给躯干骨
            for nm, a, b, r in bones:
                if nm in ('Hips', 'Spine', 'Chest'):
                    ws.append((1.0 / ((seg_dist(p, a, b) + 0.05 * H) ** 2), nm))
        ws.sort(reverse=True)
        top = ws[:3]
        ssum = sum(w for w, _ in top)
        if ssum <= 0:
            continue
        for w, nm in top:
            if w / ssum > 0.03:
                groups[nm].add([i], w / ssum, 'REPLACE')
    mod = mesh.modifiers.new(name='Armature', type='ARMATURE')
    mod.object = arm
    mesh.parent = arm
print('weights done auto_ok=', auto_ok)

# ---- 世界轴旋转辅助 ----
def wrot(pbone, axis, deg):
    head = pbone.head.copy()
    M = pbone.matrix.copy()
    R = Matrix.Rotation(math.radians(deg), 4, axis)
    pbone.matrix = Matrix.Translation(head) @ R @ Matrix.Translation(-head) @ M

def reset_pose():
    for pb in arm.pose.bones:
        pb.matrix_basis = Matrix.Identity(4)

def apply_pose(poses):
    # poses: list of (bone, axis, deg)
    reset_pose()
    for bone, axis, deg in poses:
        pb = arm.pose.bones.get(bone)
        if pb:
            bpy.context.view_layer.update()
            wrot(pb, axis, deg)

# 静止导出
bpy.ops.object.select_all(action='DESELECT')
bpy.ops.export_scene.gltf(filepath=OUT_RIG, export_format='GLB', export_animations=False, export_rest_position_armature=False)
print('exported', OUT_RIG)

# 测试姿态：抬双臂 + 歪头
if OUT_POSE:
    bpy.context.view_layer.objects.active = arm
    bpy.ops.object.mode_set(mode='POSE')
    apply_pose([('UpperArm.L', 'Y', -45), ('UpperArm.R', 'Y', 45), ('Head', 'Z', 15)])
    bpy.context.view_layer.update()
    bpy.ops.object.mode_set(mode='OBJECT')
    bpy.ops.export_scene.gltf(filepath=OUT_POSE, export_format='GLB', export_animations=False, export_rest_position_armature=False)
    print('exported', OUT_POSE)

# ---- 动作（NLA actions） ----
bpy.context.scene.render.fps = 30
bpy.context.view_layer.objects.active = arm
bpy.ops.object.mode_set(mode='POSE')
arm.animation_data_create()

def make_action(name, length, keys):
    """keys: list of (frame, poses)"""
    act = bpy.data.actions.new(name)
    arm.animation_data.action = act
    all_bones = [pb for pb in arm.pose.bones]
    frames = sorted(set([k[0] for k in keys] + [1, length]))
    keymap = {k[0]: k[1] for k in keys}
    for f in frames:
        bpy.context.scene.frame_set(f)
        apply_pose(keymap.get(f, []))
        bpy.context.view_layer.update()
        for pb in all_bones:
            pb.keyframe_insert('rotation_quaternion', frame=f)
    # 平滑循环
    for fc in act.fcurves:
        for kp in fc.keyframe_points:
            kp.interpolation = 'BEZIER'
    arm.animation_data.action = None
    return act

acts = []
# idle: 轻微呼吸/摆头
acts.append(make_action('idle', 90, [
    (1, []),
    (45, [('Spine', 'X', -1.5), ('Chest', 'X', -1.0), ('Head', 'Z', 2.0), ('UpperArm.L', 'Y', -2.0), ('UpperArm.R', 'Y', 2.0)]),
    (90, []),
]))
# wave: 右手挥手
acts.append(make_action('wave', 60, [
    (1, []),
    (10, [('UpperArm.R', 'Y', 105), ('LowerArm.R', 'Y', 25)]),
    (20, [('UpperArm.R', 'Y', 105), ('LowerArm.R', 'Y', -25)]),
    (30, [('UpperArm.R', 'Y', 105), ('LowerArm.R', 'Y', 25)]),
    (40, [('UpperArm.R', 'Y', 105), ('LowerArm.R', 'Y', -25)]),
    (50, [('UpperArm.R', 'Y', 105), ('LowerArm.R', 'Y', 10)]),
    (60, []),
]))
# nod: 点头
acts.append(make_action('nod', 45, [
    (1, []),
    (15, [('Head', 'X', 14), ('Neck', 'X', 5)]),
    (30, [('Head', 'X', -4), ('Neck', 'X', 0)]),
    (45, []),
]))
# bow: 鞠躬
acts.append(make_action('bow', 75, [
    (1, []),
    (30, [('Hips', 'X', 20), ('Spine', 'X', 12), ('Chest', 'X', 8), ('Head', 'X', 8), ('UpperArm.L', 'X', 10), ('UpperArm.R', 'X', 10)]),
    (50, [('Hips', 'X', 20), ('Spine', 'X', 12), ('Chest', 'X', 8), ('Head', 'X', 8), ('UpperArm.L', 'X', 10), ('UpperArm.R', 'X', 10)]),
    (75, []),
]))
print('actions', [a.name for a in acts])

# 推到 NLA
for act in acts:
    tr = arm.animation_data.nla_tracks.new()
    tr.name = act.name
    st = tr.strips.new(act.name, 1, act)
    st.name = act.name
bpy.ops.object.mode_set(mode='OBJECT')
reset_pose()
bpy.context.view_layer.update()

OUT_ANIM = OUT_RIG.replace('.glb', '_anim.glb')
bpy.ops.export_scene.gltf(filepath=OUT_ANIM, export_format='GLB', export_animations=True,
                          export_animation_mode='ACTIONS', export_nla_strips=True,
                          export_rest_position_armature=False)
print('exported anim', OUT_ANIM)

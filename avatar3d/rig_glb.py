"""Blender: 给 GLB 人物模型建人形骨架 + 自动权重 + (可选)测试姿态。
用法: blender -b -P rig_glb.py -- in.glb out_rigged.glb out_posed.glb
"""
import bpy, sys, math, json
from mathutils import Vector

argv = sys.argv[sys.argv.index('--') + 1:]
IN, OUT_RIG, OUT_POSE = argv[0], argv[1], (argv[2] if len(argv) > 2 else None)

bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.ops.import_scene.gltf(filepath=IN)
bpy.context.view_layer.update()

meshes = [o for o in bpy.context.scene.objects if o.type == 'MESH']
print('meshes', [(o.name, len(o.data.vertices), len(o.data.polygons)) for o in meshes])
mesh = max(meshes, key=lambda o: len(o.data.vertices))
# 先应用变换，避免 local 坐标与 armature 世界坐标不一致
bpy.ops.object.select_all(action='DESELECT')
mesh.select_set(True)
bpy.context.view_layer.objects.active = mesh
bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
bpy.context.view_layer.update()
mw = mesh.matrix_world
wc = [mw @ v.co for v in mesh.data.vertices]
xs = [p.x for p in wc]; ys = [p.y for p in wc]; zs = [p.z for p in wc]
mn = (min(xs), min(ys), min(zs)); mx = (max(xs), max(ys), max(zs))
print('world bbox min', mn, 'max', mx)
# 假定 Blender 导入后 Z 向上；如果最高轴不是 Z，按最高轴重排（仅记录）
ext = [mx[i] - mn[i] for i in range(3)]
up = ext.index(max(ext))
print('up axis index', up)
if up != 2:
    print('WARN: up axis is not Z; aborting')
    sys.exit(1)

x0, x1 = mn[0], mx[0]
z0, z1 = mn[2], mx[2]
H = z1 - z0
cx = (x0 + x1) * 0.5
print('H', H, 'cx', cx)

def Z(f): return z0 + f * H
# 关键高度（占身高比例）
z_hip = Z(0.52)
z_spine = Z(0.60)
z_chest = Z(0.72)
z_neck = Z(0.84)
z_head = Z(0.955)
z_shoulder = Z(0.865)
z_elbow = Z(0.66)
z_wrist = Z(0.50)
z_handend = Z(0.44)
z_knee = Z(0.28)
z_ankle = Z(0.055)
z_toe = Z(0.02)

band = [p for p in wc if abs(p.z - z_shoulder) < 0.02 * H]
half_sw = max([abs(p.x - cx) for p in band]) if band else 0.1 * H
print('shoulder half width', half_sw)
x_sh = cx + half_sw * 0.55     # 肩关节
x_arm = cx + half_sw * 0.72    # 手臂中线
x_hip = cx + half_sw * 0.30    # 髋关节
x_leg = cx + half_sw * 0.30
print('x_sh', x_sh, 'x_arm', x_arm, 'x_hip', x_hip)

# 深度 y: 身体前向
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

# spine chain
add('Hips', (cx, y_c, z_hip), (cx, y_c, z_spine))
add('Spine', (cx, y_c, z_spine), (cx, y_c, z_chest), 'Hips')
add('Chest', (cx, y_c, z_chest), (cx, y_c, z_neck), 'Spine')
add('Neck', (cx, y_c, z_neck), (cx, y_c, Z(0.90)), 'Chest')
add('Head', (cx, y_c, Z(0.90)), (cx, y_c, z_head), 'Neck')

for side, sgn in (('L', 1), ('R', -1)):
    # 注：Blender +X 是角色左侧还是右侧？按 glTF 转进来，+X 通常是角色左侧（面向 -Y 时）
    add(f'Shoulder.{side}', (cx, y_c, z_shoulder), (cx + sgn * x_sh, y_c, z_shoulder), 'Chest')
    add(f'UpperArm.{side}', (cx + sgn * x_sh, y_c, z_shoulder), (cx + sgn * x_arm, y_c, z_elbow), f'Shoulder.{side}')
    add(f'LowerArm.{side}', (cx + sgn * x_arm, y_c, z_elbow), (cx + sgn * x_arm, y_c, z_wrist), f'UpperArm.{side}')
    add(f'Hand.{side}', (cx + sgn * x_arm, y_c, z_wrist), (cx + sgn * x_arm, y_c, z_handend), f'LowerArm.{side}')
    add(f'UpperLeg.{side}', (cx + sgn * x_hip, y_c, z_hip), (cx + sgn * x_leg, y_c, z_knee), 'Hips')
    add(f'LowerLeg.{side}', (cx + sgn * x_leg, y_c, z_knee), (cx + sgn * x_leg, y_c, z_ankle), f'UpperLeg.{side}')
    add(f'Foot.{side}', (cx + sgn * x_leg, y_c, z_ankle), (cx + sgn * x_leg, y_c + 0.06 * H, z_toe), f'LowerLeg.{side}')

bpy.ops.object.mode_set(mode='OBJECT')
print('bones', len(arm_data.bones))

# 自己算权重：顶点到骨段距离的反距离幂，取 top2 归一化
bones = [(b.name, Vector(b.head_local), Vector(b.tail_local)) for b in arm_data.bones if b.use_deform]
print('deform bones', len(bones))
groups = {name: mesh.vertex_groups.new(name=name) for name, _, _ in bones}

def seg_dist(p, a, b):
    ab = b - a
    t = (p - a).dot(ab) / max(ab.length_squared, 1e-9)
    t = max(0.0, min(1.0, t))
    q = a + ab * t
    return (p - q).length

for i, p in enumerate(wc):
    ds = [(seg_dist(p, a, b), name) for name, a, b in bones]
    ds.sort()
    # top2
    d0, n0 = ds[0]
    d1, n1 = ds[1]
    w0 = 1.0 / ((d0 + 0.02) ** 3)
    w1 = 1.0 / ((d1 + 0.02) ** 3)
    if d1 > d0 * 2.5:
        w1 = 0.0
    s = w0 + w1
    groups[n0].add([i], w0 / s, 'REPLACE')
    if w1 > 0:
        groups[n1].add([i], w1 / s, 'REPLACE')
print('weights assigned')

mod = mesh.modifiers.new(name='Armature', type='ARMATURE')
mod.object = arm
mesh.parent = arm
print('modifier added')

# sanity: export rest
bpy.ops.object.select_all(action='DESELECT')
bpy.ops.export_scene.gltf(filepath=OUT_RIG, export_format='GLB', export_animations=False, export_rest_position_armature=False)
print('exported', OUT_RIG)

# optional test pose
if OUT_POSE:
    bpy.context.view_layer.objects.active = arm
    bpy.ops.object.mode_set(mode='POSE')
    def rot(name, x=0, y=0, z=0):
        pb = arm.pose.bones.get(name)
        if pb:
            pb.rotation_mode = 'XYZ'
            pb.rotation_euler = (math.radians(x), math.radians(y), math.radians(z))
    # 抬右手/左臂测试权重
    rot('UpperArm.L', 0, 0, 40)
    rot('UpperArm.R', 0, 0, -40)
    rot('Head', 10, 0, 15)
    bpy.ops.object.mode_set(mode='OBJECT')
    bpy.ops.export_scene.gltf(filepath=OUT_POSE, export_format='GLB', export_animations=False, export_rest_position_armature=False)
    print('exported', OUT_POSE)

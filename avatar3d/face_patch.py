"""四视图正交投影修脸/头发：把参考图（正/背/左/右）按法线分区投影回 GLB 的 baseColor 贴图。

用法: python face_patch.py in.glb out.glb [views_dir]

约定（glTF）：角色朝 +Z，右 = +X，上 = +Y；trimesh 的 uv 已经是 v 翻转过的（采样图时 y=(1-v)*H）。
旧坑（别再犯）：
  * trimesh 导出 GLB 会毁贴图 → 用二进制 patch 只换 baseColor 的 bufferView
  * 贴图要 lossless webp；有损 webp 重编码会把高频图集搅成噪点
  * EXT_texture_webp 没有顶层 source
"""
import os, sys, io, json, struct, numpy as np
from PIL import Image
import trimesh

GLB_IN, GLB_OUT = sys.argv[1], sys.argv[2]
VIEWS_DIR = sys.argv[3] if len(sys.argv) > 3 else 'avatar3d/ref3d/apose4'


def glb_read(path):
    with open(path, 'rb') as f:
        raw = f.read()
    jlen = struct.unpack_from('<I', raw, 12)[0]
    gj = json.loads(raw[20:20 + jlen].decode('utf-8'))
    boff = 20 + jlen
    bin_ = raw[boff + 8: boff + 8 + struct.unpack_from('<I', raw, boff)[0]]
    return raw, gj, bin_


def glb_basecolor_image(gj, bin_):
    te = gj['textures'][gj['materials'][0]['pbrMetallicRoughness']['baseColorTexture']['index']]
    src = te.get('source') or te.get('extensions', {}).get('EXT_texture_webp', {}).get('source')
    bv = gj['bufferViews'][gj['images'][src]['bufferView']]
    off = bv.get('byteOffset', 0)
    return Image.open(io.BytesIO(bin_[off:off + bv['byteLength']])), src


def load_glb(path):
    scene = trimesh.load(path, process=False)
    meshes = []
    if isinstance(scene, trimesh.Scene):
        for g in scene.geometry.values():
            if isinstance(g, trimesh.Trimesh):
                meshes.append(g)
    else:
        meshes = [scene]
    meshes.sort(key=lambda m: len(m.vertices), reverse=True)
    return meshes


os.makedirs(os.path.dirname(GLB_OUT) or '.', exist_ok=True)
meshes = load_glb(GLB_IN)
m = meshes[0]
_raw, _gj, _bin = glb_read(GLB_IN)
tex, _src = glb_basecolor_image(_gj, _bin)
TEXUP = int(os.environ.get('TEXUP', '0'))
if TEXUP and max(tex.size) < TEXUP:
    tex = tex.resize((TEXUP, TEXUP), Image.LANCZOS)
    print('texture upscaled to', TEXUP)
tex_np = np.array(tex.convert('RGBA'))
TH, TW = tex_np.shape[:2]
verts = np.asarray(m.vertices, dtype=np.float64)
faces = np.asarray(m.faces, dtype=np.int64)
uv = np.asarray(m.visual.uv, dtype=np.float64)
normals_all = np.asarray(m.face_normals, dtype=np.float64)
print('mesh', len(verts), len(faces), 'tex', TW, TH)

# ---- 视图定义：dir = 朝向（面的外法线方向），ua = 该视图画面里的“右”方向 ----
import math
_CU = os.environ.get('CLOSEUP', '0')
CLOSEUP = _CU in ('1', 'm')
MULTI = _CU == 'm'
ONLY = os.environ.get('VIEWS', 'front,left,right' if MULTI else 'front')
HARD = os.environ.get('HARD', '1') == '1'
_all = [
    dict(name='front', dir=np.array([0., 0., 1.]), ua=np.array([1., 0., 0.]), file='front_w.jpg'),
    dict(name='back', dir=np.array([0., 0., -1.]), ua=np.array([-1., 0., 0.]), file='back_w.jpg'),
    dict(name='left', dir=np.array([1., 0., 0.]), ua=np.array([0., 0., -1.]), file='side_l_w.jpg'),
    dict(name='right', dir=np.array([-1., 0., 0.]), ua=np.array([0., 0., 1.]), file='side_r_w.jpg'),
]
if CLOSEUP:
    # 特写 3/4 侧脸图不是 90°，用 AZ 弧度覆盖左右方向（默认 35°）
    azd = float(os.environ.get('CLOSEUP_AZ', '35'))
    for v in _all:
        k = {'left': 1, 'right': -1}.get(v['name'])
        if k:
            a = k * math.radians(azd)
            v['dir'] = np.array([math.sin(a), 0.0, math.cos(a)])
            v['ua'] = np.array([math.cos(a), 0.0, -math.sin(a)])
views = [v for v in _all if v['name'] in ONLY.split(',')]
for v in views:
    img = Image.open(os.path.join(VIEWS_DIR, v['file'])).convert('RGB')
    arr = np.array(img)
    mask = (arr.min(axis=2) < 230)
    col = mask.sum(axis=0); row = mask.sum(axis=1)
    ct = max(6, int(0.012 * arr.shape[1])); rt = max(6, int(0.012 * arr.shape[0]))
    xs = np.where(col >= ct)[0]; ys = np.where(row >= rt)[0]
    v['arr'] = arr
    v['mask'] = mask
    v['bbox'] = (int(xs.min()), int(xs.max()), int(ys.min()), int(ys.max()))
    print('view', v['name'], img.size, 'bbox', v['bbox'])

# ---- 头部/头发区域（顶部 36%，带羽化） ----
up = 1  # Y
lo, hi = verts.min(axis=0), verts.max(axis=0)
height = float(hi[up] - lo[up])
cut = hi[up] - (0.30 if HARD else 0.32) * height
fade = (0.004 if HARD else 0.025) * height
score_v = np.clip((verts[:, up] - (cut - fade)) / fade, 0.0, 1.0)

# ---- 头局部自校准：用「颈→肩宽跳变」当锚点算头专用 affine ----
def _mesh_prof(nb=40, span=0.42):
    out = []
    top = hi[1]
    step = span * height / nb
    for i in range(nb):
        y1 = top - step * i; y0 = y1 - step
        m = (verts[:, 1] <= y1) & (verts[:, 1] > y0) & (verts[:, 2] > 0)
        if m.sum() >= 3:
            xs = verts[m, 0]
            out.append((0.5 * (y0 + y1), float(xs.max() - xs.min()), float(0.5 * (xs.min() + xs.max()))))
    return out


def _img_prof(v, nb=40, span=0.42):
    mask = v['mask']; IH, IW = mask.shape
    by0, by1 = v['bbox'][2], v['bbox'][3]
    out = []
    step = span * (by1 - by0) / nb
    for i in range(nb):
        Y1 = int(by0 + step * i); Y0 = int(min(by0 + step * (i + 1), IH - 1))
        seg = mask[Y1:max(Y1 + 1, Y0 + 1)]
        if seg.any():
            cols = np.where(seg.any(axis=0))[0]
            out.append((0.5 * (Y1 + Y0), float(cols.max() - cols.min()), float(0.5 * (cols.min() + cols.max()))))
    return out


def _jump(prof, min_ratio=1.2):
    best_i, best_r = -1, min_ratio
    for i in range(1, len(prof)):
        if prof[i - 1][1] <= 1e-6:
            continue
        r = prof[i][1] / prof[i - 1][1]
        if r > best_r and prof[i][1] > 0.1:
            best_i, best_r = i, r
    return best_i


def estimate_affine(v):
    bx0, bx1, by0, by1 = v['bbox']
    if CLOSEUP:
        # 特写图：头图上下边缘 = 发顶 .. 颈根；用 mesh 的头顶/颈跳变做锚
        mp = _mesh_prof()
        mi = _jump(mp[3:]); mi = mi + 3 if mi >= 0 else -1
        ym = 0.5 * (mp[mi][0] + mp[mi - 1][0]) if mi >= 0 else hi[1] - 0.155 * height
        sy = (by1 - by0) / max(hi[1] - ym, 1e-6)
        ty = by0 + sy * hi[1]
        yc = 0.5 * (hi[1] + ym)
        m = (verts[:, 1] <= yc + 0.01) & (verts[:, 1] > yc - 0.01) & (verts[:, 2] > 0)
        wm = float(verts[m, 0].max() - verts[m, 0].min()) if m.any() else 0.1
        xc_m = 0.5 * float(verts[m, 0].max() + verts[m, 0].min()) if m.any() else 0.0
        Yc = int(0.5 * (by0 + by1))
        row = v['mask'][Yc]
        cols = np.where(row)[0]
        wi = float(cols.max() - cols.min()) if len(cols) else wm * sy
        xc_i = 0.5 * float(cols.min() + cols.max()) if len(cols) else 0.5 * (bx0 + bx1)
        sx = sy
        tx = xc_i - sx * xc_m
        print('aff closeup: ym', round(ym, 3), 'sx', round(sx, 1), 'sy', round(sy, 1), 'tx', round(tx, 1), 'ty', round(ty, 1))
        return tx, sx, ty, sy, ym, None
    s0 = (by1 - by0) / max(height, 1e-9)
    cx = (bx0 + bx1) * 0.5
    tx0 = cx - 0.5 * (lo[0] + hi[0]) * s0
    ty0 = by0 + hi[1] * s0
    mp = _mesh_prof(); ip = _img_prof(v)
    mi = _jump(mp[3:]); mi = mi + 3 if mi >= 0 else -1
    ii = _jump(ip[3:]); ii = ii + 3 if ii >= 0 else -1
    if mi < 0 or ii < 0:
        print('aff: no jump, fallback'); return tx0, s0, ty0, s0, hi[1] - 0.30 * height, None
    ym = 0.5 * (mp[mi][0] + mp[mi - 1][0])
    Yi = 0.5 * (ip[ii][0] + ip[ii - 1][0])
    sy = (Yi - by0) / max(hi[1] - ym, 1e-6)
    ty = by0 + sy * hi[1]
    head_m = [p for p in mp[:mi] if p[0] > ym]
    head_i = ip[:ii]
    if not head_m or not head_i:
        print('aff: empty head'); return tx0, s0, ty0, s0, ym, None
    yc_m = 0.5 * (hi[1] + ym)
    wm = min(head_m, key=lambda p: abs(p[0] - yc_m))
    Yc_i = 0.5 * (by0 + Yi)
    wi = min(head_i, key=lambda p: abs(p[0] - Yc_i))
    sx = wi[1] / max(wm[1], 1e-6)
    tx = wi[2] - sx * wm[2]
    # 脸部盒（参考图坐标）：中心 x=wi 中心，宽度 ±0.30*头宽，y 从头 30% 到颈
    fb = (wi[2] - 0.30 * wi[1], wi[2] + 0.30 * wi[1], by0 + 0.26 * (Yi - by0), Yi - 0.01 * (Yi - by0))
    print('aff head-jump: ym', round(ym, 3), 'Yjump', round(Yi, 1), 'sx', round(sx, 1), 'sy', round(sy, 1), 'tx', round(tx, 1), 'ty', round(ty, 1), 'facebox', [round(x) for x in fb])
    return tx, sx, ty, sy, ym, fb

_aff_cache = {}
out_tex = tex_np.copy()
touched = 0

# 每个面选一个主视图：法线 dot dir 最大
dots = np.stack([normals_all @ v['dir'] for v in views], axis=1)  # (F,4)
best = dots.argmax(axis=1)
bestdot = dots[np.arange(len(faces)), best]

# 逐面处理
for fi in range(len(faces)):
    d = bestdot[fi]
    if d < (0.12 if HARD else 0.35):
        continue
    tri = faces[fi]
    if score_v[tri].max() <= 0.001:
        continue
    v = views[best[fi]]
    k = best[fi]
    if k not in _aff_cache:
        _aff_cache[k] = estimate_affine(views[k])
    aff_tx, aff_sx, aff_ty, aff_sy, aff_ym, aff_fb = _aff_cache[k]
    if HARD and verts[tri][:, 1].min() < aff_ym - 0.015:
        continue
    w_ang = float(np.clip((d - 0.35) / 0.2, 0.0, 1.0))
    # UV -> 贴图像素（1-v）
    uvp = uv[tri].copy()
    uvp[:, 1] = 1.0 - uvp[:, 1]
    P = np.stack([uvp[:, 0] * TW, uvp[:, 1] * TH], axis=1)
    x0 = max(int(np.floor(P[:, 0].min())) - 1, 0); x1 = min(int(np.ceil(P[:, 0].max())) + 1, TW - 1)
    y0 = max(int(np.floor(P[:, 1].min())) - 1, 0); y1 = min(int(np.ceil(P[:, 1].max())) + 1, TH - 1)
    if x1 < x0 or y1 < y0 or (x1 - x0) > 600 or (y1 - y0) > 600:
        continue
    V = verts[tri]
    hvals = V @ v['ua']
    hmin_all, hmax_all = (verts @ v['ua']).min(), (verts @ v['ua']).max()
    bx0, bx1, by0, by1 = v['bbox']
    img = v['arr']; msk = v['mask']; IH, IW = msk.shape
    a, b, c = P[0], P[1], P[2]
    e0 = b - a; e1 = c - a
    d00 = e0 @ e0; d01 = e0 @ e1; d11 = e1 @ e1
    den = d00 * d11 - d01 * d01
    if abs(den) < 1e-12:
        continue
    wr = score_v[tri]  # 三个顶点的区域权重
    for py in range(y0, y1 + 1):
        for px in range(x0, x1 + 1):
            v2 = np.array([px + 0.5, py + 0.5]) - a
            d20 = v2 @ e0; d21 = v2 @ e1
            w1 = (d11 * d20 - d01 * d21) / den
            w2 = (d00 * d21 - d01 * d20) / den
            w0 = 1.0 - w1 - w2
            if w0 < -0.02 or w1 < -0.02 or w2 < -0.02:
                continue
            wreg = w0 * wr[0] + w1 * wr[1] + w2 * wr[2]
            if wreg <= 0.01:
                continue
            hval = w0 * hvals[0] + w1 * hvals[1] + w2 * hvals[2]
            yval = w0 * V[0, 1] + w1 * V[1, 1] + w2 * V[2, 1]
            # 正交等比：头局部 affine
            X = aff_tx + aff_sx * hval
            Y = aff_ty - aff_sy * yval
            xi = int(round(X)); yi = int(round(Y))
            if xi < 0 or yi < 0 or xi >= IW or yi >= IH or not msk[yi, xi]:
                continue
            if aff_fb is not None and (xi < aff_fb[0] or xi > aff_fb[1] or yi < aff_fb[2] or yi > aff_fb[3]):
                continue
            w = 1.0 if HARD else w_ang * float(np.clip(wreg, 0.0, 1.0))
            c_px = img[yi, xi]
            cur = out_tex[py, px, :3].astype(np.float64)
            out_tex[py, px, :3] = np.clip((1.0 - w) * cur + w * c_px.astype(np.float64), 0, 255).astype(np.uint8)
            out_tex[py, px, 3] = 255
            touched += 1

print('texture pixels repainted', touched)
if touched < 500:
    print('too few pixels repainted, abort'); sys.exit(6)

new_img = Image.fromarray(out_tex, mode='RGBA')
buf_img = io.BytesIO()
new_img.save(buf_img, format='WEBP', lossless=True, quality=80, method=4)
new_bytes = buf_img.getvalue()

# ---- 二进制换贴图 ----
raw = _raw
jlen = struct.unpack_from('<I', raw, 12)[0]
gj = json.loads(raw[20:20 + jlen].decode('utf-8'))
boff = 20 + jlen
blen = struct.unpack_from('<I', raw, boff)[0]
bin_ = bytearray(raw[boff + 8: boff + 8 + blen])
img_idx = gj['materials'][0]['pbrMetallicRoughness']['baseColorTexture']['index']
te = gj['textures'][img_idx]
tex_idx = te.get('source') or te.get('extensions', {}).get('EXT_texture_webp', {}).get('source')
bv_idx = gj['images'][tex_idx]['bufferView']
bv = gj['bufferViews'][bv_idx]
old_off = bv.get('byteOffset', 0); old_len = bv['byteLength']
pad = (4 - (len(new_bytes) % 4)) % 4
nb = new_bytes + b'\x00' * pad
delta = len(nb) - old_len
bin_[old_off:old_off + old_len] = nb
for k, b in enumerate(gj['bufferViews']):
    off = b.get('byteOffset', 0)
    if k != bv_idx and off > old_off:
        b['byteOffset'] = off + delta
gj['bufferViews'][bv_idx]['byteLength'] = len(nb)
gj['images'][tex_idx]['mimeType'] = 'image/webp'
gj['buffers'][0]['byteLength'] = len(bin_)
jb = json.dumps(gj, separators=(',', ':')).encode('utf-8')
jb += b' ' * ((4 - len(jb) % 4) % 4)
bin_ = bytes(bin_) + b'\x00' * ((4 - len(bin_) % 4) % 4)
total_len = 12 + 8 + len(jb) + 8 + len(bin_)
with open(GLB_OUT, 'wb') as f:
    f.write(struct.pack('<4sII', b'glTF', 2, total_len))
    f.write(struct.pack('<II', len(jb), 0x4E4F534A)); f.write(jb)
    f.write(struct.pack('<II', len(bin_), 0x004E4942)); f.write(bin_)
print('exported', GLB_OUT, 'tex', len(nb), 'delta', delta)

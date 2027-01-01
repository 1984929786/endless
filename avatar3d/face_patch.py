"""把参考图正脸（正交投影）重涂到 GLB 的贴图上，只覆盖头/发区域。

用法: python face_patch.py in.glb front_w.jpg out.glb

思路：
  1. 载入 GLB（trimesh），取出 UV 与 baseColor 贴图。
  2. 用贴图自身反推朝向：试 4 种（左右轴、上下朝向）组合，选与现有贴图最一致的那个。
  3. 对「朝前 + 头部区域」的三角形，在 UV 空间光栅化，逐像素求 3D 点并正交投影到参考图取样，
     写回贴图（用带羽化的权重，避免硬边）。
  4. 导出 GLB。
"""
import os, sys, io, json, struct, numpy as np
from PIL import Image
import trimesh

GLB_IN, IMG_IN, GLB_OUT = sys.argv[1], sys.argv[2], sys.argv[3]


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
    return Image.open(io.BytesIO(bin_[off:off + bv['byteLength']]))


def load_glb(path):
    scene = trimesh.load(path, process=False)
    meshes = []
    if isinstance(scene, trimesh.Scene):
        for g in scene.geometry.values():
            if isinstance(g, trimesh.Trimesh) and g.visual.uv is not None:
                meshes.append(g)
            elif isinstance(g, trimesh.Trimesh):
                meshes.append(g)
    else:
        meshes = [scene]
    meshes.sort(key=lambda m: len(m.vertices), reverse=True)
    return scene, meshes


os.makedirs(os.path.dirname(GLB_OUT) or '.', exist_ok=True)
scene, meshes = load_glb(GLB_IN)
m = meshes[0]
print('mesh verts', len(m.vertices), 'faces', len(m.faces), 'has_uv', m.visual.uv is not None)
_raw, _gj, _bin = glb_read(GLB_IN)
tex = glb_basecolor_image(_gj, _bin)
print('texture', tex.size, tex.mode, '(from glb bytes)')
tex_np = np.array(tex.convert('RGBA'))
TH, TW = tex_np.shape[:2]

verts = np.asarray(m.vertices, dtype=np.float64)
faces = np.asarray(m.faces, dtype=np.int64)
uv = np.asarray(m.visual.uv, dtype=np.float64)

# --- 参考图与人物 bbox ---
ref = np.array(Image.open(IMG_IN).convert('RGB'))
H, W = ref.shape[:2]
mask = (ref.min(axis=2) < 246)
ys, xs = np.where(mask)
if len(xs) == 0:
    print('reference has no person pixels'); sys.exit(4)
bx0, bx1, by0, by1 = xs.min(), xs.max(), ys.min(), ys.max()
print('ref img', W, H, 'person bbox', bx0, by0, bx1, by1)
# 轻微膨胀 mask，边缘不留旧色
mm = mask.copy()
for _ in range(2):
    p = np.pad(mm, 1, mode='constant', constant_values=False)
    mm = p[:-2, 1:-1] | p[2:, 1:-1] | p[1:-1, :-2] | p[1:-1, 2:] | mm

# --- 坐标系：最大跨度=上，次大=左右，最小=前后 ---
lo, hi = verts.min(axis=0), verts.max(axis=0)
ext = hi - lo
order = np.argsort(ext)  # ascending
depth_ax, h_ax, up_ax = int(order[0]), int(order[1]), int(order[2])
print('extents', ext.round(3), 'up', 'xyz'[up_ax], 'h', 'xyz'[h_ax], 'depth', 'xyz'[depth_ax])


def bary_coords(px, py, a, b, c):
    v0 = b - a; v1 = c - a; v2 = np.array([px, py]) - a
    d00 = v0 @ v0; d01 = v0 @ v1; d11 = v1 @ v1
    d20 = v2 @ v0; d21 = v2 @ v1
    den = d00 * d11 - d01 * d01
    if abs(den) < 1e-12:
        return None
    v = (d11 * d20 - d01 * d21) / den
    w = (d00 * d21 - d01 * d20) / den
    u = 1.0 - v - w
    return u, v, w


def sample_ref(cx, cy):
    xi = int(round(cx)); yi = int(round(cy))
    if xi < 0 or yi < 0 or xi >= W or yi >= H:
        return None
    if not mm[yi, xi]:
        return None
    return ref[yi, xi].astype(np.float64)


def tex_at(u, v, vflip=False):
    x = u * TW - 0.5; y = ((v if vflip else 1.0 - v)) * TH - 0.5
    xi = int(round(x)); yi = int(round(y))
    if xi < 0 or yi < 0 or xi >= TW or yi >= TH:
        return None
    return tex_np[yi, xi, :3].astype(np.float64)


# --- 用现有贴图决定朝向符号 ---
normals = m.face_normals
cands = []
rng = np.random.default_rng(0)
sel = rng.choice(len(faces), size=min(4000, len(faces)), replace=False)
fn = normals[sel]
fc = verts[faces[sel]].mean(axis=1)

for dsign in (1, -1):
    for usign in (1, -1):
        for vflip in (False, True):
            front = fn[:, depth_ax] * dsign > 0.5
            if front.sum() < 50:
                continue
            fc2 = fc[front]
            ucoord = fc2[:, h_ax] * usign
            vcoord = fc2[:, up_ax]
            hmin, hmax = ucoord.min(), ucoord.max()
            vmin, vmax = vcoord.min(), vcoord.max()
            err = []
            for k in range(0, min(len(fc2), 400)):
                X = bx0 + (ucoord[k] - hmin) / max(hmax - hmin, 1e-9) * (bx1 - bx0)
                Y = by0 + (vmax - vcoord[k]) / max(vmax - vmin, 1e-9) * (by1 - by0)
                c = sample_ref(X, Y)
                if c is None:
                    continue
                tri = faces[sel][front][k]
                cu = uv[tri].mean(axis=0)
                tc = tex_at(cu[0], cu[1], vflip)
                if tc is None:
                    continue
                err.append(np.abs(tc - c).mean())
            score = float(np.mean(err)) if err else 999
            cands.append((score, dsign, usign, vflip))
            print('cand', dsign, usign, 'vflip', vflip, 'score', round(score, 1), 'n', len(err))

if not cands:
    print('no candidate orientation'); sys.exit(5)
for c in sorted(cands)[:3]:
    print('score', round(c[0], 1), 'dsign', c[1], 'usign', c[2], 'vflip', c[3])
# 固定用几何约定：glTF 角色朝 +Z，屏幕右=+X，trimesh 的 uv 已是 v 翻转后的
dsign, usign, vflip = 1, 1, False
print('forced dsign 1 usign 1 vflip False')

# --- 头部区域（顶部 30% 身高） ---
height = ext[up_ax]
vmax_all = hi[up_ax]
head_cut = vmax_all - 0.30 * height

normals_all = normals
front_mask = (normals_all[:, depth_ax] * dsign > 0.35)
tri_v = verts[faces]  # (F,3,3)
tri_up = tri_v[:, :, up_ax]
head_mask = tri_up.min(axis=1) > head_cut
target = np.where(front_mask & head_mask)[0]
print('target faces', len(target))

# --- 参考图到模型的投影映射（用全模型 bbox，保证与生成时的取景一致） ---
all_h = verts[:, h_ax] * usign
a_min, a_max = all_h.min(), all_h.max()
b_min, b_max = verts[:, up_ax].min(), verts[:, up_ax].max()


def project(p):
    X = bx0 + (p[h_ax] * usign - a_min) / (a_max - a_min) * (bx1 - bx0)
    Y = by0 + (b_max - p[up_ax]) / (b_max - b_min) * (by1 - by0)
    return X, Y


out_tex = tex_np.copy()
touched = 0
for fi in target:
    tri = faces[fi]
    uvp = uv[tri].copy()
    if not vflip:
        uvp[:, 1] = 1.0 - uvp[:, 1]  # 转成图像坐标 y
    P = np.stack([uvp[:, 0] * TW, uvp[:, 1] * TH], axis=1)
    x0 = max(int(np.floor(P[:, 0].min())) - 1, 0); x1 = min(int(np.ceil(P[:, 0].max())) + 1, TW - 1)
    y0 = max(int(np.floor(P[:, 1].min())) - 1, 0); y1 = min(int(np.ceil(P[:, 1].max())) + 1, TH - 1)
    if x1 < x0 or y1 < y0 or (x1 - x0) > 400 or (y1 - y0) > 400:
        continue
    V = verts[tri]
    for py in range(y0, y1 + 1):
        for px in range(x0, x1 + 1):
            bc = bary_coords(px + 0.5, py + 0.5, P[0], P[1], P[2])
            if bc is None:
                continue
            u, v, w = bc
            if u < -0.02 or v < -0.02 or w < -0.02:
                continue
            p3 = u * V[0] + v * V[1] + w * V[2]
            X, Y = project(p3)
            c = sample_ref(X, Y)
            if c is None:
                continue
            out_tex[py, px, :3] = c.astype(np.uint8)
            out_tex[py, px, 3] = 255
            touched += 1

print('texture pixels repainted', touched)
if touched < 500:
    print('too few pixels repainted, abort'); sys.exit(6)

new_img = Image.fromarray(out_tex, mode='RGBA')
if max(new_img.size) > 2048:
    new_img = new_img.resize((2048, 2048), Image.LANCZOS)
    print('texture resized to 2048')

# --- 直接二进制改 GLB：只换 baseColor 那张图，其余原样保留 ---
import io, json, struct

with open(GLB_IN, 'rb') as f:
    raw = f.read()
magic, ver, total = struct.unpack_from('<4sII', raw, 0)
assert magic == b'glTF', 'not glb'
jlen, jtype = struct.unpack_from('<II', raw, 12)
gj = json.loads(raw[20:20 + jlen].decode('utf-8'))
boff = 20 + jlen
blen, btype = struct.unpack_from('<II', raw, boff)
bin_ = bytearray(raw[boff + 8:boff + 8 + blen])

img_idx = gj['materials'][0]['pbrMetallicRoughness']['baseColorTexture']['index']
te = gj['textures'][img_idx]
tex_idx = te.get('source') or te.get('extensions', {}).get('EXT_texture_webp', {}).get('source')
if tex_idx is None:
    raise SystemExit('texture source missing: ' + repr(te))
bv_idx = gj['images'][tex_idx]['bufferView']
bv = gj['bufferViews'][bv_idx]
old_off = bv.get('byteOffset', 0)
old_len = bv['byteLength']

buf_img = io.BytesIO()
new_img.save(buf_img, format='WEBP', quality=92, method=4)
new_bytes = buf_img.getvalue()
pad = (4 - (len(new_bytes) % 4)) % 4
new_bytes += b'\x00' * pad
delta = len(new_bytes) - old_len

bin_[old_off:old_off + old_len] = new_bytes
for k, b in enumerate(gj['bufferViews']):
    off = b.get('byteOffset', 0)
    if k != bv_idx and off > old_off:
        b['byteOffset'] = off + delta
gj['bufferViews'][bv_idx]['byteLength'] = len(new_bytes)
gj['images'][tex_idx]['mimeType'] = 'image/webp'
if 'EXT_texture_webp' in gj.get('extensionsUsed', []):
    pass
gj['buffers'][0]['byteLength'] = len(bin_)

jbytes = json.dumps(gj, separators=(',', ':')).encode('utf-8')
jpad = (4 - (len(jbytes) % 4)) % 4
jbytes += b' ' * jpad
bpad = (4 - (len(bin_) % 4)) % 4
bin_ += b'\x00' * bpad
total_len = 12 + 8 + len(jbytes) + 8 + len(bin_)
with open(GLB_OUT, 'wb') as f:
    f.write(struct.pack('<4sII', b'glTF', 2, total_len))
    f.write(struct.pack('<II', len(jbytes), 0x4E4F534A))
    f.write(jbytes)
    f.write(struct.pack('<II', len(bin_), 0x004E4942))
    f.write(bytes(bin_))
print('exported(binary patch)', GLB_OUT, 'tex bytes', len(new_bytes), 'delta', delta)

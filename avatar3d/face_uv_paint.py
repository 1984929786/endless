"""把三张脸部特写按新 HeadUV 重新投影烘焙进头部贴图（python3 + numpy，不用 Cycles bake）。
用法: python3 face_uv_paint.py split.glb views_dir out.glb [size]
"""
import sys, json, struct, io
import numpy as np
from PIL import Image

GLB, VIEWS_DIR, OUT = sys.argv[1], sys.argv[2], sys.argv[3]
SIZE = int(sys.argv[4]) if len(sys.argv) > 4 else 4096
import math
AZ = math.radians(35.0)

raw = open(GLB, 'rb').read()
jl = struct.unpack_from('<I', raw, 12)[0]
gj = json.loads(raw[20:20 + jl].decode())
boff = 20 + jl
blen = struct.unpack_from('<I', raw, boff)[0]
bin_ = bytearray(raw[boff + 8: boff + 8 + blen])


def read_acc(ai):
    a = gj['accessors'][ai]
    bv = gj['bufferViews'][a['bufferView']]
    off = (bv.get('byteOffset') or 0) + (a.get('byteOffset') or 0)
    comps = {'SCALAR': 1, 'VEC2': 2, 'VEC3': 3, 'VEC4': 4}[a['type']]
    dt = {5120: np.int8, 5121: np.uint8, 5123: np.uint16, 5125: np.uint32, 5126: np.float32}[a['componentType']]
    arr = np.frombuffer(bytes(bin_), dtype=dt, count=a['count'] * comps, offset=off)
    return arr.reshape(a['count'], comps) if comps > 1 else arr


print('meshes', len(gj['meshes']), 'mats', [m.get('name') for m in gj['materials']])
for _m in gj['meshes']:
    for _p in _m['primitives']:
        print(' prim mat', _p.get('material'), 'idx', gj['accessors'][_p['indices']]['count'], 'attrs', list(_p['attributes'].keys()))
# 找 HeadMat 的 primitive
head_prim = None
for m in gj['meshes']:
    for p in m['primitives']:
        mi = p.get('material')
        nm = gj['materials'][mi].get('name', '') if mi is not None else ''
        if 'HeadMat' in nm:
            head_prim = p
if head_prim is None:
    print('no HeadMat primitive; prims:', [(p.get('material'), gj['materials'][p.get('material', 0)].get('name')) for m in gj['meshes'] for p in m['primitives']])
    # 退而求其次：面数最少的 primitive
    head_prim = min([p for m in gj['meshes'] for p in m['primitives']], key=lambda p: gj['accessors'][p['indices']]['count'])
verts = read_acc(head_prim['attributes']['POSITION']).astype(np.float64)
uv_ai = head_prim['attributes'].get('TEXCOORD_1') or head_prim['attributes']['TEXCOORD_0']
print('using uv attr', 'TEXCOORD_1' if 'TEXCOORD_1' in head_prim['attributes'] else 'TEXCOORD_0')
uv = read_acc(uv_ai).astype(np.float64)
idx = read_acc(head_prim['indices']).astype(np.int64).reshape(-1, 3)
faces = idx
v0 = verts[faces[:, 0]]; v1 = verts[faces[:, 1]]; v2 = verts[faces[:, 2]]
normals = np.cross(v1 - v0, v2 - v0)
normals /= np.maximum(np.linalg.norm(normals, axis=1, keepdims=True), 1e-12)
print('head prim faces', len(faces), 'verts', len(verts))
hi, lo = verts.max(0), verts.min(0)
ym, ytop = float(lo[1]), float(hi[1])
print('head y', round(ym, 4), round(ytop, 4))

views = [
    dict(name='front', dir=np.array([0., 0., 1.]), ua=np.array([1., 0., 0.]), file='front_w.jpg'),
    dict(name='left', dir=np.array([math.sin(AZ), 0., math.cos(AZ)]), ua=np.array([math.cos(AZ), 0., -math.sin(AZ)]), file='side_l_w.jpg'),
    dict(name='right', dir=np.array([-math.sin(AZ), 0., math.cos(AZ)]), ua=np.array([math.cos(AZ), 0., math.sin(AZ)]), file='side_r_w.jpg'),
]
for v in views:
    arr = np.array(Image.open(VIEWS_DIR + '/' + v['file']).convert('RGB'))
    mask = arr.min(axis=2) < 230
    col = mask.sum(axis=0); row = mask.sum(axis=1)
    ct = max(6, int(0.012 * arr.shape[1])); rt = max(6, int(0.012 * arr.shape[0]))
    xs = np.where(col >= ct)[0]; ys = np.where(row >= rt)[0]
    bx0, bx1, by0, by1 = int(xs.min()), int(xs.max()), int(ys.min()), int(ys.max())
    v.update(arr=arr, mask=mask, bbox=(bx0, bx1, by0, by1))
    sy = (by1 - by0) / max(ytop - ym, 1e-6)
    ty = by0 + sy * ytop
    yc = 0.5 * (ytop + ym)
    Yc = int(0.5 * (by0 + by1))
    cols = np.where(mask[Yc])[0]
    xc_i = 0.5 * (cols.min() + cols.max()) if len(cols) else 0.5 * (bx0 + bx1)
    m = (verts[:, 1] <= yc + 0.01) & (verts[:, 1] > yc - 0.01) & (verts[:, 2] > 0)
    xc_m = 0.5 * (verts[m, 0].max() + verts[m, 0].min()) if m.any() else 0.0
    sx = sy
    tx = xc_i - sx * xc_m
    v.update(tx=tx, sx=sx, ty=ty, sy=sy)
    print('aff', v['name'], 'sx', round(sx, 1), 'sy', round(sy, 1), 'tx', round(tx, 1), 'ty', round(ty, 1))

out_tex = np.full((SIZE, SIZE, 3), 255, dtype=np.uint8)
TW = TH = SIZE
touched = 0
for fi in range(len(faces)):
    n = normals[fi]
    ds = [float(n @ v['dir']) for v in views]
    k = int(np.argmax(ds))
    if ds[k] < 0.10:
        continue
    v = views[k]
    tri = faces[fi]
    uvp = uv[tri]
    P = np.stack([uvp[:, 0] * TW, (1.0 - uvp[:, 1]) * TH], axis=1)
    x0 = max(int(P[:, 0].min()) - 1, 0); x1 = min(int(P[:, 0].max()) + 2, TW)
    y0 = max(int(P[:, 1].min()) - 1, 0); y1 = min(int(P[:, 1].max()) + 2, TH)
    if x1 <= x0 or y1 <= y0 or (x1 - x0) > 512 or (y1 - y0) > 512:
        continue
    xs = np.arange(x0, x1) + 0.5; ys = np.arange(y0, y1) + 0.5
    X, Y = np.meshgrid(xs, ys)
    p0, p1, p2 = P
    e0 = p1 - p0; e1 = p2 - p0
    den = e0[0] * e1[1] - e0[1] * e1[0]
    if abs(den) < 1e-12:
        continue
    dx = X - p0[0]; dy = Y - p0[1]
    w1 = (dx * e1[1] - dy * e1[0]) / den
    w2 = (e0[0] * dy - e0[1] * dx) / den
    w0 = 1.0 - w1 - w2
    inside = (w0 >= -0.02) & (w1 >= -0.02) & (w2 >= -0.02)
    if not inside.any():
        continue
    V = verts[tri]
    P3 = (w0[..., None] * V[0] + w1[..., None] * V[1] + w2[..., None] * V[2])
    hval = P3[..., 0]; yval = P3[..., 1]
    Xi = np.rint(v['tx'] + v['sx'] * hval).astype(int)
    Yi = np.rint(v['ty'] - v['sy'] * yval).astype(int)
    arr = v['arr']; mask = v['mask']; IH, IW = mask.shape
    ok = inside & (Xi >= 0) & (Yi >= 0) & (Xi < IW) & (Yi < IH)
    if not ok.any():
        continue
    Xi2 = Xi[ok]; Yi2 = Yi[ok]
    m2 = mask[Yi2, Xi2]
    if not m2.any():
        continue
    sel_x = Xi2[m2]; sel_y = Yi2[m2]
    pyy, pxx = np.where(ok)
    pyy = pyy[m2] + y0; pxx = pxx[m2] + x0
    out_tex[pyy, pxx] = arr[sel_y, sel_x]
    touched += int(m2.sum())

print('painted texels', touched)

# --- 写回 glb：找 HeadMat 的 baseColor image 并替换 ---
img_pil = Image.fromarray(out_tex, 'RGB')
buf = io.BytesIO()
img_pil.save(buf, format='JPEG', quality=95)
nb = buf.getvalue()
if len(nb) % 4:
    nb += b'\x00' * (4 - len(nb) % 4)

# 找 head 材质：名字含 HeadMat；否则最后加的材质
mat_idx = None
for i, m in enumerate(gj.get('materials', [])):
    if 'HeadMat' in (m.get('name') or ''):
        mat_idx = i
if mat_idx is None:
    mat_idx = len(gj['materials']) - 1
print('mat_idx', mat_idx, gj['materials'][mat_idx].get('name'))
te_i = gj['materials'][mat_idx]['pbrMetallicRoughness']['baseColorTexture']['index']
te = gj['textures'][te_i]
src = te.get('source')
if src is None:
    src = te.get('extensions', {}).get('EXT_texture_webp', {}).get('source')
bv_idx = gj['images'][src]['bufferView']
bv = gj['bufferViews'][bv_idx]
old_off = bv.get('byteOffset', 0); old_len = bv['byteLength']
delta = len(nb) - old_len
bin_[old_off:old_off + old_len] = nb
for i, b in enumerate(gj['bufferViews']):
    if i != bv_idx and b.get('byteOffset', 0) > old_off:
        b['byteOffset'] = b.get('byteOffset', 0) + delta
gj['bufferViews'][bv_idx]['byteLength'] = len(nb)
gj['images'][src]['mimeType'] = 'image/jpeg'
gj['textures'][te_i] = {'source': src}
gj['buffers'][0]['byteLength'] = len(bin_)
jb = json.dumps(gj, separators=(',', ':')).encode()
if len(jb) % 4:
    jb += b' ' * (4 - len(jb) % 4)
bb = bytes(bin_)
if len(bb) % 4:
    bb += b'\x00' * (4 - len(bb) % 4)
total = 12 + 8 + len(jb) + 8 + len(bb)
with open(OUT, 'wb') as f:
    f.write(struct.pack('<4sII', b'glTF', 2, total))
    f.write(struct.pack('<II', len(jb), 0x4E4F534A)); f.write(jb)
    f.write(struct.pack('<II', len(bb), 0x004E4942)); f.write(bb)
print('exported', OUT, 'tex', len(nb), 'delta', delta)

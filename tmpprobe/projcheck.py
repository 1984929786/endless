import json, struct, numpy as np, trimesh
from PIL import Image
p = 'avatar3d/gen/ap5_turbo_ci.glb'
raw = open(p, 'rb').read(); jl = struct.unpack_from('<I', raw, 12)[0]
gj = json.loads(raw[20:20 + jl].decode()); boff = 20 + jl + 8
a = gj['accessors'][gj['meshes'][0]['primitives'][0]['attributes']['POSITION']]
bv = gj['bufferViews'][a['bufferView']]
off = boff + (bv.get('byteOffset') or 0) + (a.get('byteOffset') or 0)
pos = np.frombuffer(raw, dtype=np.float32, count=a['count'] * 3, offset=off).reshape(-1, 3)
print('pos min', pos.min(0), 'max', pos.max(0))
hi = pos.max(0); lo = pos.min(0); H = hi[1] - lo[1]
print('height', H)
top = pos[pos[:, 1] > hi[1] - 0.02]
print('top verts mean', top.mean(0), 'n', len(top))
# image
img = np.array(Image.open('avatar3d/ref3d/apose5/front_w.jpg').convert('RGB'))
mask = img.min(axis=2) < 230
col = mask.sum(axis=0); row = mask.sum(axis=1)
ct = max(6, int(0.012 * img.shape[1])); rt = max(6, int(0.012 * img.shape[0]))
xs = np.where(col >= ct)[0]; ys = np.where(row >= rt)[0]
bx0, bx1, by0, by1 = xs.min(), xs.max(), ys.min(), ys.max()
print('bbox', bx0, bx1, by0, by1, 'img', img.shape)
sc = (by1 - by0) / H
xh = (bx0 + bx1) / 2 + (pos[:, 0] - 0.5 * (lo[0] + hi[0])) * sc
yh = by0 + (hi[1] - pos[:, 1]) * sc
print('x head range', xh.min(), xh.max(), 'y range', yh.min(), yh.max())
# sample top vertex color
i = np.argmax(pos[:, 1]); X, Y = xh[i], yh[i]
print('top vertex at img', X, Y, 'color', img[int(Y), int(X)])
# check the face area: find vertices with y in top 8%
m = pos[:, 1] > hi[1] - 0.08 * H
print('head slice n', m.sum(), 'x span', xh[m].min(), xh[m].max(), 'y span', yh[m].min(), yh[m].max())
# 中位数颜色
cols = []
for k in np.where(m)[0][::50]:
    cols.append(img[int(yh[k]), int(xh[k])])
print('sample colors mean', np.mean(cols, 0))

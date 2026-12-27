"""给无 UV 的网格（Hunyuan3D-2.1 shape）做 UV 展开，输出 OBJ（v/vt/vn/f）。
先用 quadric 简化压面数（减少碎图块），再 xatlas 展 UV。
用法: python unwrap_uv.py in.glb out.obj [target_faces]
"""
import sys
import numpy as np
import trimesh
import xatlas

inp, outp = sys.argv[1], sys.argv[2]
target = int(sys.argv[3]) if len(sys.argv) > 3 else 30000
m = trimesh.load(inp, force='mesh', process=False)
v = np.asarray(m.vertices, dtype=np.float32)
f = np.asarray(m.faces, dtype=np.uint32)
print('in verts', len(v), 'faces', len(f))
if len(f) > target:
    try:
        import fast_simplification
        v2, f2 = fast_simplification.simplify(v, f, target_reduction=1.0 - target / len(f))
        v = np.asarray(v2, dtype=np.float32)
        f = np.asarray(f2, dtype=np.uint32)
        print('simplified ->', len(v), len(f))
    except Exception as e:
        print('simplify skipped:', repr(e))

vmapping = indices = uvs = None
try:
    atlas = xatlas.Atlas()
    atlas.add_mesh(v, f)
    co = xatlas.ChartOptions()
    co.max_cost = 6.0
    co.max_iterations = 2
    po = xatlas.PackOptions()
    po.resolution = 4096
    po.padding = 24
    po.bilinear = True
    atlas.generate(co, po)
    vmapping, indices, uvs = atlas[0]
    print('atlas.generate ok')
except Exception as e:
    print('Atlas API failed:', repr(e))
    vmapping, indices, uvs = xatlas.parametrize(v, f)

nv = v[vmapping].astype(np.float64)
nf = indices.astype(np.int64)
print('out verts', len(nv), 'faces', len(nf), 'uv', uvs.shape, 'uvrange', float(uvs.min()), float(uvs.max()))
mesh = trimesh.Trimesh(vertices=nv, faces=nf, process=False)
vn = mesh.vertex_normals
with open(outp, 'w') as fp:
    fp.write('o unwrapped\n')
    for p in nv:
        fp.write('v %.6f %.6f %.6f\n' % (p[0], p[1], p[2]))
    for t in uvs:
        fp.write('vt %.6f %.6f\n' % (t[0], t[1]))
    for n in vn:
        fp.write('vn %.6f %.6f %.6f\n' % (n[0], n[1], n[2]))
    for tri in nf:
        a, b, c = tri[0] + 1, tri[1] + 1, tri[2] + 1
        fp.write('f %d/%d/%d %d/%d/%d %d/%d/%d\n' % (a, a, a, b, b, b, c, c, c))
print('wrote', outp)

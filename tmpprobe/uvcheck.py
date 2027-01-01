import json, struct, numpy as np, trimesh, sys
p = 'avatar3d/gen/ap4_turbo_tex.glb'
raw = open(p, 'rb').read()
jl = struct.unpack_from('<I', raw, 12)[0]
gj = json.loads(raw[20:20 + jl].decode())
boff = 20 + jl + 8
def acc(i):
    a = gj['accessors'][i]
    bv = gj['bufferViews'][a['bufferView']]
    off = boff + (bv.get('byteOffset') or 0) + (a.get('byteOffset') or 0)
    n = a['count'];
    comps = {'SCALAR': 1, 'VEC2': 2, 'VEC3': 3}[a['type']]
    dt = {5126: np.float32, 5125: np.uint32, 5123: np.uint16}[a['componentType']]
    return np.frombuffer(raw, dtype=dt, count=n * comps, offset=off).reshape(n, comps)
uv_raw = acc(2); pos_raw = acc(1)
print('raw uv first', uv_raw[:3], 'min', uv_raw.min(0), 'max', uv_raw.max(0))
print('raw pos first', pos_raw[:3], 'min', pos_raw.min(0), 'max', pos_raw.max(0))
m = trimesh.load(p, process=False)
mesh = list(m.geometry.values())[0] if isinstance(m, trimesh.Scene) else m
print('trimesh verts', mesh.vertices.shape, 'meshes', len(m.geometry) if isinstance(m, trimesh.Scene) else 1)
print('tri uv first', mesh.visual.uv[:3])
print('tri uv range', mesh.visual.uv.min(0), mesh.visual.uv.max(0))
print('tri pos first', mesh.vertices[:3])
print('tri pos range', mesh.vertices.min(0), mesh.vertices.max(0))
print('uv equal?', np.allclose(mesh.visual.uv, uv_raw, atol=1e-5), 'maxdiff', np.abs(mesh.visual.uv - uv_raw).max() if mesh.visual.uv.shape == uv_raw.shape else 'shape')
print('index accessor', gj['accessors'][0]['count'], 'trimesh faces', mesh.faces.shape)

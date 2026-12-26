"""TripoSR 的 xatlas.export 输出的是 OBJ 文本 + 单独 texture.png（没有 mtl）。
把它们合成一个带贴图的 GLB。
用法: python obj2glb.py mesh.obj texture.png out.glb
"""
import sys
import trimesh
from PIL import Image
from trimesh.visual import TextureVisuals
from trimesh.visual.material import PBRMaterial

obj, tex, out = sys.argv[1], sys.argv[2], sys.argv[3]
m = trimesh.load(obj, file_type='obj', process=False, maintain_order=True)
uv = getattr(m.visual, 'uv', None)
print('verts', len(m.vertices), 'faces', len(m.faces), 'uv', None if uv is None else len(uv))
img = Image.open(tex)
mat = PBRMaterial(baseColorTexture=img, metallicFactor=0.0, roughnessFactor=0.85)
m.visual = TextureVisuals(uv=uv, material=mat)
m.export(out)
print('exported', out)

import numpy as np, trimesh, sys
for p in ['avatar3d/gen/ap5_turbo_ci.glb', 'avatar3d/gen/ap4_turbo_tex.glb']:
    m = trimesh.load(p, process=False)
    mesh = list(m.geometry.values())[0] if isinstance(m, trimesh.Scene) else m
    v = np.asarray(mesh.vertices); f = np.asarray(mesh.faces)
    n = np.asarray(mesh.face_normals)
    hi = v.max(0); lo = v.min(0)
    # 找脸高度的面：y 在 0.33~0.42，|x|<0.05
    c = v[f].mean(1)
    sel = (c[:, 1] > 0.33) & (c[:, 1] < 0.42) & (np.abs(c[:, 0]) < 0.05)
    print(p, 'n', sel.sum(), 'mean normal', n[sel].mean(0).round(3), 'z>0 frac', (n[sel][:, 2] > 0).mean().round(2))
    # 全身：法线朝 +Z 的比例
    print('  global z>0 frac', (n[:, 2] > 0).mean().round(2), 'mean', n.mean(0).round(3))

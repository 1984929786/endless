"""对 avatar3d/views 下四张视图做 rembg 人像掩码。
输出 out/mask_<view>.png（灰度 0-255）。
"""
import os
from PIL import Image
from rembg import remove, new_session

session = new_session("u2net_human_seg")
os.makedirs("out", exist_ok=True)
for name in ["front", "back", "left", "right"]:
    p = f"avatar3d/views/{name}.png"
    im = Image.open(p).convert("RGB")
    m = remove(im, session=session, only_mask=True)
    m = m.convert("L")
    m.save(f"out/mask_{name}.png")
    print(name, m.size)
print("done")

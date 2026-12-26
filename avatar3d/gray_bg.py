"""把透明底 webp 合成到灰底（128,128,128），带 5% 留白，输出 RGB png。
TripoSR 的 --no-remove-bg 要求灰底、主体居中且大小合适。"""
import sys
from PIL import Image

src, dst = sys.argv[1], sys.argv[2]
im = Image.open(src).convert('RGBA')
w, h = im.size
side = int(max(w, h) * 1.10)
canvas = Image.new('RGBA', (side, side), (128, 128, 128, 255))
canvas.paste(im, ((side - w) // 2, (side - h) // 2), im)
canvas.convert('RGB').save(dst)
print('saved', dst, canvas.size)

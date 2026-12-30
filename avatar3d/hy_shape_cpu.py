import os, sys, time
import torch
import psutil

sys.path.insert(0, '/tmp/hy/hy3dshape')
from hy3dshape.pipelines import Hunyuan3DDiTFlowMatchingPipeline

def mem(tag):
    p = psutil.Process()
    print('[mem %s] rss=%.1fGB sys_avail=%.1fGB' % (tag, p.memory_info().rss / 1e9,
          psutil.virtual_memory().available / 1e9), flush=True)

src = sys.argv[1]
out = sys.argv[2]
octree = int(os.environ.get('OCT', '384'))
steps = int(os.environ.get('STEPS', '30'))
dt = os.environ.get('DTYPE', 'fp16')
dtype = torch.bfloat16 if dt == 'bf16' else (torch.float16 if dt == 'fp16' else torch.float32)

# 省内存：ckpt 用 mmap 读 + 模型用 fp16 初始化，避免 6.6G ckpt + 13G fp32 模型同时驻留
_orig_load = torch.load

def _mmap_load(*a, **k):
    if len(a) >= 1 and isinstance(a[0], str) and a[0].endswith('.ckpt'):
        k.setdefault('mmap', True)
    return _orig_load(*a, **k)

torch.load = _mmap_load
if dtype == torch.float16:
    torch.set_default_dtype(torch.float16)

mem('start')
print('loading pipeline', dt, flush=True)
t0 = time.time()
pipe = Hunyuan3DDiTFlowMatchingPipeline.from_pretrained(
    'tencent/Hunyuan3D-2.1', subfolder='hunyuan3d-dit-v2-1',
    device='cpu', dtype=dtype)
print('loaded in %.1fs' % (time.time() - t0), flush=True)
mem('loaded')

t0 = time.time()
mesh = pipe(image=src, num_inference_steps=steps, guidance_scale=5.0,
            octree_resolution=octree)[0]
print('generated in %.1fs' % (time.time() - t0), flush=True)
mem('generated')
os.makedirs(os.path.dirname(out) or '.', exist_ok=True)
mesh.export(out)
print('saved', out, os.path.getsize(out), flush=True)

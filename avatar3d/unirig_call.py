"""调 UniRig 的 HF Space 给减面模型自动绑骨。
用法: python unirig_call.py <space_id> in.glb out.glb
"""
import sys, shutil, json, struct
from gradio_client import Client, handle_file

space, inp, outp = sys.argv[1], sys.argv[2], sys.argv[3]
client = Client(space)
res = client.predict(handle_file(inp), api_name="/rig_model")
print('RESULT', str(res)[:600])

if not isinstance(res, (list, tuple)) or len(res) < 2:
    raise SystemExit('unexpected result ' + repr(res))
path, status = res[0], res[1]
print('STATUS', status)
if isinstance(path, dict):
    path = path.get('path') or path.get('url')
if not path:
    raise SystemExit('no output file')
shutil.copy(path, outp)

b = open(outp, 'rb').read()
jl = struct.unpack_from('<I', b, 12)[0]
j = json.loads(b[20:20 + jl].decode('utf8'))
skins = j.get('skins', [])
print('meshes', len(j.get('meshes', [])), 'skins', len(skins))
for s in skins:
    names = [j['nodes'][i].get('name', '?') for i in s['joints']]
    print('JOINTS', len(names), names)
print('nodes', len(j.get('nodes', [])), 'anims', len(j.get('animations', [])))
print('saved', outp, len(b))

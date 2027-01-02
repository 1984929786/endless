"""调 SkinTokens（UniRig 继任，TokenRig）HF Space 给网格自动绑定。
用法: python skintoken_call.py <space_id> in.glb out.glb
"""
import sys, shutil, json, struct
from gradio_client import Client, handle_file

space, inp, outp = sys.argv[1], sys.argv[2], sys.argv[3]
client = Client(space)
print('API:', list(client.view_api(return_format='dict').get('named_endpoints', {}).keys()))
res = client.predict(
    [handle_file(inp)],  # files
    api_name='/run_gradio',
)
print('RESULT', str(res)[:500])

path = None
if isinstance(res, (list, tuple)):
    for x in res:
        if isinstance(x, dict) and ('path' in x or 'url' in x):
            path = x.get('path') or x.get('url')
        elif isinstance(x, str) and (x.endswith('.glb') or x.endswith('.zip')):
            path = x
if not path:
    raise SystemExit('no output file in result ' + repr(res)[:500])
shutil.copy(path, outp)

b = open(outp, 'rb').read()
print('out size', len(b), 'magic', b[:4])
if b[:4] == b'glTF':
    jl = struct.unpack_from('<I', b, 12)[0]
    j = json.loads(b[20:20 + jl].decode('utf8'))
    skins = j.get('skins', [])
    print('meshes', len(j.get('meshes', [])), 'skins', len(skins), 'anims', len(j.get('animations', [])))
    for s in skins:
        names = [j['nodes'][i].get('name', '?') for i in s['joints']]
        print('JOINTS', len(names), names[:60])

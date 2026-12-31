import json, sys, os, shutil

def main():
    from gradio_client import Client, handle_file
    spec_path = sys.argv[1]
    out = sys.argv[2]
    with open(spec_path, 'r') as f:
        spec = json.load(f)
    space = spec['space']
    api = spec['api']
    args = spec.get('args', {})

    def conv(v):
        if isinstance(v, str) and v.startswith('FILE:'):
            p = v[5:]
            print('input file', p, os.path.getsize(p) if os.path.exists(p) else 'MISSING')
            return handle_file(p)
        if isinstance(v, list):
            return [conv(x) for x in v]
        if isinstance(v, dict):
            return {k: conv(x) for k, x in v.items()}
        return v

    client = Client(space)
    print('connected', space, flush=True)
    res = client.predict(api_name=api, **conv(args))
    print('RESULT_TYPE', type(res), flush=True)
    print('RESULT', repr(res)[:2000], flush=True)

    cands = []
    def walk(v):
        if isinstance(v, str):
            if v.endswith('.glb') or '.glb?' in v:
                cands.append(v)
        elif isinstance(v, (list, tuple)):
            for x in v:
                walk(x)
        elif isinstance(v, dict):
            for x in v.values():
                walk(x)
    walk(res)
    if not cands:
        print('NO_GLB_IN_RESULT')
        sys.exit(2)
    src = cands[0]
    os.makedirs(os.path.dirname(out) or '.', exist_ok=True)
    if os.path.exists(src):
        shutil.copy(src, out)
    else:
        import urllib.request
        urllib.request.urlretrieve(src, out)
    print('SAVED', out, os.path.getsize(out), flush=True)

if __name__ == '__main__':
    main()

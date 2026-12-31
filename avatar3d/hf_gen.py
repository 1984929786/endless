import json, sys, os, shutil, tempfile

def find_glbs(res):
    cands = []
    def walk(v):
        if isinstance(v, str):
            if v.endswith('.glb') or '.glb?' in v or v.endswith('.glb?download=true'):
                cands.append(v)
        elif isinstance(v, (list, tuple)):
            for x in v:
                walk(x)
        elif isinstance(v, dict):
            for x in v.values():
                walk(x)
    walk(res)
    return cands


def main():
    from gradio_client import Client, handle_file
    spec_path = sys.argv[1]
    out = sys.argv[2]
    with open(spec_path, 'r') as f:
        spec = json.load(f)

    steps = spec.get('steps') or [{'space': spec['space'], 'api': spec['api'], 'args': spec.get('args', {})}]

    def conv(v, prev):
        if isinstance(v, str) and v == 'PREV':
            return handle_file(prev)
        if isinstance(v, str) and v.startswith('PREV:'):
            return handle_file(prev)
        if isinstance(v, str) and v.startswith('FILE:'):
            p = v[5:]
            print('input file', p, os.path.getsize(p) if os.path.exists(p) else 'MISSING', flush=True)
            return handle_file(p)
        if isinstance(v, list):
            return [conv(x, prev) for x in v]
        if isinstance(v, dict):
            return {k: conv(x, prev) for k, x in v.items()}
        return v

    prev = None
    last_glb = None
    for i, step in enumerate(steps):
        client = Client(step['space'])
        print('connected', step['space'], flush=True)
        if 'args_list' in step:
            al = conv(step['args_list'], prev)
            res = client.predict(*al, api_name=step['api'])
        else:
            args = conv(step.get('args', {}), prev)
            res = client.predict(api_name=step['api'], **args)
        print('STEP', i, step['api'], 'RESULT', repr(res)[:1500], flush=True)
        cands = find_glbs(res)
        if not cands:
            print('NO_GLB_IN_STEP', i, flush=True)
            if i == len(steps) - 1:
                sys.exit(2)
            continue
        src = cands[0]
        tmp = os.path.join(tempfile.gettempdir(), f'_step{i}.glb')
        if os.path.exists(src):
            shutil.copy(src, tmp)
        else:
            import urllib.request
            urllib.request.urlretrieve(src, tmp)
        prev = tmp
        last_glb = tmp
        print('STEP', i, 'saved', tmp, os.path.getsize(tmp), flush=True)

    if not last_glb:
        print('NO_GLLB_FINAL')
        sys.exit(2)
    os.makedirs(os.path.dirname(out) or '.', exist_ok=True)
    shutil.copy(last_glb, out)
    print('SAVED', out, os.path.getsize(out), flush=True)


if __name__ == '__main__':
    main()

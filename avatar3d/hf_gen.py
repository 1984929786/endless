import json, sys, os, shutil, tempfile, io

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass


def find_files(res):
    glbs = []
    imgs = []

    def walk(v):
        if isinstance(v, str):
            low = v.lower()
            if low.endswith('.glb') or '.glb?' in low:
                glbs.append(v)
            elif low.endswith(('.png', '.jpg', '.jpeg', '.webp')):
                imgs.append(v)
        elif isinstance(v, (list, tuple)):
            for x in v:
                walk(x)
        elif isinstance(v, dict):
            for x in v.values():
                walk(x)

    walk(res)
    return glbs + imgs


def find_first_str(res):
    if isinstance(res, str):
        return res
    if isinstance(res, (list, tuple)):
        for x in res:
            s = find_first_str(x)
            if s:
                return s
    if isinstance(res, dict):
        for x in res.values():
            s = find_first_str(x)
            if s:
                return s
    return ''


def main():
    from gradio_client import Client, handle_file
    spec_path = sys.argv[1]
    out = sys.argv[2]
    with open(spec_path, 'r', encoding='utf-8') as f:
        spec = json.load(f)

    steps = spec.get('steps') or [spec]
    state = {'prev': None, 'prev_text': ''}

    def conv(v):
        if isinstance(v, str) and v == 'PREV':
            return handle_file(state['prev'])
        if isinstance(v, str) and v == 'PREVSTR':
            print('PREVSTR', repr(state['prev_text'])[:200], flush=True)
            return state['prev_text']
        if isinstance(v, str) and v.startswith('FILE:'):
            p = v[5:]
            print('input file', p, os.path.getsize(p) if os.path.exists(p) else 'MISSING', flush=True)
            return handle_file(p)
        if isinstance(v, list):
            return [conv(x) for x in v]
        if isinstance(v, dict):
            return {k: conv(x) for k, x in v.items()}
        return v

    last_file = None
    for i, step in enumerate(steps):
        client = Client(step['space'])
        print('connected', step['space'], flush=True)
        if 'args_list' in step:
            res = client.predict(*conv(step['args_list']), api_name=step['api'])
        else:
            res = client.predict(api_name=step['api'], **conv(step.get('args', {})))
        print('STEP', i, step['api'], 'RESULT', repr(res)[:1500], flush=True)
        state['prev_text'] = find_first_str(res)
        cands = find_files(res)
        if not cands:
            print('NO_FILE_IN_STEP', i, flush=True)
            if i == len(steps) - 1:
                sys.exit(2)
            continue
        src = cands[0]
        ext = os.path.splitext(src.split('?')[0])[1] or '.bin'
        tmp = os.path.join(tempfile.gettempdir(), f'_step{i}{ext}')
        if os.path.exists(src):
            shutil.copy(src, tmp)
        else:
            import urllib.request
            urllib.request.urlretrieve(src, tmp)
        state['prev'] = tmp
        last_file = tmp
        print('STEP', i, 'saved', tmp, os.path.getsize(tmp), flush=True)

    if not last_file:
        print('NO_FILE_FINAL')
        sys.exit(2)
    os.makedirs(os.path.dirname(out) or '.', exist_ok=True)
    shutil.copy(last_file, out)
    print('SAVED', out, os.path.getsize(out), flush=True)


if __name__ == '__main__':
    main()

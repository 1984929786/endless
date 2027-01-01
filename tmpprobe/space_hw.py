import json, urllib.request

ids = [
    "microsoft/TRELLIS.2", "microsoft/TRELLIS", "trellis-community/TRELLIS",
    "opsiclear-admin/Trellis.2.multiview", "hugging-apps/trellis-2-turbo",
    "Upsampler/trellis-2", "prithivMLmods/TRELLIS.2-Text-to-3D", "cpuai/TRELLIS-2",
    "jackmowden/TRELLIS.2", "theseanlavery/TRELLIS-3D", "cavargas10/TRELLIS-Multiple3D",
    "innoai/TRELLIS", "hysts-mcp/TRELLIS", "jainarham/trellis-3d-api",
    "sthamann83/TRELLIS", "gensym/TRELLIS", "Louischong/Trellis-OA",
    "tencent/Hunyuan3D-2", "tencent/Hunyuan3D-2mini", "tencent/Hunyuan3D-2mv",
    "stabilityai/TripoSR", "PRITHIV-SARKAR/TripoSR",
]
for i in ids:
    try:
        r = urllib.request.urlopen("https://huggingface.co/api/spaces/" + i, timeout=20)
        j = json.load(r)
        rt = j.get("runtime") or {}
        print(i, "|", rt.get("stage"), "|", rt.get("hardware", {}), "|", j.get("likes"))
    except Exception as e:
        print(i, "| ERR", str(e)[:60])

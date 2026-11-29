const fs=require('fs');
function rw(f,fn){const p=__dirname+'/'+f;const s=fs.readFileSync(p,'utf8');const t=fn(s);if(t===s){console.log('NOCHANGE '+f);return;}fs.writeFileSync(p,t);console.log('fixed '+f);}

// BrainStore: 实例方法 presetById
rw('BrainStore.kt',s=>s.replace(
'        /** 给 UI 的预设模板（baseUrl 可改） */\n        fun presetById(id: String): JSONObject? {\n            val arr = presets()\n            for (i in 0 until arr.length()) {\n                val o = arr.optJSONObject(i) ?: continue\n                if (o.optString("id") == id) return o\n            }\n            return null\n        }\n\n',
'        /** 给 UI 的预设模板（baseUrl 可改） */\n'));

rw('BrainStore.kt',s=>s.replace('    fun listProviders(): JSONArray =',
'    /** 按 id 取预设模板（与实例方法分开，避免 companion 作用域混淆） */\n    fun presetById(id: String): JSONObject? {\n        val arr = presets()\n        for (i in 0 until arr.length()) {\n            val o = arr.optJSONObject(i) ?: continue\n            if (o.optString("id") == id) return o\n        }\n        return null\n    }\n\n    fun listProviders(): JSONArray ='));

// OrbWallpaper
rw('OrbWallpaper.kt',s=>s.replace(/\bit\.isValid\b/g,'it.surface.isValid').replace(/\bholder\.isValid\b/g,'holder.surface.isValid'));

// NativeBridge
rw('NativeBridge.kt',s=>{
 s=s.replace('val p = store.presetById(pid)','val p = BrainStore.presetById(pid)');
 s=s.replace('.put("provider", p))','.put("provider", p as JSONObject))');
 s=s.replace('return ok(JSONObject().put("id", hid).put("sessionId", sessionId).put("strategy", strategy))',
             'return ok(JSONObject().put("id", hid).put("sessionId", sessionId).put("model", model).put("strategy", strategy))');
 s=s.replace('    fun read(f: File, n: Int): String = try {\n        if (!f.exists()) return "(无)"',
             '    fun read(f: File, n: Int): String {\n        if (!f.exists()) return "(无)"\n        try {');
 return s;
});

// MainActivity
rw('MainActivity.kt',s=>s.replace('w.addJavascriptInterface(NativeBridge.JsBridge(bridge()), "Native")','w.addJavascriptInterface(bridge(), "Native")'));

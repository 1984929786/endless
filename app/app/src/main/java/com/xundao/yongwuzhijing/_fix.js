const fs=require('fs');
function rw(f,fn){const p=__dirname+'/'+f;const s=fs.readFileSync(p,'utf8');const t=fn(s);if(t===s)console.log('NOCHANGE '+f);else{fs.writeFileSync(p,t);console.log('fixed '+f);}}
// 1) GatewayLauncher
rw('GatewayLauncher.kt',s=>{
 // apiKeyLegacy 坏块 -> apiKey
 s=s.replace(/            fun apiKeyLegacy\(\): String = try \{\n            val prefs = get\(android\.content\.Context\)\/\/ 占位，真实读取见下方\n            ""\n        \} catch \(t: Throwable\) \{ "" \}\n/,
  '        /** 当前生效提供商在 openclaw.json 里的 key（写进该 key 的插件配置或 provider.apiKey） */\n        fun apiKey(): String {\n            val id = BrainStore.get(ctx).activeId()\n            val prov = readCfg()?.optJSONObject("models")?.optJSONObject("providers")?.optJSONObject(id)\n            return prov?.optString("apiKey", "") ?: ""\n        }\n');
 // $1/$2 -> ${1}/${2}
 s=s.replace('"node=\\"$1\\"; oc=\\"$2\\"; shift 2; exec \\"$0\\" \\"$node\\" \\"$node\\" \\"$@" 2>&1"','');
 s=s.replace('"node=\\"$1\\"; oc=\\"$2\\"; shift 2; exec \\"$0\\" \\"$node\\" \\"$oc\\" \\"$@" 2>&1"',
             '"node=\\"${1}\\"; oc=\\"${2}\\"; shift 2; exec \\"$0\\" \\"$node\\" \\"$oc\\" \\"$@\\" 2>&1"');
 // pid()
 s=s.replace('        if (Build.VERSION.SDK_INT >= 29) p.pid() else {','        if (Build.VERSION.SDK_INT >= 33) p.pid() else {');
 // Regex("\s+")
 s=s.replace('replace(Regex("\\s+"), " ")','replace(Regex("\\\\s+"), " ")');
 return s;
});

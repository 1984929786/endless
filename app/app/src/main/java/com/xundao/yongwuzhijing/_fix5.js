const fs=require('fs');
const p=__dirname+'/NativeBridge.kt';let s=fs.readFileSync(p,'utf8');
s=s.replace('        val strategy: String\n        when (mode) {','        val strategy: String\n        var model = a.optString("model")\n        when (mode) {');
s=s.replace('                val model = a.optString("model")\n                val ref = Knowledge.contextFor','                model = a.optString("model")\n                val ref = Knowledge.contextFor');
s=s.replace('val port = gw.port(); val tok = gw.token(); val model = a.optString("model")','val port = gw.port(); val tok = gw.token(); model = a.optString("model")');
fs.writeFileSync(p,s);console.log('ok');

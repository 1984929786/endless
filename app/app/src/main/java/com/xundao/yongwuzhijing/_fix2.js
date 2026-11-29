const fs=require('fs');
function rw(f,fn){const p=__dirname+'/'+f;const s=fs.readFileSync(p,'utf8');const t=fn(s);if(t===s)console.log('NOCHANGE '+f);else{fs.writeFileSync(p,t);console.log('fixed '+f);}}
rw('GatewayLauncher.kt',s=>s.replace('"node=\\"$1\\"; oc=\\"$2\\";','"node=\\"${1}\\"; oc=\\"${2}\\";'));

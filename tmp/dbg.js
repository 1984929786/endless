const {execFileSync}=require('child_process');
try{
 const o=execFileSync(process.execPath||'node',['tools/ununderscore.js','tmp/ut-ununderscore/ok-umd'],{encoding:'utf8'});
 console.log('OK exit0'); console.log(o);
}catch(e){ console.log('ERR status='+e.status); console.log('STDOUT:\n'+(e.stdout||'')); console.log('STDERR:\n'+(e.stderr||'').slice(-1500)); }

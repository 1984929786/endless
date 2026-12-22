const fs=require('fs'), acorn=require('/data/data/com.xundao.openclaw/files/runtime/openclaw/node_modules/acorn');
for (const f of process.argv.slice(2)) {
  const s=fs.readFileSync(f,'utf8'); let re=/<script(?![^>]*type="module")(?![^>]*importmap)[^>]*>([\s\S]*?)<\/script>/g,m,i=0;
  while((m=re.exec(s))){ i++; try{ acorn.parse(m[1],{ecmaVersion:'latest'}); console.log('OK',f,'script#'+i);}catch(e){ console.log('FAIL',f,e.message); process.exitCode=1; } }
  let re2=/<script type="module">([\s\S]*?)<\/script>/g;
  while((m=re2.exec(s))){ i++; try{ acorn.parse(m[1],{ecmaVersion:'latest',sourceType:'module'}); console.log('OK',f,'module#'+i);}catch(e){ console.log('FAIL',f,e.message); process.exitCode=1; } }
}

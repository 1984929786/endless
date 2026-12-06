const fs=require('fs');
const p='.github/workflows/publish_chunks.yml';
let s=fs.readFileSync(p,'utf8');
const old=`          cat > info.json <<EOF2
          {"size":$SZ,"parts":$N,"sha256":"$SHA","source_run":"\${{ steps.r.outputs.id }}"}
          EOF2
          cat info.json`;
const neu=`          printf '{"size":%s,"parts":%s,"sha256":"%s","source_run":"%s"}\\n' "$SZ" "$N" "$SHA" "\${{ steps.r.outputs.id }}" > info.json
          cat info.json`;
if(!s.includes(old))throw new Error('没找到 heredoc 段');
s=s.replace(old,neu);
fs.writeFileSync(p,s);
console.log('heredoc 改成 printf（heredoc 在 YAML 里缩进会破坏内容）');

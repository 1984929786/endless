// 头发质感修正：把过亮的油光压缩成柔和黑发（保持发丝），重新打包贴图
const fs=require('fs');
const sharp=require('sharp');

(async()=>{
 const inp=process.argv[2], outp=process.argv[3];
 const b=fs.readFileSync(inp);
 const jl=b.readUInt32LE(12);const j=JSON.parse(b.slice(20,20+jl).toString('utf8'));
 const binOff=20+jl+8;const bin=b.slice(binOff);
 const pad4=n=>(4-(n%4))%4;
 // 找 baseColor 对应的 image
 const mat=j.materials[0];
 const texIdx=mat.pbrMetallicRoughness.baseColorTexture.index;
 const srcIdx=j.textures[texIdx].source;
 const imgIdx=j.images.findIndex(im=>im===j.images[srcIdx]);
 const bvIdx=j.images[srcIdx].bufferView;
 const bv=j.bufferViews[bvIdx];
 const img=bin.slice(bv.byteOffset||0,(bv.byteOffset||0)+bv.byteLength);
 const meta=await sharp(img).metadata();
 console.log('texture',meta.width,'x',meta.height,'bytes',img.length);
 const {data,info}=await sharp(img).raw().toBuffer({resolveWithObject:true});
 const W=info.width,Hh=info.height,ch=info.channels;
 let count=0;
 for(let i=0;i<W*Hh;i++){
   const o=i*ch;
   const r=data[o],g=data[o+1],bl=data[o+2];
   const lum=0.299*r+0.587*g+0.114*bl;
   if(lum<74){ // 深色区域（头发/眉毛等）
     const nl=5+0.45*lum;
     const f=lum>1?nl/lum:0;
     data[o]=Math.min(255,Math.round(r*f));
     data[o+1]=Math.min(255,Math.round(g*f));
     data[o+2]=Math.min(255,Math.round(bl*f));
     count++;
   }
 }
 console.log('hair-ish pixels',count,'(',(count/(W*Hh)*100).toFixed(1),'%)');
 const outImg=await sharp(Buffer.from(data),{raw:{width:W,height:Hh,channels:ch}})
   .jpeg({quality:93, chromaSubsampling:'4:4:4'}).toBuffer();
 console.log('new img bytes',outImg.length);
 // 重排 bufferViews（替换 image）
 const parts=[];let off=0;
 for(let i=0;i<j.bufferViews.length;i++){
   if(i===bvIdx)continue;
   const v=j.bufferViews[i];
   const chunk=bin.slice(v.byteOffset||0,(v.byteOffset||0)+v.byteLength);
   let p=pad4(off);if(p){parts.push(Buffer.alloc(p));off+=p;}
   v.byteOffset=off;parts.push(chunk);off+=chunk.length;
 }
 let p=pad4(off);if(p){parts.push(Buffer.alloc(p));off+=p;}
 const newImgOff=off;parts.push(outImg);off+=outImg.length;
 const newBin=Buffer.concat(parts);
 j.bufferViews[bvIdx]={buffer:0,byteOffset:newImgOff,byteLength:outImg.length};
 j.buffers[0].byteLength=newBin.length;
 let js=Buffer.from(JSON.stringify(j),'utf8');if(js.length%4)js=Buffer.concat([js,Buffer.alloc(pad4(js.length),0x20)]);
 const header=Buffer.alloc(20);header.write('glTF',0,'ascii');header.writeUInt32LE(2,4);header.writeUInt32LE(20+js.length+8+newBin.length,8);header.writeUInt32LE(js.length,12);header.write('JSON',16,'ascii');
 const bh=Buffer.alloc(8);bh.writeUInt32LE(newBin.length,0);bh.write('BIN\0',4,'ascii');
 fs.writeFileSync(outp,Buffer.concat([header,js,bh,newBin]));
 console.log('wrote',outp,fs.statSync(outp).size);
})();

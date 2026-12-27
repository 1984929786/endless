// 把模型2贴图里的深色头发像素染成和模型1一致的棕色（保留发丝明暗），用于前额 scalp 填缝
const fs=require('fs');
const sharp=require('sharp');

(async()=>{
 const inp=process.argv[2], outp=process.argv[3];
 const b=fs.readFileSync(inp);
 const jl=b.readUInt32LE(12);const j=JSON.parse(b.slice(20,20+jl).toString('utf8'));
 const binOff=20+jl+8;const bin=b.slice(binOff);
 const pad4=n=>(4-(n%4))%4;
 const mat=j.materials[0];
 const tIdx=mat.pbrMetallicRoughness.baseColorTexture.index;
 const sIdx=j.textures[tIdx].source;
 const bvIdx=j.images[sIdx].bufferView;
 const bv=j.bufferViews[bvIdx];
 const img=bin.slice(bv.byteOffset||0,(bv.byteOffset||0)+bv.byteLength);
 const {data,info}=await sharp(img).raw().toBuffer({resolveWithObject:true});
 const W=info.width,H=info.height,ch=info.channels;
 let count=0;
 for(let i=0;i<W*H;i++){
   const o=i*ch;
   const r=data[o],g=data[o+1],bl=data[o+2];
   const lum=0.299*r+0.587*g+0.114*bl;
   if(lum<74 && lum>10){ // 深色（头发），排除近纯黑（眼睛）
     data[o]=Math.min(255,Math.round(30+1.8*r));
     data[o+1]=Math.min(255,Math.round(20+1.4*g));
     data[o+2]=Math.min(255,Math.round(14+1.1*bl));
     count++;
   }
 }
 console.log('tinted px',count);
 const outImg=await sharp(Buffer.from(data),{raw:{width:W,height:H,channels:ch}}).jpeg({quality:93,chromaSubsampling:'4:4:4'}).toBuffer();
 console.log('new img',outImg.length);
 const parts=[];let off=0;
 j.bufferViews.forEach((v,i)=>{
   if(i===bvIdx)return;
   const chunk=bin.slice(v.byteOffset||0,(v.byteOffset||0)+v.byteLength);
   const p=pad4(off);if(p){parts.push(Buffer.alloc(p));off+=p;}
   v.byteOffset=off;parts.push(chunk);off+=chunk.length;
 });
 let p=pad4(off);if(p){parts.push(Buffer.alloc(p));off+=p;}
 const newOff=off;parts.push(outImg);off+=outImg.length;
 const newBin=Buffer.concat(parts);
 j.bufferViews[bvIdx]={buffer:0,byteOffset:newOff,byteLength:outImg.length};
 j.buffers[0].byteLength=newBin.length;
 let js=Buffer.from(JSON.stringify(j),'utf8');if(js.length%4)js=Buffer.concat([js,Buffer.alloc(pad4(js.length),0x20)]);
 const header=Buffer.alloc(20);header.write('glTF',0,'ascii');header.writeUInt32LE(2,4);header.writeUInt32LE(20+js.length+8+newBin.length,8);header.writeUInt32LE(js.length,12);header.write('JSON',16,'ascii');
 const bh=Buffer.alloc(8);bh.writeUInt32LE(newBin.length,0);bh.write('BIN\0',4,'ascii');
 fs.writeFileSync(outp,Buffer.concat([header,js,bh,newBin]));
 console.log('wrote',outp,fs.statSync(outp).size);
})();

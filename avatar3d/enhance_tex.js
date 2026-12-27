// 用户模型贴图增强：锐化 + 轻微提饱和 + 4:4:4 JPEG，重打包 GLB
const fs=require('fs');
const sharp=require('sharp');

(async()=>{
 const inp=process.argv[2], outp=process.argv[3];
 const b=fs.readFileSync(inp);
 const jl=b.readUInt32LE(12);const j=JSON.parse(b.slice(20,20+jl).toString('utf8'));
 const binOff=20+jl+8;const binLen=b.readUInt32LE(20+jl);
 const bin=b.slice(binOff,binOff+binLen);
 const pad4=n=>(4-(n%4))%4;
 const imgBVidx=j.images[0].bufferView;
 const bv=j.bufferViews[imgBVidx];
 const img=bin.slice(bv.byteOffset||0,(bv.byteOffset||0)+bv.byteLength);
 console.log('orig img',img.length);
 const meta=await sharp(img).metadata();
 console.log('size',meta.width,'x',meta.height);
 const outImg=await sharp(img)
   .sharpen({sigma:1.3, m1:0.65, m2:0.35})
   .modulate({saturation:1.08})
   .jpeg({quality:92, chromaSubsampling:'4:4:4'})
   .toBuffer();
 console.log('new img',outImg.length);
 // 重排 bufferViews
 const parts=[];let off=0;
 for(let i=0;i<j.bufferViews.length;i++){
   if(i===imgBVidx)continue;
   const v=j.bufferViews[i];const len=v.byteLength;
   const chunk=bin.slice(v.byteOffset||0,(v.byteOffset||0)+len);
   let pad=pad4(off);if(pad){parts.push(Buffer.alloc(pad));off+=pad;}
   v.byteOffset=off;parts.push(chunk);off+=len;
 }
 let pad=pad4(off);if(pad){parts.push(Buffer.alloc(pad));off+=pad;}
 const newImgOff=off;parts.push(outImg);off+=outImg.length;
 const newBin=Buffer.concat(parts);
 j.bufferViews[imgBVidx]={buffer:0,byteOffset:newImgOff,byteLength:outImg.length};
 j.buffers[0].byteLength=newBin.length;
 let js=Buffer.from(JSON.stringify(j),'utf8');if(js.length%4)js=Buffer.concat([js,Buffer.alloc(pad4(js.length),0x20)]);
 const header=Buffer.alloc(20);header.write('glTF',0,'ascii');header.writeUInt32LE(2,4);header.writeUInt32LE(20+js.length+8+newBin.length,8);header.writeUInt32LE(js.length,12);header.write('JSON',16,'ascii');
 const bh=Buffer.alloc(8);bh.writeUInt32LE(newBin.length,0);bh.write('BIN\0',4,'ascii');
 fs.writeFileSync(outp,Buffer.concat([header,js,bh,newBin]));
 console.log('wrote',outp,fs.statSync(outp).size);
})();

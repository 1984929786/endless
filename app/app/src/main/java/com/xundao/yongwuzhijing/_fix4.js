const fs=require('fs');
const p=__dirname+'/NativeBridge.kt';let s=fs.readFileSync(p,'utf8');
s=s.replace('    } catch (t: Throwable) { "(读取失败: " + t.message + ")" }\n}','    } catch (t: Throwable) { "(读取失败: " + t.message + ")" }\n    }\n}');
fs.writeFileSync(p,s);
console.log('tail fixed');

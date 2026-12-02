const fs = require('fs');
const f = 'endless/app/app/src/main/java/com/xundao/yongwuzhijing/NativeBridge.kt';
let s = fs.readFileSync(f, 'utf8');

const old = [
'    fun bootstrap(): String {',
'        if (bridge.modelReady) return "ready"'
].join('\n');

const nu = [
'    fun bootstrap(): String {',
'        if (bridge.modelReady) {',
'            // 模型已就绪时也要确保 HTTP 服务在跑（onDone 只执行一次，',
'            // 后续 App 重启进了这条分支就不会再触发 startServer）。startServer 内部幂等。',
'            try { bridge.startServer() } catch (_: Throwable) {}',
'            return "ready"',
'        }'
].join('\n');

if (!s.includes(old)) { console.log('未命中 bootstrap'); process.exit(1); }
s = s.replace(old, nu);
fs.writeFileSync(f, s);
console.log('bootstrap 已加 startServer');

const fs = require('fs');
const f = 'endless/app/app/src/main/java/com/xundao/yongwuzhijing/NativeBridge.kt';
let s = fs.readFileSync(f, 'utf8');

const old = [
'                    onDone = { ok, msg ->',
'                        loading.set(false)',
'                        if (ok) {',
'                            lastProgress = "就绪"',
'                            lastLoadError = null',
'                            CrashCatcher.stage("模型加载成功")',
'                            // 模型就绪后把工具引擎也点名（共用同一份 native g_model/g_context）',
'                            val toolsOk = LlamaToolEngine.ensureLoaded(context)',
'                            CrashCatcher.stage("工具引擎: " + if (toolsOk) "ok" else LlamaToolEngine.error)'
].join('\n');

const nu = [
'                    onDone = { ok, msg ->',
'                        loading.set(false)',
'                        if (ok) {',
'                            lastProgress = "就绪"',
'                            lastLoadError = null',
'                            CrashCatcher.stage("模型加载成功")',
'                            // 【2026-11-25 根因】网关配置里的 provider 指向 http://127.0.0.1:18790/v1，',
'                            // 但 ModelBridge.startServer() 全项目没有任何调用点 —— 18790 从来没有监听。',
'                            // 于是网关每次转发请求都 ECONNREFUSED → 回 500 internal error。',
'                            // 聊天之所以能通，是因为它走的是直连 JNI（native.chat），不经过 HTTP。',
'                            // 模型加载成功就把 HTTP 服务拉起来，网关才真正「接上模型」。',
'                            try {',
'                                bridge.startServer()',
'                                CrashCatcher.stage("本地模型 HTTP 服务已启动 127.0.0.1:18790")',
'                            } catch (t: Throwable) {',
'                                CrashCatcher.stage("startServer 失败: " + t.message)',
'                            }',
'                            // 模型就绪后把工具引擎也点名（共用同一份 native g_model/g_context）',
'                            val toolsOk = LlamaToolEngine.ensureLoaded(context)',
'                            CrashCatcher.stage("工具引擎: " + if (toolsOk) "ok" else LlamaToolEngine.error)'
].join('\n');

if (!s.includes(old)) { console.log('未命中 onDone'); process.exit(1); }
s = s.replace(old, nu);
fs.writeFileSync(f, s);
console.log('已接上 startServer');

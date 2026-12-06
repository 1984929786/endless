const fs = require('fs');
const f = 'app/app/src/main/java/com/xundao/yongwuzhijing/GatewayLauncher.kt';
let s = fs.readFileSync(f, 'utf8');

const old = [
'    /** 网关是否在跑（进程活着 + 端口能连） */',
'    fun isRunning(): Boolean {',
'        val p = proc ?: return false',
'        if (!p.isAlive) return false',
'        return probePort()',
'    }'
].join('\n');

const nu = [
'    /**',
'     * 网关是否在跑。',
'     *',
'     * 【2026-11-25 根因】旧实现 `val p = proc ?: return false` 有两个致命问题：',
'     *',
'     * 1. Activity 重建（切后台回来 / 旋屏 / 系统回收）时，proc 字段还在（companion 静态），',
'     *    但如果是 App 进程被重建，proc 是 null → 返回 false → MainActivity.onCreate 又调',
'     *    start() → 又 spawn 一个网关 → 端口被占 → 新的失败退出、旧的活着。',
'     *    日志实证：00:48:16.563 Gateway failed to start: another gateway instance is',
'     *    already listening on ws://127.0.0.1:18800',
'     *',
'     * 2. 反过来，proc 活着但网关内部已崩（进程没退、HTTP 全 500）时，probePort() 仍可能',
'     *    因为健康检查返回 200 而判「在跑」。',
'     *',
'     * 现在：端口能应答就是「在跑」，不管 proc 对象在不在。proc 只用来做日志显示。',
'     * 进程真的死了 → 端口自然断 → 自然返 false，逻辑依然自洽。',
'     */',
'    fun isRunning(): Boolean {',
'        val p = proc',
'        if (p != null && p.isAlive && probePort()) return true',
'        // proc 为 null 或进程已退，但端口还有人应答 → 说明网关在跑（只是我们丢了句柄），',
'        // 绝不能当「没跑」去再 spawn 一个，那必然撞端口。',
'        return probePort()',
'    }'
].join('\n');

if (!s.includes(old)) { console.log('未命中 isRunning'); process.exit(1); }
s = s.replace(old, nu);
fs.writeFileSync(f, s);
console.log('isRunning 已重写');

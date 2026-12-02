const fs = require('fs');
const f = 'app/app/src/main/java/com/xundao/yongwuzhijing/GatewayLauncher.kt';
let s = fs.readFileSync(f, 'utf8');

// 1) pidOf: Process.pid() 在 Kotlin 里 Unresolved（API 26 默认方法，Kotlin 映射看不到）
const old1 = [
'    private fun pidOf(p: Process): String = try {',
'        // 【2026-11-25】原来用反射读 Process.pid，Android 14+ 限制反射，',
'        // 一直抛异常返回 ? —— 界面于是永远显示 pid=?，我把它当成「旧代码」的判据，',
'        // 白白怀疑了道友两次。Process.pid() 从 API 26 就是公开 API，直接调。',
'        p.pid().toString()',
'    } catch (_: Throwable) { "?" }'
].join('\n');

const nu1 = [
'    /**',
'     * 取子进程 pid。',
'     *',
'     * 【2026-11-25 踩坑】p.pid() 编译不过：Process.pid() 是 API 26 加的**默认方法**，',
'     * Kotlin 对 java.lang.Process 的映射看不到它 → Unresolved reference: pid。',
'     * 走 ProcessHandle（同样 API 26，但走 android.jar 的 type-use 映射能解析）。',
'     * 仍失败就反射兜底，最后返回 "?"。',
'     */',
'    private fun pidOf(p: Process): String {',
'        try {',
'            val h = p.toHandle()',
'            return h.pid().toString()',
'        } catch (_: Throwable) {}',
'        try {',
'            val f = Process::class.java.getDeclaredField("pid")',
'            f.isAccessible = true',
'            return f.get(p).toString()',
'        } catch (_: Throwable) {}',
'        return "?"',
'    }'
].join('\n');

if (!s.includes(old1)) { console.log('未命中 pidOf'); process.exit(1); }
s = s.replace(old1, nu1);

// 2) killByPort 里的 p.pid()
const old2 = '                if (p != null) { killed.add(p.pid().toString() + "(proc)"); p.destroyForcibly() }';
const nu2 = '                if (p != null) { killed.add(pidOf(p) + "(proc)"); p.destroyForcibly() }';
if (!s.includes(old2)) { console.log('未命中 killByPort pid'); process.exit(1); }
s = s.replace(old2, nu2);

fs.writeFileSync(f, s);
console.log('已修 pid 引用');

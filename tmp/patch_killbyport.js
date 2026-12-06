const fs = require('fs');
const f = 'app/app/src/main/java/com/xundao/yongwuzhijing/GatewayLauncher.kt';
let s = fs.readFileSync(f, 'utf8');
const i = s.indexOf('private fun killByPort');
const j = s.indexOf('    /**\n     * 重写配置', i);
if (i < 0 || j < 0) { console.log('定位失败'); process.exit(1); }

const D = '$';  // 拼 Kotlin 的 $ 用
const lines = [
'private fun killByPort() {',
'        val killed = mutableListOf<String>()',
'        try {',
'            // ---- 第一路（最可靠）：本实例 spawn 过的进程对象，直接强杀 ----',
'            // App 重启后 proc 为 null，这一路失效，所以要下面两路兜底。',
'            try {',
'                val p = proc',
'                if (p != null) { killed.add(p.pid().toString() + "(proc)"); p.destroyForcibly() }',
'            } catch (t: Throwable) {}',
'            proc = null',
'',
'            // ---- 第二路：扫 /proc 找同 uid 的 node/openclaw 进程 ----',
'            // Android 上 /proc/<pid>/fd 对同 uid 也可能读不到，所以先按 cmdline 判断，不看 fd。',
'            // uid 相同 + 命令行含 openclaw/libnode → 就是我们的孤儿网关。',
'            val myUid = android.os.Process.myUid()',
'            val myPid = android.os.Process.myPid()',
'            val pids = java.io.File("/proc").list() ?: emptyArray()',
'            for (d in pids) {',
'                val pid = d.toIntOrNull() ?: continue',
'                if (pid == myPid) continue',
'                val uid = try {',
'                    java.io.File("/proc/" + d + "/status").useLines { l ->',
'                        l.firstOrNull { it.startsWith("Uid:") }',
'                            ?.removePrefix("Uid:")?.trim()?.split(Regex("\\\\s+"))?.firstOrNull()?.toIntOrNull()',
'                    }',
'                } catch (t: Throwable) { null }',
'                if (uid != myUid) continue',
'                val cmd = try {',
'                    java.io.File("/proc/" + d + "/cmdline").readText().replace(\'\\u0000\', \' \')',
'                } catch (t: Throwable) { "" }',
'                if (!cmd.contains("openclaw") && !cmd.contains("libnode")) continue',
'                android.os.Process.sendSignal(pid, 9)',
'                killed.add(pid.toString() + "(cmdline)")',
'            }',
'',
'            Boot.trace(ctx, "killByPort: 已杀 " + killed)',
'        } catch (t: Throwable) {',
'            Boot.trace(ctx, "killByPort 失败: " + t.javaClass.simpleName + ": " + t.message)',
'        }',
'    }',
'',
''
].join('\n');

s = s.slice(0, i) + lines + s.slice(j);
fs.writeFileSync(f, s);
console.log('killByPort 已重写，新长度 ' + s.length);

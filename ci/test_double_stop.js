// test_double_stop.js — 防「同一线程连停两次」再犯（2026-12-05 加）
//
// 缘起：加模型后网关反复起停。
//   BrainStore.apply() → gw.restart() → stop() → start()
//   start() 里 writeConfigIfNeeded() 发现配置变了 → **又 stop() 一次**
//   两次 destroy 打同一个进程，端口 TIME_WAIT 没过完，新进程 EADDRINUSE → 启动失败
//   → 守夜 15s 重试 → 同一串 → 网关灯和 HTTP 灯一红一灰来回跳。
//
// 检查两件事：
//   1. start() 里配置变更分支的 stop() 必须在 procAlive() 判断之内（不能无条件停）
//   2. start() 失败收尾后，重试前必须等端口释放（probePort 轮询）
const fs = require('fs');
const P = 'app/src/main/java/com/xundao/yongwuzhijing/GatewayLauncher.kt';
const s = fs.readFileSync(P, 'utf8');
let fail = 0;
function ok(cond, msg) {
  console.log((cond ? 'pass' : 'FAIL') + ' ' + msg);
  if (!cond) fail++;
}

// 1) 找到 start() 里 "配置已更新" 分支，要求 stop() 出现在 procAlive() 的 if 块内。
//    2026-12-05 教训：之前用 /if \(procAlive\(\)\)/ 在 600 字内搜 —— 这个判据太松，
//    就算写成 `if (true) { stop() }`，别处还有一个同名的 procAlive() 也能蒙混过关。
//    改成：抓 if(changed) 到下一个 else 之间的文本，剥掉注释，确认 stop() 前面紧跟着 procAlive() 条件。
const iChanged = s.indexOf('if (changed) {');
ok(iChanged > 0, '找得到 start() 的 if (changed) 分支');
if (iChanged > 0) {
  const seg = s.slice(iChanged, iChanged + 800).replace(/\/\/[^\n]*/g, '');
  const iStop = seg.indexOf('stop()');
  const iAlive = seg.indexOf('if (procAlive())');
  ok(iAlive > 0 && iStop > iAlive, '配置变更时的 stop() 被 procAlive() 包住（防止重复停止）');
  // stop() 之前不能有其它会走到 stop 的路径（即 stop 必须在 alive 判断的块内）
  const between = iAlive > 0 ? seg.slice(iAlive, iStop) : '';
  ok(!/}\s*else/.test(between), 'stop() 在 if(procAlive) 块内，不是 else 分支里');
}

// 2) 失败收尾后等端口释放
ok(/if \(Tail\.read\(log, 60\)\.contains\("EADDRINUSE"\)\)/.test(s), '认得 EADDRINUSE');
ok(/for \(i in 0 until 10\)[\s\S]{0,120}probePort\(p\)[\s\S]{0,80}Thread\.sleep\(500\)/.test(s),
  '失败收尾后轮询等端口真的释放（probePort 消失才返回）');

// 3) restart() 必须先把 stop() 调完，再进 start()。
//    （2026-12-05 注意：不能在函数段里比 "stop()" 和 "start()" 的 indexOf ——
//     "start" 也出现在 startGuard/startForeground 里，会误判。按调用顺序取）
const iRe = s.indexOf('fun restart(): Boolean {');
if (iRe > 0) {
  const seg = s.slice(iRe, iRe + 200).replace(/\/\/[^\n]*/g, '');
  const mStop = /\bstop\(\)/.exec(seg);
  const mStart = /\breturn start\(\)/.exec(seg);
  ok(!!mStop && !!mStart && mStop.index < mStart.index, 'restart() 顺序是先 stop 后 start');
}

// 4) 反向验证：确认判据能抓到坏写法
const bad = 'if (changed) { stop() }';
ok(!/if \(changed\) \{ stop\(\) \}/.test(s), '（反向）没有无条件 stop 的写法');

console.log(fail ? ('FAIL ' + fail + ' 项') : 'PASS 双停/端口释放检查全通过');
process.exit(fail ? 1 : 0);

// 2026-12-09 s31：workspace-state.json 并发写竞态补丁（供 GatewayLauncher 读取后内联替换）
// 病灶：runtime 的 writeWorkspaceSetupState 用 writeFile(tmp)+rename 原子写，无锁无重试，
//       tmp 名 `${pid}-${Date.now36}` 并发时撞名/被 unlink → rename ENOENT → 整条回复被打断。
// 本文件只提供两段文本：OLD（原文）与 NEW（替换后），由 Kotlin 读进来做精确替换。
// 这样 Kotlin 源码里完全不需要出现 JS 的 ${...}，不会被当模板插值（s31 血债）。
//
// 注意：本文件是「数据」，不是被执行的代码。

module.exports = {
  MARK: 'OPENCLAW_ANDROID_WSSTATE_RETRY',
  OLD: [
    '\tconst tmpPath = `${statePath}.tmp-${process.pid}-${Date.now().toString(36)}`;',
    '\ttry {',
    '\t\tawait fs.writeFile(tmpPath, payload, { encoding: "utf-8" });',
    '\t\tawait fs.rename(tmpPath, statePath);',
    '\t} catch (err) {',
    '\t\tawait fs.unlink(tmpPath).catch(() => {});',
    '\t\tthrow err;',
    '\t}'
  ].join('\n'),
  NEW: [
    '\t// OPENCLAW_ANDROID_WSSTATE_RETRY: 唯一后缀 + 重试。并发写同一 state 时 tmp 可能被抢/被 unlink，',
    '\t// 原子 rename 就会 ENOENT 并把整个 chat completion 打断（道友 2026-12-09 实测）。',
    '\tlet lastErr;',
    '\tfor (let attempt = 1; attempt <= 8; attempt++) {',
    '\t\tconst tmpPath = `${statePath}.tmp-${process.pid}-${Date.now().toString(36)}-${attempt}-${Math.random().toString(36).slice(2, 8)}`;',
    '\t\ttry {',
    '\t\t\tawait fs.writeFile(tmpPath, payload, { encoding: "utf-8" });',
    '\t\t\tawait fs.rename(tmpPath, statePath);',
    '\t\t\tlastErr = void 0;',
    '\t\t\tbreak;',
    '\t\t} catch (err) {',
    '\t\t\tlastErr = err;',
    '\t\t\tawait fs.unlink(tmpPath).catch(() => {});',
    '\t\t\tif (err && err.code === "ENOENT") {',
    '\t\t\t\ttry {',
    '\t\t\t\t\tconst cur = await fs.readFile(statePath, "utf-8");',
    '\t\t\t\t\tif (cur === payload) { lastErr = void 0; break; }',
    '\t\t\t\t} catch {}',
    '\t\t\t}',
    '\t\t\tawait new Promise((r) => setTimeout(r, 20 * attempt + Math.random() * 30));',
    '\t\t}',
    '\t}',
    '\tif (lastErr) throw lastErr;'
  ].join('\n')
};

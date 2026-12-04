#!/usr/bin/env node
/**
 * patch_sse_keepalive.js 的自检（2026-12-02）
 *
 * 治的是一种特别坏的假绿：
 *   上游改了 gateway-cli 的结构 → 锚点对不上 → 补丁脚本本该报错；
 *   但如果它变成「找不到就跳过」，那 CI 里的 --check 依然会通过，
 *   因为包里本来就没补丁、脚本也不检查「补丁脚本本身还活着」。
 *
 * 所以自检必须验证「脚本还认得未打补丁的文件」：
 *   1. 造一个与上游同构的最小替身
 *   2. 对替身跑 verify → 必须 FAIL（红基线）
 *   3. applyPatch → 必须成功，且打完 verify 通过
 *   4. 再 applyPatch → 必须返回 null（幂等）
 *   5. 锚点被破坏 → 必须抛错（不许静默成功）
 *   6. 核心调用被删 → verify 必须失败（反向断言有效）
 *
 * 第 5 条是关键：它证明「锚点找不到」走向失败，而不是走向跳过。
 */
'use strict';

const fs = require('fs');
const path = require('path');

const lib = require(path.join(__dirname, 'patch_sse_keepalive.js'));

const T = '\t';

/**
 * 跟上游 gateway-cli 里 handleOpenAiHttpRequest 同构的最小骨架。
 * 用数组拼接而不是模板字符串：模板里 \t 到底转不转义太容易出错，
 * 这个坑我在写这个自检时踩了一次（fixture 里混了字面量反斜杠 t 和真制表符，
 * 结果锚点永远对不上，还以为是补丁脚本坏了）。
 */
const FIXTURE_LINES = [
  'function handleOpenAiHttpRequest(req, res, runId) {',
  T + 'const model = "m";',
  T + 'setSseHeaders(res);',
  T + 'let wroteRole = false;',
  T + 'let sawAssistantDelta = false;',
  T + 'let closed = false;',
  T + 'const unsubscribe = onAgentEvent((evt) => {',
  T + T + 'if (evt.runId !== runId) return;',
  T + T + 'if (closed) return;',
  T + T + 'if (evt.stream === "assistant") {',
  T + T + T + 'const content = resolveAssistantStreamDeltaText(evt) ?? "";',
  T + T + T + 'if (!content) return;',
  T + T + T + 'if (!wroteRole) {',
  T + T + T + T + 'wroteRole = true;',
  T + T + T + T + 'writeAssistantRoleChunk(res, {',
  T + T + T + T + T + 'runId,',
  T + T + T + T + T + 'model',
  T + T + T + T + '});',
  T + T + T + '}',
  T + T + T + 'sawAssistantDelta = true;',
  T + T + T + 'writeAssistantContentChunk(res, {',
  T + T + T + T + 'runId,',
  T + T + T + T + 'model,',
  T + T + T + T + 'content,',
  T + T + T + T + 'finishReason: null',
  T + T + T + '});',
  T + T + T + 'return;',
  T + T + '}',
  T + T + 'if (evt.stream === "lifecycle") {',
  T + T + T + 'const phase = evt.data?.phase;',
  T + T + T + 'if (phase === "end") {',
  T + T + T + T + 'closed = true;',
  T + T + T + T + 'unsubscribe();',
  T + T + T + T + 'writeDone(res);',
  T + T + T + T + 'res.end();',
  T + T + T + '}',
  T + T + '}',
  T + '});',
  T + 'req.on("close", () => {',
  T + T + 'closed = true;',
  T + T + 'unsubscribe();',
  T + '});',
  T + '(async () => {',
  T + T + 'try {',
  T + T + T + 'await new Promise((r) => setTimeout(r, 1));',
  T + T + T + 'void resolveAgentResponseText(true);',
  T + T + T + 'writeDone(res, { finishReason: "stop" });',
  T + T + '} finally {',
  T + T + T + 'if (!closed) {',
  T + T + T + T + 'closed = true;',
  T + T + T + T + 'unsubscribe();',
  T + T + T + T + 'writeDone(res);',
  T + T + T + T + 'res.end();',
  T + T + T + '}',
  T + T + '}',
  T + '})();',
  T + 'return true;',
  '}',
];

function makeFixture() {
  return FIXTURE_LINES.join('\n') + '\n';
}

let pass = 0;
let fail = 0;
function chk(name, cond, extra) {
  if (cond) {
    pass++;
    console.log('PASS  ' + name);
  } else {
    fail++;
    console.log('FAIL  ' + name + (extra ? '  <- ' + extra : ''));
  }
}

function main() {
  const fixture = makeFixture();

  // 0) 替身本身必须语法合法 —— 否则后面测的全是垃圾
  let syntaxOk = true;
  try {
    lib.parseCheck(fixture);
  } catch (e) {
    syntaxOk = false;
    chk('替身语法合法', false, e.message);
  }
  if (syntaxOk) chk('替身语法合法', true);

  // 1) 未打补丁 → verify 必须失败
  const v0 = lib.verify(fixture);
  chk('未打补丁时 verify 失败（红基线）', v0.length > 0, '居然通过了');

  // 2) 打补丁必须成功
  let patched = null;
  try {
    patched = lib.applyPatch(fixture);
  } catch (e) {
    chk('applyPatch 能应用', false, e.message);
    return finish();
  }
  chk('applyPatch 能应用', typeof patched === 'string' && patched.length > fixture.length);

  // 3) 打完后 verify 必须通过
  const v1 = lib.verify(patched);
  chk('打完后 verify 通过', v1.length === 0, v1.join(' | '));

  // 4) 幂等
  chk('重复打补丁返回 null（幂等）', lib.applyPatch(patched) === null);

  // 5) 锚点被破坏 → 必须抛错，不许静默跳过
  let threw = false;
  try {
    lib.applyPatch(fixture.replace(T + 'let sawAssistantDelta = false;\n', ''));
  } catch (e) {
    threw = true;
  }
  chk('锚点缺失时抛错，不静默成功', threw);

  // 6) 反向断言有效：把核心调用抹掉，verify 必须失败
  const gutted = patched
    .replace('resolveAgentResponseText(', 'zzz(')
    .replace('resolveAssistantStreamDeltaText(', 'zzz(');
  chk('反向断言有效（抹掉核心调用后 verify 失败）', lib.verify(gutted).length > 0);

  finish();
}

function finish() {
  console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
  if (fail > 0) process.exit(1);
}

main();

#!/usr/bin/env node
/**
 * 网关配置完整性测试（2026-12-02）
 *
 * 缘起：道友问「为什么寻道能做的，它做不到」。
 * 实测对比：我这边 openclaw.json 有 tools.profile=coding + 模型白名单；
 * App 的 writeConfigIfNeeded() 只写了 workspace，其余全走 openclaw 默认值。
 * 结果：App 里的 agent 工具集残缺，遇事只能力气不够地说「我没找到通道」。
 *
 * 这是**配置层**的缺陷，不考代码逻辑，考的是「写进配置文件的东西对不对」。
 * 所以测法：从 Kotlin 源码里抽出 writeConfigIfNeeded 写配置的那几行，
 * 做静态断言。不跑 Kotlin，但能保证「字段不会在以后被误删」。
 */
'use strict';
const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, '..');
const gl = fs.readFileSync(path.join(ROOT, 'app/src/main/java/com/xundao/yongwuzhijing/GatewayLauncher.kt'), 'utf8');
const nb = fs.readFileSync(path.join(ROOT, 'app/src/main/java/com/xundao/yongwuzhijing/NativeBridge.kt'), 'utf8');
const kn = fs.readFileSync(path.join(ROOT, 'app/src/main/java/com/xundao/yongwuzhijing/Knowledge.kt'), 'utf8');

let pass = 0, fail = 0;
function chk(n, c, g) { if (c) { pass++; console.log('PASS  ' + n); } else { fail++; console.log('FAIL  ' + n + (g !== undefined ? '  <- ' + JSON.stringify(g) : '')); } }

// 只截 writeConfigIfNeeded 函数体
const i = gl.indexOf('fun writeConfigIfNeeded()');
const body = i < 0 ? '' : gl.slice(i, gl.indexOf('\n    // ================= 会话', i));
chk('writeConfigIfNeeded 存在', body.length > 100, body.length);

chk('配置写了 tools.profile = coding（工具集完整的前提）', /tools\.put\("profile",\s*"coding"\)/.test(body));
chk('显式补了 group:web（coding 不含搜索工具）', body.indexOf('group:web') > 0);
chk('显式补了 group:automation（coding 不含 cron）', body.indexOf('group:automation') > 0);
// 2026-12-03：补充组必须进 alsoAllow（profile 的追加层），不是 allow（全局收口层）。
// 写错层会报 `tools.profile (coding) allowlist contains unknown entries (...)`，
// 且 web_search 实际并没拿到。见 GatewayLauncher.kt 里的长注释。
chk('补充组写进 tools.sandbox.tools.alsoAllow', /sbTools\.put\("alsoAllow",\s*also\)/.test(body) && /tools\.put\("sandbox"/.test(body));
chk('alsoAllow 是追加不是覆盖（有去重判断）', /if \(!found\) also\.put\(g\)/.test(body));
chk('旧版本写进 allow 的脏值会被清掉', body.indexOf('if (v != "group:web"') > 0);
// web_search provider 必须指到 App 内代理，否则回到 fetch failed
chk('搜索 provider = searxng', /searchCfg\.put\("provider",\s*"searxng"\)/.test(body));
chk('配置写了模型白名单 models', /defaults\.put\("models"/.test(body));
chk('配置写了 primary 模型', /put\("primary"/.test(body));
chk('配置写了 workspace', /defaults\.put\("workspace"/.test(body));
// 2026-12-07 改：原先只认 `if (!models.has(...))` 字面写法，后来为了让模型 thinking=adaptive
// 能补进「已经存在的模型条目」，改成了 ensure(id, alias) 辅助函数（同样只补不改，更正确）。
// 判据换成考「不覆盖用户选择」这个本质，而不是死认某一种写法。两条任一成立即通过：
//   (a) 旧写法：if (!models.has("...")) models.put(...)
//   (b) 新写法：ensure(...) 辅助函数，且函数体里对已存在字段做 has 判断（不盲写 alias/thinking）
const onlyAddNeverOverride =
  /if\s*\(!models\.has\(/.test(body) ||
  (/fun\s+ensure\(/.test(body) && /if\s*\(!m\.has\(\"alias\"\)\)/.test(body) && /if\s*\(!p\.has\(\"thinking\"\)\)/.test(body));
chk('模型白名单只补不改（有 has 判断）', onlyAddNeverOverride);
chk('模型 thinking 默认 adaptive（让模型自己判断思考深度）', /put\(\"thinking\",\s*\"adaptive\"\)/.test(body));

// 反面：不能无条件覆盖用户选择
chk('没有无条件覆盖 models（不能直接 defaults.put("models", 固定值)）',
  !/defaults\.put\("models",\s*JSONObject\(\)\s*\.put\("deepseek/.test(body));

// 拉起 App 的通道
chk('NativeBridge 有 launch 域', nb.indexOf('"launch" -> launch(') > 0);
chk('launch 支持 app 动作', /"app" ->/.test(nb));
chk('launch 支持 installed 查询', /"installed" ->/.test(nb));
chk('launch 用 FLAG_ACTIVITY_NEW_TASK（非 Activity 上下文必须）', nb.indexOf('FLAG_ACTIVITY_NEW_TASK') > 0);
chk('launch 不接受任意 Intent（无组件名注入）', !/setComponent|ComponentName\(/.test(nb));

// system prompt 必须告诉它自己有工具
const si = kn.indexOf('fun sysPrompt');
const sbody = si < 0 ? '' : kn.slice(si, kn.indexOf('/**', si + 10));
chk('sysPrompt 存在', sbody.length > 300, sbody.length);
chk('sysPrompt 提到 exec', sbody.indexOf('exec') > 0);
chk('sysPrompt 提到真实工具 search', sbody.indexOf('search') > 0);
chk('sysPrompt 提到真实工具 mem', sbody.indexOf('mem ') > 0);
chk('sysPrompt 说清工作区路径', sbody.indexOf('/storage/emulated/0/') > 0);
chk('sysPrompt 禁止「我没有这个能力」', sbody.indexOf('我没有这个能力') > 0);
chk('sysPrompt 身份是无极', sbody.indexOf('无极') > 0);

// 两条策略都必须注入 system（2026-12-02 的根因就是 gateway_stream 没注入）
// 2026-12-21 s65：从进程级 DirectClient.sysSuffix 改为每个句柄的 h.sysPrompt（防并发串台）。
chk('NativeBridge 里 sysPrompt 赋值出现 >= 2 次（两条策略都注入）',
  (nb.match(/h\.sysPrompt\s*=/g) || []).length >= 2,
  (nb.match(/h\.sysPrompt\s*=/g) || []).length);
chk('sysPrompt 在两处都调用', (nb.match(/Knowledge\.sysPrompt\(/g) || []).length >= 2,
  (nb.match(/Knowledge\.sysPrompt\(/g) || []).length);

// ===== 身份卡（2026-12-02 道友定：身份要跟模型解耦） =====
chk('写了身份卡 writeIdentityCard', /fun writeIdentityCard\(\)/.test(gl));
chk('身份卡路径是 workspace/IDENTITY.md', /"IDENTITY\.md"/.test(gl));

chk('hook 的 paths 指向 IDENTITY.md', /put\("paths",\s*JSONArray\(\)\.put\("IDENTITY\.md"\)\)/.test(gl));
chk('hook internal.enabled = true', /internal\.put\("enabled",\s*true\)/.test(gl));
chk('身份卡名为无极', /\*\*Name:\*\* 无极/.test(gl));

chk('配置检查在 procAlive 之前（否则网关活着就永远不会写配置）', (function () {
  // 2026-12-05：判据改成「在 start() 函数体内比较」。
  // 以前用全局 indexOf 找 'if (procAlive()) return true'，但 isRunning() 里也有同样的调用，
  // 而且我把那个表达式改写过 —— 全局定位会锚错地方，把正确顺序判成错。
  // 正确做法：只在 start() 体内比位置。
  var a = gl.indexOf('fun start(): Boolean');
  if (a < 0) return false;
  var seg = gl.slice(a, a + 4000);
  var w = seg.indexOf('val changed = writeConfigIfNeeded()');
  var p2 = seg.indexOf('if (procAlive()) return true');
  return w > 0 && p2 > 0 && w < p2;
})());
chk('配置变了会重启网关使其生效', /if \(changed\)/.test(gl) && /stop\(\)/.test(gl));
chk('writeConfigIfNeeded 返回 Boolean 并算三份指纹',
  /fun writeConfigIfNeeded\(\): Boolean/.test(gl) && /before != after \|\| idChanged \|\| apChanged/.test(gl));
chk('用户要保留身份卡可用 @keep-identity 守卫', /@keep-identity/.test(gl));

chk('新装版本会强制重启网关（config.stamp 判据）',
  /config\.stamp/.test(gl) && /freshInstall && procAlive\(\)/.test(gl));
chk('经验本骨架 LESSONS.md', /LESSONS\.md/.test(gl) && /fun seedLessons/.test(gl));
chk('提示词含进化机制节', /进化机制/.test(kn) && /LESSONS\.md/.test(kn));

chk('进化机制提示词含仓库地址与「安装只能用户点」', /1984929786\/endless/.test(kn) && /只能用户自己点/.test(kn));

chk('端口占用判断必须先验明是不是自己的网关（否则会把自己踢到 18800）',
  /probeOwnGateway\(curPort\)/.test(gl) && /fun probeOwnGateway/.test(gl));

chk('不再往 tools 写自定义键（会让网关 Config invalid）',
  !/tools\.put\("evolution"/.test(gl));
chk('写配置前会挡非法 tools 键', /unrecognizedToolKeys/.test(gl) && /配置未写入/.test(gl));

// ===== exec 审批两层（2026-12-02：不写就是每拿 60s 超时） =====
chk('配置层写了 tools.exec.security = full', /execCfg\.put\("security",\s*"full"\)/.test(gl));
chk('配置层写了 tools.exec.ask = off', /execCfg\.put\("ask",\s*"off"\)/.test(gl));
chk('主机层写了 exec-approvals.json（writeExecApprovals）', /fun writeExecApprovals\(\)/.test(gl));
chk('审批文件写了 askFallback = full（App 无 UI，否则默认 deny）',
  /d\.put\("askFallback",\s*"full"\)/.test(gl));
chk('审批文件保留旧 allowlist（不能清空历史批准）', /optJSONObject\("agents"\)/.test(gl));
chk('启动时调了 writeExecApprovals', /writeExecApprovals\(\)/.test(gl));

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

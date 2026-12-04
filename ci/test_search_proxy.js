#!/usr/bin/env node
/**
 * SearchProxy 的静态断言（2026-12-03）
 *
 * 治的是什么：web_search 在无极里 `fetch failed` → 模型拿不到结果 → 整轮无回复
 * → 界面显示「网关没有返回正文」。根因是网关后端 DuckDuckGo 在本机连不上（F1），
 * 而 App 侧虽然有能用的 SearchKit（bing/百度/sogou 实测可通），模型却够不到它。
 *
 * 修法：App 内起一个 loopback 的 SearXNG 兼容代理，把 SEARXNG_BASE_URL 交给网关。
 *
 * 这个测试守三条不能退化的不变量：
 *   1. 协议必须与 OpenClaw 的 searxng provider 对得上（/search + format=json + results[url,title,content]）
 *   2. 必须只绑 127.0.0.1（不能对外暴露，也不需要任何权限）
 *   3. 网关环境变量与配置必须同时写入（只写一个 → 又回到 fetch failed）
 *
 * 为什么是静态断言而不是跑起来测：CI 里没有 Android 运行时。真跑留给装机验证。
 * 这里的价值是：「有人把 provider 改回 duckduckgo」或「有人删了 env 注入」时 CI 立刻红。
 */
'use strict';
const fs = require('fs');
const path = require('path');
const { src } = require('./_paths');

const SRC = src('main/java/com/xundao/yongwuzhijing');
let pass = 0, fail = 0;
function chk(n, c, extra) {
  if (c) { pass++; console.log('PASS  ' + n); }
  else { fail++; console.log('FAIL  ' + n + (extra ? '  <- ' + extra : '')); }
}

const proxyPath = path.join(SRC, 'SearchProxy.kt');
const gwPath = path.join(SRC, 'GatewayLauncher.kt');

chk('SearchProxy.kt 存在', fs.existsSync(proxyPath));
chk('GatewayLauncher.kt 存在', fs.existsSync(gwPath));
if (!fs.existsSync(proxyPath) || !fs.existsSync(gwPath)) {
  console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
  process.exit(1);
}

const proxy = fs.readFileSync(proxyPath, 'utf8');
const gw = fs.readFileSync(gwPath, 'utf8');

// ---- 1. 协议对齐 OpenClaw 的 searxng provider ----
// dist/searxng-search-provider-*.js: url.pathname 结尾拼 "search"，参数 q / format=json
chk('实现了 /search 路径', proxy.includes('"/search"'));
chk('读取 q 参数', proxy.includes('params["q"]'));
chk('接受 format=json', proxy.includes('params["format"]'));
chk('输出 results 数组', proxy.includes('\\"results\\":['));
chk('每条带 url', proxy.includes('\\"url\\":'));
chk('每条带 title', proxy.includes('\\"title\\":'));
chk('每条带 content', proxy.includes('\\"content\\":'));
chk('复用了 SearchKit', proxy.includes('SearchKit.search('));
chk('Content-Type 是 application/json', proxy.includes('application/json'));

// ---- 2. 只绑 loopback ----
chk('绑定 127.0.0.1', proxy.includes('getByName("127.0.0.1")'));
chk('没有绑 0.0.0.0', !proxy.includes('0.0.0.0'));
chk('没有通配绑定', !/ServerSocket\(\s*PORT\s*\)/.test(proxy));

// ---- 3. 网关侧两处必须同时存在 ----
chk('启动 SearchProxy', gw.includes('SearchProxy.start(ctx)'));
chk('注入 SEARXNG_BASE_URL', gw.includes('env["SEARXNG_BASE_URL"] = SearchProxy.baseUrl()'));
chk('provider 指定 searxng', /searchCfg\.put\("provider",\s*"searxng"\)/.test(gw));
chk('搜索 enabled', /searchCfg\.put\("enabled",\s*true\)/.test(gw));
chk('没有回退到 duckduckgo', !/provider",\s*"duckduckgo"/.test(gw));

// ---- 4. 端口不能与网关/浏览器控制端口撞 ----
chk('代理端口不是 18800（网关）', !proxy.includes('PORT = 18800'));
chk('代理端口不是 18802（浏览器控制）', !proxy.includes('PORT = 18802'));

// ---- 5. 健壮性：异常不能把线程打死 ----
chk('单连接异常被捕获', proxy.includes('catch (e: Throwable)'));
chk('accept 失败不退出循环', /while \(!ss\.isClosed\)/.test(proxy));
chk('有读超时', proxy.includes('soTimeout'));

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

// 校验 icon 别名 / wallpaper 资源配置 / build.gradle 一致性
const fs = require('fs');
const fsp = require('path');
const base = fsp.resolve(process.argv[2]);
let fail = 0;
function ok(n, c, x) { console.log((c ? 'OK   ' : 'FAIL ') + n + (x ? '  ' + x : '')); if (!c) fail++; }

const mf = fs.readFileSync(base + '/AndroidManifest.xml', 'utf8');
const icon = fs.readFileSync(base + "/java/com/xundao/yongwuzhijing/IconSwitcher.kt", "utf8");

// manifest 里每个别名都要有 activity-alias
const aliasRe = /"com\.xundao\.yongwuzhijing\.(TaijiIcon\w*)"/g;
const aliases = [...new Set([...icon.matchAll(aliasRe)].map(m => m[1]))];
ok('别名列表非空', aliases.length > 0, aliases.join(','));
for (const a of aliases) ok('manifest 有 ' + a, mf.includes('android:name=".' + a + '"'));
ok('manifest 引用了 wallpaper xml', mf.includes('@xml/wallpaper'));
ok('manifest 有 BIND_WALLPAPER', mf.includes('BIND_WALLPAPER'));
ok('主 Activity 不再占 LAUNCHER 槽', !/<activity[\s\S]*?LAUNCHER[\s\S]*?<\/activity>/.test(mf))
ok('manifest 有 dataSync 前台类型', mf.includes('foregroundServiceType="dataSync"'));

// 别名必须都有 MAIN/LAUNCHER，且图标明确
const aliasBlocks = mf.match(/<activity-alias[\s\S]*?<\/activity-alias>/g) || [];
ok('activity-alias 数量对得上', aliasBlocks.length >= aliases.length, aliasBlocks.length + ' block(s)');
for (const b of aliasBlocks) {
  ok('  别名对普通启动器可见(DEFAULT 组)', b.includes('android.intent.category.DEFAULT'));
  ok('  别名指向 MainActivity', b.includes('android:targetActivity=".MainActivity"'));
}

// 功能入口：面板上的每个按钮都要在原生侧有落地实现
const uiDir = base + '/assets/ui/modules';
const pages = fs.readdirSync(uiDir).filter(f => f.endsWith('.js')).map(f => fs.readFileSync(uiDir + '/' + f, 'utf8')).join('\n');
const bridge = fs.readFileSync(base + '/java/com/xundao/yongwuzhijing/NativeBridge.kt', 'utf8');
const calls = [...pages.matchAll(/call\(\s*['"]([a-zA-Z]+)['"]\s*,\s*['"]([a-zA-Z]+)['"]/g)].map(m => m[1] + '.' + m[2]);
const uniq = [...new Set(calls)];
const domains = new Set([...bridge.matchAll(/\n\s*"([a-zA-Z]+)" -> [a-zA-Z]+\(/g)].map(m => m[1]));
for (const c of uniq) {
  const [d, act] = c.split('.');
  if (!domains.has(d)) { ok('入口 ' + c + ' 有对应域', false, '缺域 ' + d); continue; }
  const has = new RegExp('private fun ' + d + '\\([\\s\\S]*?"' + act + '"\\s*->').test(bridge);
  ok('入口 ' + c, has, has ? '' : '动作未实现');
}
console.log(fail === 0 ? 'PASS' : 'FAIL ' + fail);
process.exit(fail ? 1 : 0);

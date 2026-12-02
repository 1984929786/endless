/**
 * test_kt_scan.js —— 给 kt_scan.js 自己把关：它必须能抓住已知的坏样本，且不误报好样本。
 * 判据（SOUL 五之二）：判据不可靠就换判据。这里用「红→绿」对照。
 */
const { execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');
const os = require('os');

const SCAN = path.join(__dirname, 'kt_scan.js');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'ktscan-'));

let pass = 0, fail = 0;
function chk(name, cond) { if (cond) { pass++; } else { fail++; console.log('  ✗ ' + name); } }

function run(src, name) {
  const f = path.join(tmp, name + '.kt');
  fs.writeFileSync(f, src);
  let out = '', code = 0;
  try { out = execFileSync(process.execPath, [SCAN, f], { encoding: 'utf8' }); }
  catch (e) { out = (e.stdout || '') + (e.stderr || ''); code = e.status; }
  return { out, code };
}

// ---- 坏样本 1：表达式体函数里 return（2026-12-02 实际踩的坑）----
{
  const src = [
    'class A {',
    '    fun f(p: Int): Boolean = try {',
    '        val tk = "x"',
    '        if (tk.isEmpty()) return false',
    '        true',
    '    } catch (t: Throwable) { false }',
    '}',
  ].join('\n');
  const r = run(src, 'bad_expr_return');
  chk('抓到表达式体里的 return', r.code === 1 && /表达式体/.test(r.out));
}

// ---- 坏样本 2：原始字符串闭合缩进过深且无 trimIndent ----
{
  const src = [
    'fun g() {',
    '    val s = """',
    '# 标题',
    '正文',
    '        """',
    '}',
  ].join('\n');
  const r = run(src, 'bad_raw_indent');
  chk('抓到原始字符串缩进过深', r.code === 1 && /原始字符串/.test(r.out));
}

// ---- 坏样本 3：括号不配平 ----
{
  const src = 'fun h() {\n    val a = (1 + 2\n}\n';
  const r = run(src, 'bad_bracket');
  chk('抓到括号不配平', r.code === 1 && /括号/.test(r.out));
}

// ---- 好样本 1：块体函数里的 return 是合法的 ----
{
  const src = [
    'class B {',
    '    fun f(p: Int): Boolean {',
    '        if (p <= 0) return false',
    '        return true',
    '    }',
    '}',
  ].join('\n');
  const r = run(src, 'good_block_return');
  chk('块体里的 return 不误报', r.code === 0);
}

// ---- 好样本 2：字符字面量 \'{\' 不能被当成花括号 ----
{
  const src = [
    'fun k(s: String): Int {',
    "    val i = s.indexOf('{')",
    "    if (s.getOrNull(0) != '{') return -1",
    '    return i',
    '}',
  ].join('\n');
  const r = run(src, 'good_char_brace');
  chk("字符字面量 '{' 不误报括号", r.code === 0);
}

// ---- 好样本 3：trimIndent 的原始字符串，内容顶格是合法的 ----
{
  const src = [
    'fun m() {',
    '    val s = """',
    'const x=1;',
    '""".trimIndent()',
    '}',
  ].join('\n');
  const r = run(src, 'good_trimindent');
  chk('trimIndent 的原始字符串不误报', r.code === 0);
}

// ---- 好样本 4：嵌套 lambda 里的 return 不算表达式体的裸 return（非局部 return 需标签，这里用标签形式）----
{
  const src = [
    'fun n(list: List<Int>): Int = run {',
    '    list.forEach { if (it > 0) return@forEach }',
    '    list.size',
    '}',
  ].join('\n');
  const r = run(src, 'good_labelled_return');
  chk('带标签的 return 不误报', r.code === 0);
}

console.log(`---- ${pass} pass / ${fail} fail ----`);
process.exit(fail ? 1 : 0);

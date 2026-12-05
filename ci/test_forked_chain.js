// ci/test_forked_chain.js —— 并联双链下的上下文必须完整
//
// 2026-12-05 道友实测：「它记得我说'你好'，也就是首次交互那句记得，后面的反而忘记了。」
//
// 这个现象形状很特别：记得**开头**，忘了**中间**。
// 按「链断在末尾」explain不通（那样是记得开头、忘了最近的，正好相反）。
//
// 真正机制：
//   网关自己也往同一个 jsonl 写 assistant，用的是**它自己的** parentId，
//   它不知道我方插进去的新消息 → 文件里长出两条「并联链」：
//
//     A(你好) → B(助手) → C(检测tool) → D(助手)   ← 主干
//                ↘ E(限制说明) → F(助手)          ← 网关另起的支链
//
//   chainOf() 从**文件最后一条**回溯 parentId：如果最后那条挂在支链上，
//   回溯只拿到 E→F 这一小段；而最早那条「你好」因在主干源头也可能被带进来，
//   中间那几条（C、D）就被跳过了 = 「记得开头、忘了中途」。
//
// 本检查用**真实结构**构造三种文件形态，直接跑等效于 Kotlin 的算法：
//   A. 单链（正常）：链==文件，全部命中
//   B. 并联双链（故障）：必须退化为文件顺序，中间消息不能丢
//   C. 8 位 id 混入（旧数据）：链在混合点断，也必须退化
const fs = require('fs');
const path = require('path');

let pass = 0, fail = 0;
function ok(n, c, d) { if (c) { pass++; console.log('pass ' + n); } else { fail++; console.log('FAIL ' + n + (d ? '  → ' + d : '')); } }

// ---- 等效实现（与 SessionParser.kt 的 chainOf 逻辑一一对应）----
function chainOf(objs) {
  const byId = {};
  objs.forEach(o => { if (o.id) byId[o.id] = o; });
  const chain = [], seen = new Set();
  let cur = [...objs].reverse().find(o => o.id);
  while (cur && cur.id && !seen.has(cur.id)) {
    seen.add(cur.id); chain.push(cur);
    cur = cur.parentId ? byId[cur.parentId] : null;
  }
  chain.reverse();
  const msgCount = objs.filter(o => o.type === 'message').length;
  const inChain = chain.filter(o => o.type === 'message').length;
  if (msgCount > 0 && inChain < msgCount) return objs;  // 分叉/断链 → 文件顺序
  return chain;
}

const M = (id, pid, role, t) => ({ type: 'message', id, parentId: pid, message: { role, content: [{ type: 'text', text: t }] } });
const S = (id) => ({ type: 'session', id });

// ---------- A. 单链 ----------
{
  const o = [S('s'), M('a', 's', 'user', '你好'), M('b', 'a', 'assistant', '你好道友'),
    M('c', 'b', 'user', '检测tool'), M('d', 'c', 'assistant', '两个工具都正常'),
    M('e', 'd', 'user', '这些限制会有什么问题'), M('f', 'e', 'assistant', '指的是哪一批')];
  const ch = chainOf(o).filter(x => x.type === 'message').map(x => x.message.content[0].text);
  ok('A 单链：7 条全在', ch.length === 6, 'got ' + ch.length);
  ok('A 单链：顺序正确', ch[0] === '你好' && ch[5] === '指的是哪一批');
}

// ---------- B. 并联双链（本次故障场景）----------
{
  // 主干：s→a→b，之后网关另起支链 e→f，我方消息 c→d 被甩在主干上
  const o = [
    S('s'),
    M('a', 's', 'user', '你好'),
    M('b', 'a', 'assistant', '你好道友'),
    M('c', 'b', 'user', '检测tool'),
    M('d', 'c', 'assistant', '两个工具都正常'),
    // 网关另起分支：parentId 指向中间某处，不接 d
    M('e', 'c', 'user', '限制说明...'),
    M('f', 'e', 'assistant', '可用/不可用一览'),
    M('g', 'f', 'user', '这些限制会导致什么问题'),
    M('h', 'g', 'assistant', '指的是哪一批'),
  ];
  const got = chainOf(o).filter(x => x.type === 'message').map(x => x.message.content[0].text);
  ok('B 并联链：全部 8 条都在（不丢中间）', got.length === 8, 'got ' + got.length + ' → ' + JSON.stringify(got));
  ok('B 并联链：第一句「你好」在', got[0] === '你好');
  ok('B 并联链：中间「检测tool」没被跳过', got.includes('检测tool'), JSON.stringify(got));
  ok('B 并联链：最后一句在', got[got.length - 1] === '指的是哪一批');
}

// ---------- C. 8 位 id 混入（旧数据，写入侧已修但旧文件还在）----------
{
  const o = [
    S('s'),
    M('11111111', 's', 'user', '你好'),
    M('22222222', '11111111', 'assistant', '你好道友'),
    // 网关写完整 UUID，但 parentId 指向 8 位 → 断
    M('aaaaaaaa-1111-2222-3333-444444444444', '22222222', 'user', '检测tool'),
    M('bbbbbbbb-1111-2222-3333-444444444444', 'aaaaaaaa-1111-2222-3333-444444444444', 'assistant', '两个工具都正常'),
  ];
  const got = chainOf(o).filter(x => x.type === 'message').map(x => x.message.content[0].text);
  ok('C 旧数据：4 条全在（断链后退化）', got.length === 4, 'got ' + got.length);
  ok('C 旧数据：中间的也在', got.includes('检测tool'));
}

// ---------- D. 源码层守门 ----------
const SP = path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'xundao', 'yongwuzhijing', 'SessionParser.kt');
const src = fs.readFileSync(SP, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/[^\n]*/g, '$1');
ok('D 新增 lastPhysicalId（按文件物理顺序取末条）', /fun lastPhysicalId\(/.test(src));
ok('D lastId 优先用物理末条', /val phys = lastPhysicalId\(f\)/.test(src));
ok('D chainOf 分叉时退化为文件顺序（inChain < msgCount）', /inChain < msgCount/.test(src));

console.log(fail === 0 ? 'PASS 并联双链上下文检查全通过' : '---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail === 0 ? 0 : 1);

// 会话 jsonl → 当前分支消息（OpenClaw 2026.11 结构）
const fs = require('fs');

function parseSessionFile(p, limit) {
  let raw;
  try { raw = fs.readFileSync(p, 'utf8'); } catch (e) { return []; }
  const lines = raw.split('\n');
  const objs = [];
  for (const l of lines) {
    if (!l || l[0] !== '{') continue;
    try { objs.push(JSON.parse(l)); } catch (e) { /* 半行忽略 */ }
  }
  const byId = new Map();
  let last = null;
  for (const o of objs) { if (o && o.id) { byId.set(o.id, o); last = o; } }
  const chain = [];
  const guard = new Set();
  let cur = last;
  while (cur && cur.id && !guard.has(cur.id)) {
    guard.add(cur.id);
    chain.push(cur);
    cur = cur.parentId ? byId.get(cur.parentId) : null;
  }
  chain.reverse();
  const out = [];
  for (const o of chain) {
    if (o.type !== 'message' || !o.message) continue;
    const m = o.message;
    const parts = Array.isArray(m.content) ? m.content : [{ type: 'text', text: String(m.content || '') }];
    if (parts.some(x => x.type === 'toolResult' || x.type === 'tool_result')) continue;
    const text = parts.filter(x => x.type === 'text').map(x => x.text || '').join('');
    if (!text.trim()) continue;
    out.push({ role: m.role === 'user' ? 'user' : 'agent', text });
  }
  return limit ? out.slice(-limit) : out;
}

function listMeta(dir, maxFiles) {
  let names = [];
  try { names = fs.readdirSync(dir).filter(n => n.endsWith('.jsonl')); } catch (e) { return []; }
  const items = [];
  for (const n of names) {
    const full = dir + '/' + n;
    let st; try { st = fs.statSync(full); } catch (e) { continue; }
    if (st.size < 20) continue;
    const id = n.slice(0, -6);
    if (metaCache.id === id && metaCache.mtime === st.mtimeMs) { items.push(metaCache.item); continue; }
    const msgs = parseSessionFile(full, 999);
    const lastUser = [...msgs].reverse().find(x => x.role === 'user');
    const lastMsg = msgs.length ? msgs[msgs.length - 1] : null;
    let title = lastUser ? lastUser.text.replace(/\s+/g, ' ').slice(0, 28) : (id.startsWith('main') ? '主会话' : id);
    const item = {
      id, title: title || '新对话',
      preview: lastMsg ? lastMsg.text.replace(/\s+/g, ' ').slice(0, 60) : '',
      count: msgs.length, updated: st.mtimeMs, size: st.size,
      plugin: id.startsWith('plugin-'), main: id.startsWith('main'),
    };
    metaCache.id = id; metaCache.mtime = st.mtimeMs; metaCache.item = item;
    items.push(item);
  }
  items.sort((a, b) => b.updated - a.updated);
  return items.slice(0, maxFiles || 100);
}
const metaCache = {};

module.exports = { parseSessionFile, listMeta };

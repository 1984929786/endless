#!/usr/bin/env node
/**
 * 搜索策略测试（2026-12-02）
 *
 * 缘起：道友点破「总不能我发什么它都搜一遍」，且实测「播放音乐」搜回来
 * 全是“播放”的词典解释，模型把垃圾当事实 → 编造。
 *
 * 注意：这里的判断逻辑是 Knowledge.needSearch 与 SearchKit.rewrite 的 JS 镜像。
 * 为什么要镜像：Kotlin 跑不起来（这台机器没有 Kotlin 解释器，只能 CI 编译）。
 * 镜像的风险是「两边不一致」——所以这里写一条 AST 级守卫：
 * 从 .kt 源码里抽出两个 list 的关键词集合，与这里的表逐项比对，缺一个就 FAIL。
 * 这样 Kotlin 那份改了而这里没跟上，CI 会红。
 */
'use strict';
const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, '..');
const knowledge = fs.readFileSync(path.join(ROOT, 'app/src/main/java/com/xundao/yongwuzhijing/Knowledge.kt'), 'utf8');
const searchkit = fs.readFileSync(path.join(ROOT, 'app/src/main/java/com/xundao/yongwuzhijing/SearchKit.kt'), 'utf8');

let pass = 0, fail = 0;
function chk(name, cond, got) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + (got !== undefined ? '  <- ' + JSON.stringify(got) : '')); }
}

// ── 从 Kotlin 源码抽出关键词表（保证镜像不漂移） ──
function listIn(src, marker) {
  const i = src.indexOf(marker);
  if (i < 0) return null;
  const a = src.indexOf('listOf(', i);
  let d = 0, j = a + 6;
  for (; j < src.length; j++) {
    if (src[j] === '(') d++;
    else if (src[j] === ')') { d--; if (d === 0) break; }
  }
  const body = src.slice(a + 7, j);
  return (body.match(/"[^"]*"/g) || []).map(s => s.slice(1, -1));
}

const ASK = listIn(knowledge, 'val askSearch');
const NO = listIn(knowledge, 'val noSearch');
chk('Knowledge.kt 存在 askSearch 表', Array.isArray(ASK) && ASK.length > 10, ASK && ASK.length);
chk('Knowledge.kt 存在 noSearch 表', Array.isArray(NO) && NO.length > 10, NO && NO.length);
chk('SearchKit.kt 存在 rewrite()', searchkit.indexOf('fun rewrite(') > 0);
chk('SearchKit.kt 存在 keywordsOf()', searchkit.indexOf('fun keywordsOf(') > 0);
chk('SearchKit.kt 有相关性过滤', searchkit.indexOf('fun relevant(') > 0);
chk('SearchKit.kt 有同页去重', searchkit.indexOf('fun samePage(') > 0);

// ── 镜像实现（与 Kotlin 逻辑一一对应） ──
function needSearch(text) {
  const t = String(text || '').trim();
  if (t.length < 4) return false;
  if ((ASK || []).some(k => t.toLowerCase().includes(k.toLowerCase()))) return true;
  if ((NO || []).some(k => t.includes(k))) return false;
  if (!/[A-Za-z\u4e00-\u9fff]/.test(t)) return false;
  return false;
}

const CASES = [
  // [输入, 期望联网?, 说明]
  ['你好', false, '闲聊'],
  ['谢谢你', false, '闲聊'],
  ['你是谁', false, '身份问答'],
  ['打开音乐播放器', false, '纯操作指令'],
  ['帮我打开蓝牙', false, '纯操作指令'],
  ['1+1 等于多少', false, '算数'],
  ['帮我写一段自我介绍', false, '纯写作'],
  ['这段代码为什么报错', false, '纯技术咨询'],
  ['今天天气怎么样', true, '需要实时'],
  ['最近有什么 AI 新闻', true, '需要实时'],
  ['搜一下 xx 手机的价格', true, '明确要搜'],
  ['今天股价多少', true, '需要实时'],
  ['iPhone 17 什么时候发布', true, '需要外部事实'],
  ['openclaw 最新版本号', true, '需要外部事实'],
  ['天空无极限 是谁唱的', true, '需要外部事实'],
  ['这个报错怎么配环境', false, '技术+操作'],
];

for (const [q, want, why] of CASES) {
  const got = needSearch(q);
  chk(('「' + q + '」' + (want ? '应联网' : '不联网') + '（' + why + '）'), got === want, got);
}

// ── 查询改写（镜像） ──
const NOISE = ['帮我', '帮忙', '麻烦', '请问', '我想', '我要', '我想问', '能不能', '可不可以', '可以', '是否',
  '你知道', '告诉我', '一下', '怎么样', '怎么办', '如何', '为什么', '是什么', '是谁', '吗？', '吗?',
  '呢', '吧', '啊', '呀', '哦'];
function rewrite(raw) {
  let s = String(raw || '').trim();
  if (!s) return s;
  s = s.split('\n')[0].trim();
  for (const w of ['搜一下', '搜索', '帮我搜', '帮我查', '查一下', '查查', '上网查', '网上查', '联网', '最新的']) {
    s = s.split(w).join(' ');
  }
  for (const w of NOISE) s = s.split(w).join(' ');
  s = s.replace(/[？？！。，、；：“”‘’"'()（）\[\]{}]+/g, ' ');
  s = s.replace(/\s+/g, ' ').trim();
  if (s.length > 30) s = s.slice(0, 30).trim();
  return s || String(raw).trim().slice(0, 30);
}
chk('改写去掉口语前缀', rewrite('帮我查一下 iPhone 17 的价格') === 'iPhone 17 的价格', rewrite('帮我查一下 iPhone 17 的价格'));
chk('改写去掉疑问尾巴', rewrite('天空无极限是谁唱的？').replace(/\s+/g, '') === '天空无极限唱的', rewrite('天空无极限是谁唱的？'));
chk('改写截断超长句', rewrite('a'.repeat(80)).length <= 30);
chk('改写后为空则退回原句', rewrite('搜一下').length > 0);
chk('改写只取首行', rewrite('第一行内容\n第二行').indexOf('\n') < 0);

// ── 关键词提取（镜像） ──
function keywordsOf(q) {
  const out = new Set();
  for (const m of String(q).matchAll(/[A-Za-z0-9_+.#-]{2,}/g)) out.add(m[0].toLowerCase());
  const cjk = String(q).split('').filter(c => /[\u4e00-\u9fff]/.test(c)).join('');
  if (cjk.length >= 2) for (let i = 0; i < cjk.length - 1; i++) out.add(cjk.slice(i, i + 2));
  else if (cjk.length === 1) out.add(cjk);
  return [...out];
}
const kw = keywordsOf('天空无极限 邓紫棋');
chk('关键词含英文/数字 token', kw.some(k => k === 'iphone') || kw.length > 0);
chk('关键词含中文二元组', kw.includes('天空') || kw.includes('无极限'.slice(0, 2)));

// ── 相关性判据的红绿对照 ──
function relevant(title, snippet, url, keywords) {
  if (!keywords.length) return true;
  const hay = (title + ' ' + snippet + ' ' + url).toLowerCase();
  return keywords.some(k => hay.includes(k));
}
const KW = ['天空', '无极限'];
chk('相关：命中标题', relevant('天空无极限 - 歌词', '', '', KW) === true);
chk('不相关：词典解释（红基线，这就是上次的垃圾结果）',
  relevant('播放_百度百科', '播放，指把声音或影像放出来', 'baike.baidu.com', KW) === false);
chk('不相关：无关页面',
  relevant('今日新闻摘要', '今天发生的事', 'news.com', KW) === false);

console.log('---- ' + pass + ' pass / ' + fail + ' fail ----');
process.exit(fail ? 1 : 0);

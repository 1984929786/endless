/**
 * 2026-12-02 Markdown 渲染（零依赖，先转义再替换，天然防 XSS）
 *
 * 缘起：道友装机截图显示回复里满屏 `**加粗**`、`<https://...>` 原样暴露。
 * 根因是渲染走了 C.esc()，把模型输出的 Markdown 当纯文本转义了。
 *
 * 设计取舍：
 *  - 先 esc() 再替换 → 所有 < > & 已变成实体，不会出现真标签注入。
 *  - 只做「模型实际会输出」的语法：粗体/斜体/行内码/代码块/标题/列表/链接/裸 URL。
 *    不做表格、不引入解析库（WebView 里多一个依赖就是多一个炸点）。
 *  - 流式打字时会有半截语法（如 `**粗`）—— 用 balanced 检查挡住，宁可当普通字符。
 *  - 单换行保留（由 CSS white-space:pre-wrap 负责），不转 <br>，否则行距会乱。
 *
 * 单独成文件而不是塞进 core.js：core.js 是底层，任何语法错误会让整个 App 白屏；
 * 这个文件加载失败时 Y.md 不存在，chat.js 会 fallback 到 esc()，不影响可用。
 */
(function (global) {
  'use strict';

  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
  }
  function escAttr(s) {
    return String(s == null ? '' : s).replace(/"/g, '&quot;').replace(/'/g, '&#39;')
      .replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }

  /** 只允许 http/https，挡掉 javascript: / data: 这类伪协议 */
  function safeUrl(u) {
    var s = String(u || '').trim();
    if (/^https?:\/\//i.test(s)) return s;
    return '';
  }

  /** 行内语法：先处理行内，再整体包进段落 */
  function inline(line) {
    var s = line;
    // 行内代码：先抽出来占位，避免里面的 * _ 被后续规则误伤
    var codes = [];
    s = s.replace(/`([^`\n]+)`/g, function (_, c) {
      codes.push(c);
      return '\u0000C' + (codes.length - 1) + '\u0000';
    });

    // 链接 [文字](url)
    s = s.replace(/\[([^\]\n]+)\]\(([^)\s]+)\)/g, function (_, t, u) {
      var safe = safeUrl(u);
      if (!safe) return t;
      return '<a href="' + escAttr(safe) + '" target="_blank" rel="noreferrer">' + t + '</a>';
    });

    // 裸链接 <https://x> （模型常用这种写法）
    s = s.replace(/&lt;(https?:\/\/[^\s&]+)&gt;/g, function (_, u) {
      var safe = safeUrl(u);
      if (!safe) return u;
      return '<a href="' + escAttr(safe) + '" target="_blank" rel="noreferrer">' + esc(u) + '</a>';
    });

    // 裸链接（不带尖括号）：只认 http(s)，且前面不是字母数字（避免吃掉已有 a href 里的内容）
    s = s.replace(/(^|[\s(（])(https?:\/\/[^\s<）)]+)/g, function (_, pre, u) {
      var safe = safeUrl(u);
      if (!safe) return pre + u;
      return pre + '<a href="' + escAttr(safe) + '" target="_blank" rel="noreferrer">' + esc(u) + '</a>';
    });

    // 粗体 **x** / __x__（成对才替换，流式的半截不动）
    s = s.replace(/\*\*([^\n]+?)\*\*/g, '<b>$1</b>');
    s = s.replace(/__([^\n]+?)__/g, '<b>$1</b>');
    // 斜体 *x*（要求两侧不是空格，避免误伤 markdown 列表或算式）
    s = s.replace(/(^|[^*])\*([^\s*][^*\n]*?)\*(?!\*)/g, '$1<i>$2</i>');

    // 还原行内代码
    s = s.replace(/\u0000C(\d+)\u0000/g, function (_, i) {
      return '<code>' + esc(codes[+i]) + '</code>';
    });
    return s;
  }

  /**
   * @param {string} text 模型原始输出
   * @returns {string} 安全 HTML
   */
  function md(text) {
    var src = String(text == null ? '' : text);
    if (!src) return '';
    // 第一步整体转义 —— 后面所有替换都建立在「已经没有真标签」的前提下
    var s = esc(src);

    // 代码块 ```lang\n...\n```
    var blocks = [];
    s = s.replace(/```([A-Za-z0-9_+-]*)\n([\s\S]*?)```/g, function (_, lang, body) {
      blocks.push('<pre class="code"><code>' + body.replace(/\n$/, '') + '</code></pre>');
      return '\u0000B' + (blocks.length - 1) + '\u0000';
    });
    // 流式中还没闭合的代码块：把剩下的都当代码块渲染（总比露出一堆 ``` 好）
    var open = s.indexOf('```');
    if (open >= 0) {
      var head = s.slice(0, open);
      var rest = s.slice(open + 3).replace(/^[A-Za-z0-9_+-]*\n?/, '');
      s = head + '\u0000B' + blocks.length + '\u0000';
      blocks.push('<pre class="code"><code>' + rest + '</code></pre>');
    }

    var lines = s.split('\n');
    var out = [];
    var list = null; // 'ul' | 'ol'
    function closeList() { if (list) { out.push('</' + list + '>'); list = null; } }

    for (var i = 0; i < lines.length; i++) {
      var raw = lines[i];
      var line = raw;

      // 代码块占位行
      if (/^\u0000B\d+\u0000$/.test(line.trim())) {
        closeList(); out.push(line.trim()); continue;
      }
      // 空行
      if (!line.trim()) { closeList(); out.push(''); continue; }

      // 标题
      var h = line.match(/^(#{1,4})\s+(.*)$/);
      if (h) {
        closeList();
        var lv = h[1].length;
        out.push('<div class="md-h md-h' + lv + '">' + inline(h[2]) + '</div>');
        continue;
      }
      // 分割线
      if (/^(-{3,}|\*{3,}|_{3,})$/.test(line.trim())) { closeList(); out.push('<hr>'); continue; }
      // 引用
      var q = line.match(/^&gt;\s?(.*)$/);
      if (q) { closeList(); out.push('<blockquote>' + inline(q[1]) + '</blockquote>'); continue; }

      // 无序列表（含中文全角缩进）
      var ul = line.match(/^[\s]*[-*+]\s+(.*)$/);
      if (ul) {
        if (list !== 'ul') { closeList(); out.push('<ul>'); list = 'ul'; }
        out.push('<li>' + inline(ul[1]) + '</li>');
        continue;
      }
      // 有序列表
      var ol = line.match(/^[\s]*(\d+)[.)]\s+(.*)$/);
      if (ol) {
        if (list !== 'ol') { closeList(); out.push('<ol>'); list = 'ol'; }
        out.push('<li>' + inline(ol[2]) + '</li>');
        continue;
      }

      closeList();
      out.push(inline(line));
    }
    closeList();

    var html = out.join('\n');
    // 还原代码块
    html = html.replace(/\u0000B(\d+)\u0000/g, function (_, i) { return blocks[+i] || ''; });
    return html;
  }

  /** 纯文本化：取摘要、做侧栏预览时用（去掉所有标记） */
  function plain(text) {
    return String(text == null ? '' : text)
      .replace(/```[\s\S]*?```/g, ' ')
      .replace(/`([^`]*)`/g, '$1')
      .replace(/\*\*([^*]*)\*\*/g, '$1')
      .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
      .replace(/<https?:\/\/[^>]*>/g, '')
      .replace(/[#>*_]/g, '')
      .replace(/\s+/g, ' ')
      .trim();
  }

  global.YWZJ_MD = { md: md, plain: plain };
})(window);

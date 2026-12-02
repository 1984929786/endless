/**
 * 把网关正文里的「（正在执行：X）」拆成过程行（2026-12-02）
 *
 * 缘起：道友装机问「它是不是不会调用工具」。实测网关 /v1 流式响应里，
 * 工具调用是以正文文本 `（正在执行：web_search）\n` 发出来的 —— 不是 delta.tool_calls，
 * 所以 App 前端只会把它当普通文字塞进气泡，用户看到的就是一堆括号废话，
 * 完全不像「在调工具」。
 *
 * 这个文件负责把这类行剥出来变成 steps，正文只留真正要说的话。
 * 判据：
 *  - 独占一行的 `（正在执行：xxx）` / `（已完成：xxx）` / `（工具 xxx 返回）`
 *  - 行首行尾的都认，但必须是整行，避免误伤正文里恰好提到的词
 *  - 流式没打完的半截行（`（正在执行：web_se`）先扣住，等下一帧
 */
(function (global) {
  'use strict';

  // 整行匹配：可选前后空白
  var RE_STEP = /^[ \t]*[（(]\s*(正在执行|已完成|正在搜索|搜索完成|工具|调用)[:：]\s*([^）)]{1,40})[）)][ \t]*$/;
  var RE_RESULT = /^[ \t]*[（(]\s*([^）)]{1,60}?)\s*(返回|结果)[^）)]{0,20}[）)][ \t]*$/;

  /**
   * @param {string} text 累计正文
   * @returns {{text:string, steps:Array<{s:string,done:boolean,err:boolean}>}}
   *          text 是剥掉过程行后的正文；steps 里每条带开始/完成状态
   */
  function split(text) {
    var src = String(text == null ? '' : text);
    var lines = src.split('\n');
    var keep = [];
    var steps = [];
    // 保留最后一行如果可能是未写完的过程行
    var holdLast = false;
    if (lines.length && /^[ \t]*[（(][^）)]*$/.test(lines[lines.length - 1])) holdLast = true;

    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      var isLast = i === lines.length - 1;

      if (holdLast && isLast && /^[ \t]*[（(]/.test(line)) {
        keep.push(line); // 半截行先留着，别吞
        continue;
      }

      var m = line.match(RE_STEP);
      if (m) {
        var kind = m[1], name = m[2].trim();
        var verb = kind === '正在执行' || kind === '正在搜索' ? '正在' : '已';
        var label;
        if (kind === '正在搜索') label = '正在搜索网页…';
        else if (kind === '搜索完成') label = '搜索完成';
        else if (kind === '正在执行') label = '正在执行 ' + name + '…';
        else if (kind === '已完成') label = '已完成 ' + name;
        else if (kind === '调用') label = '正在调用 ' + name + '…';
        else label = name;

        // 同名工具的「正在」和「已完成」合并成一条，避免满屏重复
        var found = null;
        for (var k = steps.length - 1; k >= 0; k--) {
          if (steps[k].name === name) { found = steps[k]; break; }
        }
        var done = (kind === '已完成' || kind === '搜索完成');
        // 「（已完成：web_search 失败）」—— 失败信息在 name 里
        var bad = /失败|错误|error|超时/i.test(name);
        if (found) {
          if (done) { found.done = true; found.err = bad; found.s = (kind === '搜索完成' ? '搜索完成' : '已完成 ' + name); }
        } else {
          steps.push({ name: name, s: label, done: done, err: bad });
        }
        continue;
      }

      var r = line.match(RE_RESULT);
      if (r) {
        steps.push({ name: r[1], s: r[1] + r[2], done: true, err: /失败|错误|error/i.test(line) });
        continue;
      }

      keep.push(line);
    }

    // 清理因剥行产生的多余空行（连续 3 个以上 \n → 2 个）
    var out = keep.join('\n').replace(/\n{3,}/g, '\n\n').replace(/^\n+/, '');
    return { text: out, steps: steps };
  }

  global.YWZJ_STEPS = { split: split };
})(window);

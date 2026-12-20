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

  // 2026-12-03：结构化标记（网关侧 patch_sse_keepalive.js 产出）。
  //   <<WZJ:tool|exec>>        工具开始
  //   <<WZJ:tool_done|exec>>   工具结束
  //   <<WZJ:text>>             从这里开始是正文
  // 标记可能跨帧断开（流式），所以做残片暂存。
  // 2026-12-05 根因（道友实测：工具行一闪就没了，正文里冒出 `:tool_done|exec>>` 这种碎片）：
  //   下面用 rest.match(RE) 判断「当前位置是不是某个标记」，但 match 不加 ^ 会匹配到
  //   字符串里**任意位置**。结果：`<<WZJ:tool|exec>><<WZJ:tool_done|exec>>` 开头时，
  //   DONE_RE 在偏移 17 处命中，而 md[0].length 只有 25，pos 跳错，吃掉一半标记。
  //   → 必须用 `^` 锚定在 rest 开头（rest 就是从 lt 开始切的）。
  var DONE_RE = /^<<WZJ:tool_done\|([^>]{1,40})>>/;
  /** 2026-12-05：工具名 → 首次出现的时刻。split() 每次重算，必须外置才能累计秒数。*/
  var toolStartAt = {};
  var TOOL_RE = /^<<WZJ:tool\|([^>]{1,40})>>/;
  var TEXT_RE = /^<<WZJ:text>>/;
  // 可能是半截标记的尾巴，先扣住
  var PARTIAL_RE = /<<W?Z?J?(:[^>]{0,40})?$/;;

  /**
   * @param {string} text 累计正文
   * @returns {{text:string, steps:Array<{s:string,done:boolean,err:boolean}>}}
   *          text 是剥掉过程行后的正文；steps 里每条带开始/完成状态
   */
  function split(text) {
    var src = String(text == null ? '' : text);

    // ---- 先抽结构化标记（2026-12-03）----
    // 做法：逐段扫描，标记命中就转成 step，不命中则留在正文。
    // 半截标记（流式没传完）先扣住，等下一帧再拼。
    var markSteps = [];
    var buf = '';
    var pos = 0;
    var inText = false; // 见过 <<WZJ:text>> 之后不再把标记当工具
    while (pos < src.length) {
      var lt = src.indexOf('<<', pos);
      if (lt < 0) { buf += src.slice(pos); break; }
      buf += src.slice(pos, lt);
      var rest = src.slice(lt);
      var md = rest.match(DONE_RE);
      var mt = rest.match(TOOL_RE);
      var mx = rest.match(TEXT_RE);
      if (md) {
        var nm = md[1];
        var hit = null;
        for (var q = markSteps.length - 1; q >= 0; q--) {
          if (markSteps[q].name === nm && !markSteps[q].done) { hit = markSteps[q]; break; }
        }
        if (hit) { hit.done = true; hit.s = '已完成 ' + nm; }
        else markSteps.push({ name: nm, s: '已完成 ' + nm, done: true, err: false, tool: true });
        delete toolStartAt[nm];
        pos = lt + md[0].length; continue;
      }
      if (mt) {
        // 2026-12-05：工具开始的时刻要记下来 —— 网关在工具跑的过程里一个字节都不发，
        //   用户只能干等（实测：37 秒完全静默）。
        //   注意：split() 每次重算，Date.now() 不能当场取（那样永远是 0 秒）。
        //   用一张全局表记住「这个名字第一次被看见的时刻」，同一轮内累计。
        var _t0 = toolStartAt[mt[1]];
        if (!_t0) { _t0 = Date.now(); toolStartAt[mt[1]] = _t0; }
        markSteps.push({ name: mt[1], s: '正在执行 ' + mt[1] + '…', done: false, err: false, tool: true, t0: _t0 });
        pos = lt + mt[0].length; inText = false; continue;
      }
      if (mx) { inText = true; pos = lt + mx[0].length; continue; }
      // 半截标记（如 `<<WZJ:to`）→ 扣住，等下一帧
      if (PARTIAL_RE.test(rest) && rest.length < 40 && /^<<[^>]*$/.test(rest)) {
        buf += rest; // 原样留着，下一帧拼上后会被重新识别
        pos = src.length;
        break;
      }
      buf += '<<';
      pos = lt + 2;
    }
    src = buf;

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
    // 结构化标记的 step 优先，排在前面
    return { text: out, steps: markSteps.concat(steps) };
  }

  global.YWZJ_STEPS = {
    split: split,
    // 2026-12-21 s65：流被中止/切会话后，toolStartAt 里会残留上一轮的时间戳，
    // 下一轮同名工具「已跑 Ns」会变成天文数字。新流开始时清一次。
    reset: function () { toolStartAt = {}; }
  };
})(window);

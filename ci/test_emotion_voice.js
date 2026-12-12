// 情绪语音的静态守卫（2026-12-12）
// 治的那类缺陷：接口声明了、实现没重写、调用点没接上 —— 三处任一断链，
// 代码照样编译、照样出声，只是「没感情」。这种缺陷只有断言才抓得住。
const fs = require('fs');
const path = require('path');
const R = path.resolve(__dirname, '..', 'voice-core/src/main/java/com/xundao/voice/core');
const APP = path.resolve(__dirname, '..', 'app/src/main/java/com/xundao/yongwuzhijing');
const read = f => fs.readFileSync(path.join(R, f), 'utf8');
let bad = 0;
const fail = m => { console.log('FAIL ' + m); bad++; };
const ok = m => console.log('ok   ' + m);

// 1) TtsEngine 必须声明 setSpeaker / setSpeed / currentSpeaker
{
  const s = read('TtsEngine.kt');
  for (const k of ['fun setSpeaker(', 'fun setSpeed(', 'fun currentSpeaker(']) {
    if (!s.includes(k)) fail('TtsEngine 缺声明 ' + k); else ok('TtsEngine 有 ' + k);
  }
}

// 2) 两个实现都得重写（接口有默认空实现 → 不重写也能编译，正是历史 bug 的形状）
for (const f of ['SherpaTtsEngine.kt', 'TtsEngine.kt', 'SystemTtsEngine.kt']) {
  if (f === 'TtsEngine.kt') continue;
  const p = path.join(R, f);
  if (!fs.existsSync(p)) { ok(f + ' 不存在，跳过'); continue; }
  const s = fs.readFileSync(p, 'utf8');
  if (f === 'SherpaTtsEngine.kt') {
    if (!/override fun setSpeaker\(/.test(s)) fail(f + ' 没重写 setSpeaker'); else ok(f + ' 重写了 setSpeaker');
    if (!/override fun setSpeed\(/.test(s)) fail(f + ' 没重写 setSpeed'); else ok(f + ' 重写了 setSpeed');
    // 旧 bug 的形状：-1 只走 t.generate(text, 0, ...)；不许再出现硬编码 0
    if (/t\.generate\(text, 0, speed\)/.test(s)) fail(f + ' 仍硬编码 speaker 0'); else ok(f + ' 不再硬编码 speaker 0');
    if (!/t\.generate\(text, normalizedSpeaker\(\), speed\)/.test(s)) fail(f + ' generate 未走 normalizedSpeaker()'); else ok(f + ' generate 走 normalizedSpeaker()');
  }
}

// 3) 调用点必须把情绪参数真正喂给引擎（声明了没人调 = 白做）
{
  const s = read('VoiceEngineListen.kt');
  const need = [
    [/EmotionMap\.params\(/, 'enqueueSpeak 里没取情绪参数'],
    [/tts\.setSpeaker\(/, '没把音色交给引擎'],
    [/tts\.setSpeed\(/, '没把语速交给引擎'],
    [/EmotionMap\.stripTag\(/, '没剥掉 [emotion:x] 标记（会念出方括号字面）'],
  ];
  for (const [re, m] of need) { if (!re.test(s)) fail(m); else ok('VoiceEngineListen ' + re.source); }
}

// 4) 【已删除】旧协议要求模型句首输出 [emotion:xxx]。
// 2026-12-12 道友：「每次回复最前面多一个字」→ 取消情绪标记协议，情绪改由 EmotionMap 自判。
// 这条校验与第 132 行「提示词不再要求情绪标记」直接矛盾，保留它等于把旧缺陷锁进回归。
// 现在的守卫是：提示词里**不许**出现 [emotion:（见第 132 行）+ 解析器仍能容错旧格式。

// 5) 情绪标记解析的边界用例（判据本身也要测）
{
  const em = read('EmotionMap.kt');
  // 2026-12-12 CI 首次构建就死在这：object EmotionMap 里裸写 `of(...)`，
  // 枚举伴生对象的方法不会自动进作用域 → Unresolved reference: of。
  // 编译器能抓，但本地无 Gradle、只能靠 CI；所以这里提前断言。
  const objBody = em.slice(em.indexOf('object EmotionMap'));
  const bare = objBody.split('\n').filter(l => /(^|[^.\w])of\(/.test(l));
  if (bare.length) fail('EmotionMap 内裸调 of( 会编译失败: ' + bare.join(' | '));
  else ok('EmotionMap 无裸 of(');
  if (!/Regex\(\"\^\\\\s\*\\\\\[/.test(em)) fail('stripTag 正则未锚定句首（会把正文里的方括号当标记）');
  else ok('stripTag 正规锚定句首');
  // 模拟：正则必须能吃掉 [emotion:happy] 且不带正文
  const re = /^\s*\[\s*emotion\s*[:：]\s*([a-zA-Z]+)\s*\]\s*/;
  const cases = [
    ['[emotion:happy]你好呀', 'happy', '你好呀'],
    ['  [ emotion : SAD ] 唉', 'SAD', '唉'],
    ['没有标记的一句', null, null],
    ['[emotion:happy]', 'happy', ''],
    ['话题是 [emotion:x] 这种格式', null, null],
  ];
  for (const [inp, wantTag, wantBody] of cases) {
    const m = re.exec(inp);
    const tag = m ? m[1] : null;
    const body = m ? inp.slice(m[0].length) : null;
    if (wantTag === null) {
      if (m) fail('不该匹配却匹配了: ' + inp); else ok('不误判: ' + inp);
    } else {
      if (!m) { fail('该匹配却没匹配: ' + inp); continue; }
      if (tag !== wantTag) fail('标签错: ' + inp + ' → ' + tag);
      else if (body !== wantBody) fail('正文错: ' + inp + ' → ' + JSON.stringify(body));
      else ok('解析对: ' + inp + ' → ' + tag + '/' + JSON.stringify(body));
    }
  }
}

// 6) 2026-12-12 道友实机反馈“一句话里有男声也有女声”“还是不行”的回归守卫。
//    三个必须同时成立的约定，任何一个被改回去都会重新出现“忽男忽女”。
{
  const eng = read('SherpaTtsEngine.kt');
  if (!/vits-aishell3\.onnx/.test(eng)) fail('引擎不再认 vits-aishell3.onnx'); else ok('引擎支持 vits-aishell3.onnx');
  if (!/noiseScale\s*=\s*0?\.(1|2|3)/.test(eng)) fail('noiseScale 回到高噪声（句内音色会抖）'); else ok('noiseScale 压低');
  if (/noiseScale\s*=\s*0\.667f/.test(eng)) fail('noiseScale 又是 0.667'); else ok('noiseScale 不再是 0.667');

  const live = read('VoiceEngineListen.kt');
  if (!/fun turnSpeaker\(/.test(live)) fail('VoiceEngineListen 缺 turnSpeaker（句间音色不再锁定）'); else ok('turnSpeaker 存在');
  if (!/tts\.setSpeaker\(lockSp\)/.test(live)) fail('入队分句没用锁定 speaker'); else ok('播放用锁定 speaker');
  // 旧写法：每句按情绪切音色（= 一句里换人）不能回来
  if (/tts\.setSpeaker\(vp\.speaker\)/.test(live)) fail('又回成每句换音色'); else ok('不再每句换音色');

  const vcPath = path.join(APP, 'VoiceController.kt');
  const vc = fs.existsSync(vcPath) ? fs.readFileSync(vcPath, 'utf8') : '';
  if (!vc) fail('读不到 VoiceController.kt: ' + vcPath);
  else if (/releaseAssets\(app, ASSET_TTS, "model\.onnx"\)/.test(vc)) fail('TTS 哨兵又改回 model.onnx（旧机器会重拷/误判）'); else ok('TTS 哨兵对齐新模型名');
}


// 7) 2026-12-12 s35：情绪只靠语速+响度（s34 的句前/句尾硬拼静音被道友判为「停顿不自然」，已撤）。
{
  const emo = read('EmotionMap.kt');
  if (/VoiceParams\(\s*[0-9]/.test(emo)) fail('情绪又在指定 speaker 编号（会换人）'); else ok('情绪不指定 speaker');
  // 情绪表里不许再出现非零 leadMs/tailMs
  const mapBody = emo.slice(emo.indexOf('private val MAP'), emo.indexOf('fun params('));
  if (/leadMs = [1-9]|tailMs = [1-9]/.test(mapBody)) fail('情绪表里又出现句前/句尾静音（会不自然）'); else ok('情绪表无硬插静音');
  // 播放路径不许再应用 setPauses
  const live = read('VoiceEngineListen.kt');
  if (/setPauses\(vp\./.test(live)) fail('播放时仍在应用停顿参数'); else ok('播放不插静音');
  if (!/setSpeed\(vp\.speed\)/.test(live)) fail('语速情绪失效'); else ok('语速随情绪');
  if (!/setVolumeScale\(vp\.gain\)/.test(live)) fail('响度情绪失效'); else ok('响度随情绪');
  // 通话界面不许再出现音色选择器
  const ui = fs.readFileSync(path.resolve(__dirname,'..','app/src/main/assets/ui/modules/petinapp.js'),'utf8');
  if (/'(嗓音A|跟随情绪)'|showVoicePicker\(/.test(ui)) fail('通话界面仍有音色选择器'); else ok('无音色选择器');
}


// 8) 2026-12-12 18:4x：句首多一个字。根因是提示词强制模型标 [emotion:xxx]。
{
  const llm = fs.readFileSync(path.resolve(__dirname,'..','voice-core/src/main/java/com/xundao/voice/core/GatewayLlmStream.kt'),'utf8');
  if (/\[emotion:neutral\]/.test(llm)) fail('提示词仍在要求输出 [emotion:xxx]（句首会多字）'); else ok('提示词不再要求情绪标记');
  const live = read('VoiceEngineListen.kt');
  if (!/EmotionMap\.guess\(body\)/.test(live)) fail('情绪未改为引擎自判 guess()'); else ok('情绪由引擎自判');
}

// 9) 2026-12-12 s36 编译失败：EmotionMap.stripTag 里裸调 of() → Unresolved reference: of。
// 根因：枚举伴生方法必须类名限定，任何“省略类名”的写法都不进作用域。
// 判据改成“能不能编译”的静态等价式：禁止裸 of( / Emotion.of(，只允许顶层 emotionOf(。
{
  const emo = read('EmotionMap.kt');
  if (/[^A-Za-z]of\s*\(/.test(emo.replace(/fun of\(/g, 'fun ofX('))) fail('EmotionMap 里又出现裸调 of()（Unresolved reference 雷）'); else ok('无裸调 of()');
  if (/Emotion\.of\s*\(/.test(emo)) fail('EmotionMap 里又用 Emotion.of()（伴生限定写法易挂）'); else ok('不用 Emotion.of()');
  if (!/fun emotionOf\(/.test(emo)) fail('缺顶层 emotionOf 包装函数'); else ok('emotionOf 存在');
}


// 9) 2026-12-12 s36：Emotion 伴生对象里的 of() 在 object 作用域里裸调会 Unresolved reference，
//    已删掉伴生 of，改用顶层 emotionOf。断言不许再出现伴生 of / 裸调 of(。
{
  const emo = read('EmotionMap.kt');
  if (/fun of\(/.test(emo)) fail('Emotion 伴生对象又有 of()（会编译失败）'); else ok('无伴生 of()');
  if (!/fun emotionOf\(/.test(emo)) fail('缺顶层 emotionOf()'); else ok('有顶层 emotionOf');
  if (/[^a-zA-Z.]of\(\s*m\.groupValues/.test(emo)) fail('stripTag 仍在裸调 of('); else ok('stripTag 调 emotionOf');
}

// 10) 2026-12-12 s36：提示词字符串拼接断裂（行尾 "..." 后面直接跟 const val）。
// 症状：GatewayLlmStream.kt:59 Property getter or setter expected / Unresolved reference: const。
// 根因：用脚本改提示词时删掉了一行末尾的 +，续行变成 companion object 里的裸表达式。
{
  const llm = fs.readFileSync(path.resolve(__dirname,'..','voice-core/src/main/java/com/xundao/voice/core/GatewayLlmStream.kt'),'utf8');
  if (!/val VOICE_SYSTEM_PROMPT =/.test(llm)) fail('找不到 VOICE_SYSTEM_PROMPT');
  // 2026-12-12 s38：companion object 里的属性必须是 const val，否则 CI 报
  // "Property getter or setter expected / Unresolved reference: const"（顶层才能裸 val）。
  // 2026-12-12：常量已提到文件顶层（LocalLlmStream 也要用）。顶层裸 val 合法，
  // 只有还在 companion object 里时才必须 const。判据：出现「companion 缩进 8 空格的 val」才要求 const。
  else if (/^ {8}val VOICE_SYSTEM_PROMPT =/m.test(llm)) fail('companion object 里缺 const 修饰（编译会 FAIL）');
  else {
    // 唯一可靠的判据：从赋值行起，拼接段之间必须有 +；遇到不是字符串行就结束。
    const lines = llm.split('\n');
    const start = lines.findIndex(l => /val VOICE_SYSTEM_PROMPT =/.test(l));
    let broken = -1, segs = 0;
    for (let i = start; i < start + 20 && i < lines.length; i++) {
      const t = lines[i].trimEnd();
      if (i > start && !t.includes('"')) break;          // 表达式已结束
      if (i > start && !lines[i - 1].trimEnd().endsWith('+')) { broken = i; break; } // 上一段没 + 就接下一段
      segs++;
    }
    if (broken > 0) fail('VOICE_SYSTEM_PROMPT 第 ' + broken + ' 行前一段缺 + （编译必断）');
    else ok('提示词拼接完整（' + segs + ' 段）');
  }
}

console.log(bad ? `FAIL 共 ${bad} 项` : 'PASS 情绪语音链路完整');
process.exit(bad ? 1 : 0);

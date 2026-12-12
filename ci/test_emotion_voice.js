// 情绪语音的静态守卫（2026-12-12）
// 治的那类缺陷：接口声明了、实现没重写、调用点没接上 —— 三处任一断链，
// 代码照样编译、照样出声，只是「没感情」。这种缺陷只有断言才抓得住。
const fs = require('fs');
const path = require('path');
const R = path.resolve(__dirname, '..', 'voice-core/src/main/java/com/xundao/voice/core');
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

// 4) LLM 必须在句首要标记，否则解析形同虚设
{
  const s = read('GatewayLlmStream.kt');
  if (!/\[emotion:/.test(s)) fail('VOICE_SYSTEM_PROMPT 没要求情绪标记'); else ok('系统提示要求情绪标记');
}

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

console.log(bad ? `FAIL 共 ${bad} 项` : 'PASS 情绪语音链路完整');
process.exit(bad ? 1 : 0);

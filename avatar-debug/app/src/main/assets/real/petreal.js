/**
 * petreal.js — 真人形象内核（2.5D 照片精灵）
 * 依赖四张同尺寸透明底图：real_stand.webp / _blink / _talk1 / _talk2
 * 自带：呼吸下沉、轻摆、眨眼、说话口型（张嘴两档交叉淡入）。
 * 用法：
 *   const pet = createRealPet({ canvas, basePath: './real/' });
 *   await pet.load();
 *   pet.start();
 *   pet.setTalking(true); pet.blink(); pet.stop(); pet.resize();
 */
const FILES = ['real_stand.webp', 'real_stand_blink.webp', 'real_stand_talk1.webp', 'real_stand_talk2.webp'];

export function createRealPet(opt) {
  opt = opt || {};
  const canvas = opt.canvas;
  const basePath = opt.basePath || './real/';
  const ctx = canvas.getContext('2d');
  let imgs = null, W0 = 0, H0 = 0;
  let running = false, raf = null;
  let t0 = 0, last = 0;
  let talking = false;
  let nextBlinkAt = 0, blinkStart = -1;
  let dpr = 1, cw = 0, ch = 0;

  function resize() {
    dpr = Math.min(window.devicePixelRatio || 1, 2);
    cw = canvas.clientWidth || window.innerWidth;
    ch = canvas.clientHeight || window.innerHeight;
    canvas.width = Math.round(cw * dpr);
    canvas.height = Math.round(ch * dpr);
  }

  function load() {
    resize();
    const loadOne = (src) => new Promise((res, rej) => {
      const im = new Image();
      im.onload = () => res(im);
      im.onerror = () => rej(new Error('img load fail: ' + src));
      im.src = basePath + src;
    });
    return Promise.all(FILES.map(loadOne)).then((arr) => {
      imgs = { base: arr[0], blink: arr[1], talk1: arr[2], talk2: arr[3] };
      W0 = arr[0].naturalWidth; H0 = arr[0].naturalHeight;
      nextBlinkAt = performance.now() + 2500 + Math.random() * 2500;
      return { w: W0, h: H0 };
    });
  }

  function draw(now) {
    const t = (now - t0) / 1000;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, cw, ch);

    // —— 目标尺寸：占舞台高度 92%，宽度不溢出 ——
    let dh = ch * 0.92, dw = dh * W0 / H0;
    if (dw > cw * 0.94) { dw = cw * 0.94; dh = dw * H0 / W0; }
    const baseY = ch - 10;                       // 脚底（底边留一点）
    const cx = cw / 2;

    // 地面软阴影
    ctx.save();
    ctx.globalAlpha = 0.55;
    const sg = ctx.createRadialGradient(cx, baseY - 2, 0, cx, baseY - 2, dw * 0.42);
    sg.addColorStop(0, 'rgba(0,0,0,0.55)');
    sg.addColorStop(0.6, 'rgba(0,0,0,0.28)');
    sg.addColorStop(1, 'rgba(0,0,0,0)');
    ctx.fillStyle = sg;
    ctx.beginPath();
    ctx.ellipse(cx, baseY - 2, dw * 0.42, Math.max(10, dh * 0.014), 0, 0, Math.PI * 2);
    ctx.fill();
    ctx.restore();

    // —— 变换：呼吸 + 轻摆（绕脚底）——
    const breathe = Math.sin(t * 1.45);
    const sway = Math.sin(t * 0.52) * 0.0042;
    const shift = Math.sin(t * 0.33) * 0.0035 * dw;
    const talkBob = talking ? Math.sin(t * 9.5) * 0.0012 * dh : 0;

    ctx.save();
    ctx.translate(cx + shift, baseY + talkBob);
    ctx.rotate(sway);
    ctx.scale(1 + breathe * 0.0016, 1 + breathe * 0.0042);
    ctx.translate(-cx, -baseY);
    // 图片画在 (cx-dw/2, baseY-dh)
    const dx = cx - dw / 2, dy = baseY - dh;

    // 1) 基础帧
    ctx.drawImage(imgs.base, dx, dy, dw, dh);

    // 2) 眨眼：120ms 直方曲线（快闭 → 停 → 缓开）
    if (blinkStart < 0 && now >= nextBlinkAt) { blinkStart = now; }
    if (blinkStart >= 0) {
      const bt = now - blinkStart;
      const DUR = 130;
      if (bt >= DUR) { blinkStart = -1; nextBlinkAt = now + 2400 + Math.random() * 4200; }
      else {
        let a;
        if (bt < 28) a = bt / 28;
        else if (bt < 88) a = 1;
        else a = Math.max(0, 1 - (bt - 88) / 42);
        ctx.globalAlpha = a;
        ctx.drawImage(imgs.blink, dx, dy, dw, dh);
        ctx.globalAlpha = 1;
      }
    }

    // 3) 说话口型：两档叠化
    if (talking) {
      const v = 0.5 + 0.30 * Math.sin(t * 11.3) + 0.18 * Math.sin(t * 17.1 + 0.7);
      const lip = Math.max(0, Math.min(1, v));
      const a1 = Math.max(0, Math.min(1, (lip - 0.12) / 0.38));
      const a2 = Math.max(0, Math.min(1, (lip - 0.58) / 0.34));
      if (a1 > 0.02) { ctx.globalAlpha = a1; ctx.drawImage(imgs.talk1, dx, dy, dw, dh); ctx.globalAlpha = 1; }
      if (a2 > 0.02) { ctx.globalAlpha = a2; ctx.drawImage(imgs.talk2, dx, dy, dw, dh); ctx.globalAlpha = 1; }
    }
    ctx.restore();
  }

  function tick(now) {
    if (!running) return;
    raf = requestAnimationFrame(tick);
    // 限 30fps，和 3D 桌宠一致
    if (last && now - last < 32) return;
    last = now;
    draw(now);
  }

  function start() {
    if (running || !imgs) return;
    running = true; t0 = performance.now() - 1000; last = 0;
    raf = requestAnimationFrame(tick);
  }
  function stop() {
    running = false;
    if (raf) { cancelAnimationFrame(raf); raf = null; }
  }

  return {
    load, start, stop, resize,
    setTalking(v) { talking = !!v; },
    blink() { blinkStart = performance.now(); nextBlinkAt = blinkStart + 2600; },
    get ready() { return !!imgs; },
  };
}

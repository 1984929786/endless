package com.xundao.yongwuzhijing

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader

/**
 * 2026-12-21 S100：太极八卦悬浮球（系统浮层）。
 * - 球窗（60dp，可拖动/轻点）：orbfloat.html 跑原来的 orb.js。
 * - 点球 → 5 秒粒子转场（全屏特效层 float.html，**只在转场这 5 秒存在**，转完立刻移除，不挡触摸）
 *   → 3D 虚拟人物（petfloat.html，132×198 独立小窗，**可拖动**，轻点挂断）。
 * - 全屏特效层只在「粒子转场」和「未通话时的操作涟漪」出现，平时不存在 → 不会拦别的 App 触摸。
 * - 窗口类型：有悬浮窗权限用 TYPE_APPLICATION_OVERLAY；否则退无障碍 overlay。
 */
object FloatOverlay {
    @JvmField var wm: WindowManager? = null
    private var winCtx: Context? = null
    private var winType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private var appCtx: Context? = null
    private var loader: WebViewAssetLoader? = null
    private val main = Handler(Looper.getMainLooper())

    // 球（小窗）
    private var orb: WebView? = null
    private var orbLp: WindowManager.LayoutParams? = null
    private var orbReady = false
    private val orbPending = ArrayList<String>()
    @JvmField var px = -1
    @JvmField var py = -1
    @JvmField var ballSize = 0

    // 特效层（全屏、临时）
    private var fx: WebView? = null
    private var fxReady = false
    private val fxPending = ArrayList<String>()
    private var fxRemoveEvt: Runnable? = null

    // 人物（小窗、可拖）
    private var pet: WebView? = null
    private var petLp: WindowManager.LayoutParams? = null
    private var petReady = false
    private var petLoaded = false
    private var burstFinished = false
    private val petPending = ArrayList<String>()
    private var petX = -1
    private var petY = -1
    private var petW = 0
    private var petH = 0

    // 触摸
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var moved = false
    private var slop = 0f

    @Volatile private var running = false
    @Volatile private var inCall = false
    @JvmField var voiceState = ""

    fun isRunning(): Boolean = running

    fun setOwnForeground(v: Boolean) {
        // 废弃（S97 起浮层球在所有 App 显示）
    }

    fun startIfNeeded(c: Context) {
        if (!running) start(c)
    }

    fun startIfPermitted(c: Context) {
        if (running) return
        val app = c.applicationContext
        val can = try {
            android.provider.Settings.canDrawOverlays(app)
        } catch (_: Throwable) {
            false
        }
        if (can) start(app) else {
            val hs = HandService.instance
            if (hs != null) start(hs)
        }
    }

    private fun dm(): android.util.DisplayMetrics {
        val c = winCtx ?: appCtx
        if (c != null) return c.resources.displayMetrics
        return dmOrEmpty()
    }
    private fun dmOrEmpty(): android.util.DisplayMetrics = appCtx?.resources?.displayMetrics ?: android.util.DisplayMetrics()

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWebView(c: Context): WebView {
        val w = WebView(c)
        w.setBackgroundColor(0x00000000)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.allowFileAccess = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        return w
    }

    private fun intercept(request: WebResourceRequest?): WebResourceResponse? {
        val u = request?.url ?: return null
        return try {
            loader?.shouldInterceptRequest(u)
        } catch (_: Throwable) {
            null
        }
    }

    private class Bridge {
        @JavascriptInterface
        fun burstDone() {
            main.post { onBurstDone() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun start(c: Context) {
        val app = c.applicationContext
        main.post {
            if (running) return@post
            try {
                appCtx = app
                val canOverlay = try {
                    android.provider.Settings.canDrawOverlays(app)
                } catch (_: Throwable) {
                    false
                }
                winType = if (canOverlay) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                winCtx = if (canOverlay) app else c
                wm = winCtx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                loader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(app))
                    .build()
                val d = app.resources.displayMetrics.density
                val size = (60 * d).toInt()
                ballSize = size
                slop = 8 * d
                val prefs = app.getSharedPreferences("float", Context.MODE_PRIVATE)
                px = prefs.getInt("x", app.resources.displayMetrics.widthPixels - size - (8 * d).toInt())
                py = prefs.getInt("y", (app.resources.displayMetrics.heightPixels * 0.42).toInt())
                px = px.coerceIn(0, (app.resources.displayMetrics.widthPixels - size).coerceAtLeast(0))
                py = py.coerceIn(0, (app.resources.displayMetrics.heightPixels - size).coerceAtLeast(0))

                // 球窗
                val ow = makeWebView(winCtx ?: c)
                ow.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? = intercept(request)
                    override fun onPageFinished(view: WebView?, url: String?) {
                        orbReady = true
                        flushOrb()
                    }
                }
                ow.setOnTouchListener { _, ev ->
                    val lp = orbLp
                    val w = wm
                    if (lp != null && w != null && orb != null) {
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = ev.rawX
                                downY = ev.rawY
                                startX = lp.x
                                startY = lp.y
                                dragging = true
                                moved = false
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (dragging) {
                                    val dx = ev.rawX - downX
                                    val dy = ev.rawY - downY
                                    if (!moved && (dx * dx + dy * dy) > slop * slop) moved = true
                                    if (moved) {
                                        px = startX + dx.toInt()
                                        py = startY + dy.toInt()
                                        lp.x = px
                                        lp.y = py
                                        try {
                                            w.updateViewLayout(ow, lp)
                                        } catch (_: Throwable) {
                                        }
                                    }
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                dragging = false
                                if (!moved && ev.actionMasked == MotionEvent.ACTION_UP) {
                                    toggleCall()
                                } else {
                                    savePos()
                                }
                            }
                        }
                    }
                    true
                }
                val blp = WindowManager.LayoutParams(
                    size, size, winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                blp.gravity = Gravity.TOP or Gravity.START
                blp.x = px
                blp.y = py
                wm?.addView(ow, blp)
                orb = ow
                orbLp = blp
                ow.loadUrl("https://appassets.androidplatform.net/assets/ui/orbfloat.html")

                // S104：浮层就绪 4 秒后空闲预加载人物（不占转场时间，也不挡触摸）
                main.postDelayed({
                    try { if (running && pet == null) { petRectFromBall(); ensurePet() } } catch (_: Throwable) {}
                }, 4000)

                VoiceController.onOverlayState = { st -> onVoiceState(st) }
                VoiceController.onOverlayHangup = { exitCall() }
                running = true
                try { Diag.step(app, "浮层已加入（球 " + size + "px type=" + winType + "）") } catch (_: Throwable) {}
            } catch (t: Throwable) {
                running = false
                try { Diag.step(app, "浮层启动失败: " + (t.message ?: t.javaClass.simpleName)) } catch (_: Throwable) {}
            }
        }
    }

    fun stop() {
        main.post {
            running = false
            inCall = false
            VoiceController.onOverlayState = null
            VoiceController.onOverlayHangup = null
            try { orb?.let { wm?.removeView(it); it.destroy() } } catch (_: Throwable) {}
            try { pet?.let { wm?.removeView(it); it.destroy() } } catch (_: Throwable) {}
            try { fx?.let { wm?.removeView(it); it.destroy() } } catch (_: Throwable) {}
            orb = null
            pet = null
            fx = null
            orbReady = false
            petReady = false
            fxReady = false
            orbPending.clear()
            petPending.clear()
            fxPending.clear()
        }
    }

    private fun orbJs(code: String) {
        main.post {
            if (!orbReady) {
                orbPending.add(code)
                return@post
            }
            try { orb?.evaluateJavascript(code, null) } catch (_: Throwable) {}
        }
    }

    private fun flushOrb() {
        val w = orb ?: return
        val it = orbPending.iterator()
        while (it.hasNext()) {
            try { w.evaluateJavascript(it.next(), null) } catch (_: Throwable) {}
            it.remove()
        }
    }

    // ===== 全屏特效层（只在转场 / 操作涟漪时短暂存在） =====
    private fun ensureFx() {
        main.post {
            if (fx != null) {
                cancelFxRemove()
                return@post
            }
            val c = winCtx ?: return@post
            try {
                val w = makeWebView(c)
                w.addJavascriptInterface(Bridge(), "FfNative")
                w.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? = intercept(request)
                    override fun onPageFinished(view: WebView?, url: String?) {
                        fxReady = true
                        flushFx()
                    }
                }
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                )
                lp.gravity = Gravity.TOP or Gravity.START
                wm?.addView(w, lp)
                fx = w
                fxReady = false
                fxPending.clear()
                w.loadUrl("https://appassets.androidplatform.net/assets/ui/float.html")
            } catch (_: Throwable) {
            }
        }
    }

    private fun removeFx() {
        main.post {
            cancelFxRemove()
            try { fx?.let { wm?.removeView(it); it.destroy() } } catch (_: Throwable) {}
            fx = null
            fxReady = false
            fxPending.clear()
        }
    }

    private fun cancelFxRemove() {
        fxRemoveEvt?.let { main.removeCallbacks(it) }
        fxRemoveEvt = null
    }

    private fun scheduleFxRemove(ms: Long) {
        cancelFxRemove()
        val r = Runnable { if (!inCall) removeFx() }
        fxRemoveEvt = r
        main.postDelayed(r, ms)
    }

    private fun fxJs(code: String) {
        main.post {
            if (!fxReady) {
                fxPending.add(code)
                return@post
            }
            try { fx?.evaluateJavascript(code, null) } catch (_: Throwable) {}
        }
    }

    private fun flushFx() {
        val w = fx ?: return
        val it = fxPending.iterator()
        while (it.hasNext()) {
            try { w.evaluateJavascript(it.next(), null) } catch (_: Throwable) {}
            it.remove()
        }
    }

    // ===== 3D 人物小窗（可拖，轻点挂断） =====
    // 2026-12-22 S102：原来转场 5 秒结束后才 new WebView 加载 petfloat + 15MB VRM，
    // 实机有约 4 秒空白（道友说的「黑暗」）。改为 beginCall 就提前建好小窗、
    // 藏在全屏粒子层下面预热（FLAG_NOT_TOUCHABLE），转场一结束直接揭开。
    private fun petRectFromBall() {
        val m = dm()
        val d = if (m.density > 0f) m.density else 3f
        petW = (132 * d).toInt()
        petH = (198 * d).toInt()
        val cx = px + ballSize / 2f
        val cy = py + ballSize / 2f
        petX = (cx - petW / 2f).toInt().coerceIn(0, (m.widthPixels - petW).coerceAtLeast(0))
        petY = (cy - petH / 2f).toInt().coerceIn(0, (m.heightPixels - petH).coerceAtLeast(0))
    }

    // S104：人物改为浮层启动后空闲预加载一次（只 load 不渲染，透明窗口不挡触摸）；
    // 转场时不再加载 15MB VRM，避免跟粒子动画抢 CPU/GPU；挂断只 hide 不销毁，下次秒开。
    private fun ensurePet() {
        main.post {
            val c = winCtx ?: return@post
            if (pet != null) return@post
            try {
                val w = makeWebView(c)
                w.alpha = 0f
                w.addJavascriptInterface(object {
                    @JavascriptInterface
                    fun ready() {
                        main.post {
                            petLoaded = true
                            if (burstFinished && inCall) petJs("window.__pf&&window.__pf.show()")
                        }
                    }
                }, "PfNative")
                w.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? = intercept(request)
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!running) { removePet(); return }
                        petReady = true
                        flushPet()
                        petJs("window.__pf&&window.__pf.begin()")
                        if (inCall && voiceState.isNotEmpty()) petJs("window.__pf&&window.__pf.state(" + org.json.JSONObject.quote(voiceState) + ")")
                    }
                }
                w.setOnTouchListener { _, ev ->
                    val lp = petLp
                    val wm2 = wm
                    if (lp != null && wm2 != null && pet != null) {
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = ev.rawX
                                downY = ev.rawY
                                startX = lp.x
                                startY = lp.y
                                dragging = true
                                moved = false
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (dragging) {
                                    val dx = ev.rawX - downX
                                    val dy = ev.rawY - downY
                                    if (!moved && (dx * dx + dy * dy) > slop * slop) moved = true
                                    if (moved) {
                                        val m = dm()
                                        petX = (startX + dx.toInt()).coerceIn(0, (m.widthPixels - petW).coerceAtLeast(0))
                                        petY = (startY + dy.toInt()).coerceIn(0, (m.heightPixels - petH).coerceAtLeast(0))
                                        lp.x = petX
                                        lp.y = petY
                                        try { wm2.updateViewLayout(w, lp) } catch (_: Throwable) {}
                                    }
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                dragging = false
                                // 轻点人物 = 挂断通话；拖动 = 只移动
                                if (!moved && ev.actionMasked == MotionEvent.ACTION_UP) {
                                    exitCall()
                                }
                            }
                        }
                    }
                    true
                }
                val lp = WindowManager.LayoutParams(
                    petW, petH, winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                lp.gravity = Gravity.TOP or Gravity.START
                lp.x = petX
                lp.y = petY
                wm?.addView(w, lp)
                pet = w
                petLp = lp
                petReady = false
                petPending.clear()
                w.loadUrl("https://appassets.androidplatform.net/assets/ui/petfloat.html")
            } catch (_: Throwable) {
            }
        }
    }

    /** 转场结束：揭开预热好的人物小窗（去掉 NOT_TOUCHABLE，淡入） */
    private fun revealPet() {
        main.post {
            val w = pet ?: return@post
            val lp = petLp ?: return@post
            try { w.alpha = 1f } catch (_: Throwable) {}
            try {
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                wm?.updateViewLayout(w, lp)
            } catch (_: Throwable) {}
            if (petLoaded) petJs("window.__pf&&window.__pf.show()")
        }
    }

    /** 挂断：不销毁 WebView（下次通话秒开），只隐藏 + 停渲染并禁止触摸 */
    private fun hidePet() {
        main.post {
            val w = pet ?: return@post
            val lp = petLp ?: return@post
            petJs("window.__pf&&window.__pf.hide()")
            try { w.alpha = 0f } catch (_: Throwable) {}
            try {
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                wm?.updateViewLayout(w, lp)
            } catch (_: Throwable) {}
        }
    }

    private fun placePet() {
        main.post {
            val w = pet ?: return@post
            val lp = petLp ?: return@post
            lp.x = petX; lp.y = petY
            try { wm?.updateViewLayout(w, lp) } catch (_: Throwable) {}
        }
    }

    private fun removePet() {
        main.post {
            try { pet?.let { wm?.removeView(it); it.destroy() } } catch (_: Throwable) {}
            pet = null
            petReady = false
            petLoaded = false
            petPending.clear()
        }
    }

    private fun petJs(code: String) {
        main.post {
            if (!petReady) {
                petPending.add(code)
                return@post
            }
            try { pet?.evaluateJavascript(code, null) } catch (_: Throwable) {}
        }
    }

    private fun flushPet() {
        val w = pet ?: return
        val it = petPending.iterator()
        while (it.hasNext()) {
            try { w.evaluateJavascript(it.next(), null) } catch (_: Throwable) {}
            it.remove()
        }
    }

    // ===== 球 / 人物 / 通话 切换 =====
    private fun hideOrb() {
        main.post {
            val o = orb ?: return@post
            try {
                o.visibility = View.GONE
                val lp = orbLp ?: return@post
                lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                wm?.updateViewLayout(o, lp)
            } catch (_: Throwable) {}
        }
    }

    private fun showOrb() {
        main.post {
            val o = orb ?: return@post
            try {
                o.visibility = View.VISIBLE
                val lp = orbLp ?: return@post
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                wm?.updateViewLayout(o, lp)
            } catch (_: Throwable) {}
        }
    }

    private fun onBurstDone() {
        main.post {
            if (!inCall) {
                removeFx()
                return@post
            }
            removeFx()
            burstFinished = true
            revealPet()
        }
    }

    fun toggleCall() {
        if (inCall) {
            exitCall()
            return
        }
        val c = appCtx ?: return
        if (c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            launchCall()
            return
        }
        beginCall()
    }

    private fun beginCall() {
        val c = appCtx ?: return
        inCall = true
        burstFinished = false
        hideOrb()
        val d = dm().density.let { if (it > 0f) it else 3f }
        petRectFromBall()
        placePet()
        ensurePet()
        ensureFx()
        val cx = px + ballSize / 2f
        val cy = py + ballSize / 2f
        // 2026-12-21 S101：WebView 的 CSS 像素 = 物理像素 / density，之前直接传物理像素，
        // 目标落在画布外（屏 1080 物理 / 360 CSS）→ 粒子全部飞屏幕外看不到。这里换算成 CSS 像素。
        val k = if (d > 0f) d else 3f
        fxJs("window.__fx&&window.__fx.play(" + (cx / k) + "," + (cy / k) + "," +
            ((petX + petW / 2f) / k) + "," + ((petY + petH / 2f) / k) + "," +
            (petW / k) + "," + (petH / k) + ")")
        try { VoiceController.start(c) } catch (_: Throwable) {}
    }

    fun exitCall() {
        if (!inCall && pet == null) return
        inCall = false
        try { VoiceController.stop() } catch (_: Throwable) {}
        hidePet()
        removeFx()
        showOrb()
    }

    fun onVoiceState(s: String) {
        main.post {
            voiceState = s
            orbJs("try{window.__ovSetState&&window.__ovSetState(" + org.json.JSONObject.quote(s) + ")}catch(e){}")
            if (inCall) petJs("window.__pf&&window.__pf.state(" + org.json.JSONObject.quote(s) + ")")
        }
    }

    /** 模型调 phone_* 时给反馈：通话中显示在人物小窗状态条；非通话时全屏特效层短暂出现 */
    fun act(kind: String, x: Float = 0f, y: Float = 0f, x2: Float = 0f, y2: Float = 0f, text: String = "") {
        if (inCall) {
            petJs("window.__pf&&window.__pf.act(" + org.json.JSONObject.quote(kind) + "," + org.json.JSONObject.quote(text) + ")")
            return
        }
        ensureFx()
        // S101：同样把物理像素换成 CSS 像素（涟漪才画在手指点的位置）
        val kk = dm().density.let { if (it > 0f) it else 3f }
        val code = "window.__fx&&window.__fx.act(" + org.json.JSONObject.quote(kind) + "," +
            (x / kk) + "," + (y / kk) + "," + (x2 / kk) + "," + (y2 / kk) + "," + org.json.JSONObject.quote(text) + ")"
        fxJs(code)
        scheduleFxRemove(2200)
    }

    fun savePos() {
        val c = appCtx ?: return
        try {
            c.getSharedPreferences("float", Context.MODE_PRIVATE).edit().putInt("x", px).putInt("y", py).apply()
        } catch (_: Throwable) {}
    }

    fun launchCall() {
        val c = appCtx ?: return
        try {
            val i = Intent(c, MainActivity::class.java)
            i.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            i.putExtra("orb_tap", true)
            c.startActivity(i)
        } catch (_: Throwable) {}
    }
}

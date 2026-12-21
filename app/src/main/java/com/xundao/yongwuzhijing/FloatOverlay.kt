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
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader

/**
 * 2026-12-21 S95：太极八卦悬浮球（系统浮层）—— 直接用原来的 orb.js 画球。
 * - 球窗口：小 WebView 加载 assets/ui/orbfloat.html（里面跑的就是 orb.js，同造型/同配色/同状态色）；
 *   拖动/轻点由原生 OnTouchListener 接（拖窗口、轻点=进/出语音通话）。
 * - 特效层：全屏透明 WebView（不可触摸，穿透），跑 assets/ui/float.html：粒子炸开 + 3D 人物 + 操作可视化。
 * - 无障碍在线时 App 内 #orb 隐藏（见 orb.js），全系统只这一颗球。
 * 圈层 = TYPE_ACCESSIBILITY_OVERLAY，需要 AccessibilityService 自己的 Context 才有 token。
 */
object FloatOverlay {
    @JvmField var wm: WindowManager? = null
    private var orb: WebView? = null
    @JvmField var ballLp: WindowManager.LayoutParams? = null
    private var wv: WebView? = null
    private var appCtx: Context? = null
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @JvmField var px = -1
    @JvmField var py = -1
    @JvmField var ballSize = 0
    @JvmField var voiceState = ""
    private var pageReady = false
    private val pendingJs = ArrayList<String>()
    @Volatile private var inCall = false
    @JvmField var ownFg = false
    private var orbReady = false
    private var orbPendingJs = ArrayList<String>()
    /** S97：窗口类型——有悬浮窗权限用 TYPE_APPLICATION_OVERLAY（不需要无障碍）；否则退用无障碍 overlay。 */
    private var winType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    // 拖动状态
    private var downX = 0f
    private var downY = 0f
    private var startLpX = 0
    private var startLpY = 0
    private var dragging = false
    private var moved = false
    private var slop = 0f

    fun isRunning(): Boolean = running

    /** S96 的“本 App 前台隐藏”已废弃（S97：浮层球用悬浮窗权限，在所有 App（含本 App）都显示，App 内 #orb 隐藏）。 */
    fun setOwnForeground(v: Boolean) {
        // no-op
    }

    fun startIfNeeded(c: Context) {
        if (!running) start(c)
    }

    /** 悬浮窗权限给了就能直接起（不用无障碍）；没给但无障碍开着也能起。 */
    fun startIfPermitted(c: Context) {
        if (running) return
        val app = c.applicationContext
        val can = try {
            android.provider.Settings.canDrawOverlays(app)
        } catch (_: Throwable) {
            false
        }
        if (can) {
            start(app)
        } else {
            val hs = HandService.instance
            if (hs != null) start(hs)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun start(c: Context) {
        val app = c.applicationContext
        main.post {
            if (running) return@post
            try {
                appCtx = app
                // S97：有悬浮窗权限 → TYPE_APPLICATION_OVERLAY（app context 即可、无需无障碍）；
                // 否则只有在无障碍服务里才能用 TYPE_ACCESSIBILITY_OVERLAY（必须用服务自己的 context）
                val canOverlay = try {
                    android.provider.Settings.canDrawOverlays(app)
                } catch (_: Throwable) {
                    false
                }
                winType = if (canOverlay) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                val winCtx: Context = if (canOverlay) app else c
                wm = winCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val dm = app.resources.displayMetrics
                val d = dm.density
                val size = (60 * d).toInt()
                ballSize = size
                slop = 8 * d
                val prefs = app.getSharedPreferences("float", Context.MODE_PRIVATE)
                px = prefs.getInt("x", dm.widthPixels - size - (8 * d).toInt())
                py = prefs.getInt("y", (dm.heightPixels * 0.42).toInt())
                px = px.coerceIn(0, (dm.widthPixels - size).coerceAtLeast(0))
                py = py.coerceIn(0, (dm.heightPixels - size).coerceAtLeast(0))

                val loader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(app))
                    .build()

                // 1) 太极球小窗（原来的 orb.js 浮层版，可触摸）
                val ow = WebView(c)
                ow.setBackgroundColor(0x00000000)
                ow.settings.javaScriptEnabled = true
                ow.settings.domStorageEnabled = true
                ow.settings.allowFileAccess = true
                ow.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                ow.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url ?: return null
                        return try {
                            loader.shouldInterceptRequest(u)
                        } catch (_: Throwable) {
                            null
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        orbReady = true
                        flushOrbJs()
                    }
                }
                ow.setOnTouchListener { _, ev ->
                    val lp = ballLp
                    val w = wm
                    if (lp != null && w != null) {
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = ev.rawX
                                downY = ev.rawY
                                startLpX = lp.x
                                startLpY = lp.y
                                dragging = true
                                moved = false
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (dragging) {
                                    val dx = ev.rawX - downX
                                    val dy = ev.rawY - downY
                                    if (!moved && (dx * dx + dy * dy) > slop * slop) moved = true
                                    if (moved) {
                                        px = startLpX + dx.toInt()
                                        py = startLpY + dy.toInt()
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
                    size, size,
                    winType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                blp.gravity = Gravity.TOP or Gravity.START
                blp.x = px
                blp.y = py
                wm?.addView(ow, blp)
                orb = ow
                ballLp = blp
                ow.loadUrl("https://appassets.androidplatform.net/assets/ui/orbfloat.html")

                // 2) 特效层（全屏、不可触摸、透明 WebView）
                try {
                    val w = WebView(c)
                    w.setBackgroundColor(0x00000000)
                    w.settings.javaScriptEnabled = true
                    w.settings.domStorageEnabled = true
                    w.settings.allowFileAccess = true
                    w.settings.mediaPlaybackRequiresUserGesture = false
                    w.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    w.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url ?: return null
                            return try {
                                loader.shouldInterceptRequest(u)
                            } catch (_: Throwable) {
                                null
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            pageReady = true
                            flushJs()
                        }
                    }
                    val flp = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        winType,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT
                    )
                    flp.gravity = Gravity.TOP or Gravity.START
                    wm?.addView(w, flp)
                    w.loadUrl("https://appassets.androidplatform.net/assets/ui/float.html")
                    wv = w
                } catch (t: Throwable) {
                    try { Diag.step(app, "浮层 WebView 失败: " + (t.message ?: t.javaClass.simpleName)) } catch (_: Throwable) {}
                }

                // 3) 语音状态 → 浮层人物/球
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
            try {
                orb?.let { wm?.removeView(it); it.destroy() }
            } catch (_: Throwable) {
            }
            try {
                wv?.let { wm?.removeView(it); it.destroy() }
            } catch (_: Throwable) {
            }
            orb = null
            wv = null
            pageReady = false
            orbReady = false
            pendingJs.clear()
            orbPendingJs.clear()
        }
    }

    private fun flushJs() {
        val w = wv ?: return
        val it = pendingJs.iterator()
        while (it.hasNext()) {
            val code = it.next()
            try {
                w.evaluateJavascript(code, null)
            } catch (_: Throwable) {
            }
            it.remove()
        }
    }

    private fun flushOrbJs() {
        val w = orb ?: return
        val it = orbPendingJs.iterator()
        while (it.hasNext()) {
            val code = it.next()
            try {
                w.evaluateJavascript(code, null)
            } catch (_: Throwable) {
            }
            it.remove()
        }
    }

    private fun js(code: String) {
        main.post {
            if (!pageReady) {
                pendingJs.add(code)
                return@post
            }
            try {
                wv?.evaluateJavascript(code, null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun orbJs(code: String) {
        main.post {
            if (!orbReady) {
                orbPendingJs.add(code)
                return@post
            }
            try {
                orb?.evaluateJavascript(code, null)
            } catch (_: Throwable) {
            }
        }
    }

    /** 模型调 phone_* 时画出来：tap / swipe / type / key / tree / deny */
    fun act(kind: String, x: Float = 0f, y: Float = 0f, x2: Float = 0f, y2: Float = 0f, text: String = "") {
        val code = "window.__fl&&window.__fl.act(" + org.json.JSONObject.quote(kind) + "," +
            x + "," + y + "," + x2 + "," + y2 + "," + org.json.JSONObject.quote(text) + ")"
        js(code)
    }

    fun onVoiceState(s: String) {
        main.post {
            voiceState = s
            orbJs("try{window.__ovSetState&&window.__ovSetState(" + org.json.JSONObject.quote(s) + ")}catch(e){}")
            val code = "window.__fl&&window.__fl.state(" + org.json.JSONObject.quote(s) + ")"
            if (pageReady) {
                try {
                    wv?.evaluateJavascript(code, null)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun savePos() {
        val c = appCtx ?: return
        try {
            c.getSharedPreferences("float", Context.MODE_PRIVATE).edit().putInt("x", px).putInt("y", py).apply()
        } catch (_: Throwable) {
        }
    }

    /** 麦克风权限没给时：拉主界面走原流程（弹权限）。 */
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
        } catch (_: Throwable) {
        }
    }

    /** 点球：进/出语音通话（照旧：变 3D 人物 + 通话）。 */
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
        inCall = true
        val cx = px + ballSize / 2f
        val cy = py + ballSize / 2f
        js("window.__fl&&window.__fl.enter(" + cx + "," + cy + ")")
        try {
            VoiceController.start(c)
        } catch (_: Throwable) {
        }
    }

    fun exitCall() {
        if (!inCall) return
        inCall = false
        try {
            VoiceController.stop()
        } catch (_: Throwable) {
        }
        js("window.__fl&&window.__fl.exit()")
    }
}

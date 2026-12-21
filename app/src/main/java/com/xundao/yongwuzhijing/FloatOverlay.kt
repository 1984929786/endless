package com.xundao.yongwuzhijing

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import kotlin.math.cos
import kotlin.math.sin

/**
 * 2026-12-21 S91：太极八卦悬浮球（系统浮层）。
 * - 圈层 = TYPE_ACCESSIBILITY_OVERLAY（无障碍开着就有，不额外要权限）：常驻所有 App 上面。
 * - 小窗：太极球（原生 Canvas 画），可拖可点；点一下 = 照旧变虚拟人物进语音通话（在同一浮层里）。
 * - 全屏透明 WebView（不可触摸，触摸穿透）：跑 assets/ui/float.html —— 粒子炸开 + 3D 人物
 *   （复用 pet3d.js 的 VRM 资源与动作）+ 操作可视化（落点涟漪/滑动轨迹/状态条）。
 * 原 App 内那套点球→人物→通话流程完全不变；这里是同一套东西浮在系统层上。
 */
object FloatOverlay {
    @JvmField var wm: WindowManager? = null
    private var ball: BallView? = null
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
    /** 2026-12-21 S93：本 App 在前台时隐藏浮层球——App 里本来就有那颗球，不能出现两个。 */
    @JvmField var ownFg = false
    private var assetLoader: WebViewAssetLoader? = null

    fun isRunning(): Boolean = running

    /** S93：前台切到本 App 就藏浮层球，切到别的 App 就显示。 */
    fun setOwnForeground(v: Boolean) {
        main.post {
            if (ownFg == v) return@post
            ownFg = v
            applyBallVisibility()
        }
    }

    private fun applyBallVisibility() {
        val b = ball ?: return
        try {
            b.visibility = if (ownFg) View.GONE else View.VISIBLE
            val lp = ballLp ?: return
            if (ownFg) lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            wm?.updateViewLayout(b, lp)
        } catch (_: Throwable) {
        }
    }

    /** 2026-12-21 修：实机“API 模型能操作但看不到球”→ 之前用 applicationContext 的 WindowManager 加 TYPE_ACCESSIBILITY_OVERLAY，
     *  没有无障碍服务 token → addView 直接抛异常被 catch 吞掉。现在必须用 AccessibilityService 自己的 Context。 */
    fun startIfNeeded(c: Context) {
        if (!running) start(c)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun start(c: Context) {
        val app = c.applicationContext
        main.post {
            if (running) return@post
            try {
                appCtx = app
                // 关键：WindowManager 必须拿服务自己的，不能拿 applicationContext 的（没 token）
                wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val dm = app.resources.displayMetrics
                val d = dm.density
                val size = (84 * d).toInt()
                ballSize = size
                val prefs = app.getSharedPreferences("float", Context.MODE_PRIVATE)
                px = prefs.getInt("x", dm.widthPixels - size - (6 * d).toInt())
                py = prefs.getInt("y", (dm.heightPixels * 0.42).toInt())
                px = px.coerceIn(0, (dm.widthPixels - size).coerceAtLeast(0))
                py = py.coerceIn(0, (dm.heightPixels - size).coerceAtLeast(0))

                // 1) 太极球小窗（可触摸）—— 先加它，保证 WebView 出问题也能看到球
                val b = BallView(c)
                val blp = WindowManager.LayoutParams(
                    size, size,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                )
                blp.gravity = Gravity.TOP or Gravity.START
                blp.x = px
                blp.y = py
                wm?.addView(b, blp)
                ball = b
                ballLp = blp
                applyBallVisibility()

                // 2) 特效层（全屏、不可触摸、透明 WebView）
                try {
                    val loader = WebViewAssetLoader.Builder()
                        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(app))
                        .build()
                    assetLoader = loader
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
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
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
                try { Diag.step(app, "浮层已加入（球 " + size + "px）") } catch (_: Throwable) {}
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
                ball?.let { wm?.removeView(it) }
            } catch (_: Throwable) {
            }
            try {
                wv?.let { wm?.removeView(it); it.destroy() }
            } catch (_: Throwable) {
            }
            ball = null
            wv = null
            pageReady = false
            pendingJs.clear()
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

    /** 模型调 phone_* 时画出来：tap / swipe / type / key / tree / deny */
    fun act(kind: String, x: Float = 0f, y: Float = 0f, x2: Float = 0f, y2: Float = 0f, text: String = "") {
        val code = "window.__fl&&window.__fl.act(" + org.json.JSONObject.quote(kind) + "," +
            x + "," + y + "," + x2 + "," + y2 + "," + org.json.JSONObject.quote(text) + ")"
        js(code)
        main.post { ball?.poke() }
    }

    fun onVoiceState(s: String) {
        main.post {
            voiceState = s
            ball?.invalidate()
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

    // ================= 太极球（小窗） =================
    private class BallView(c: Context) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var pokeUntil = 0L
        private var downX = 0f
        private var downY = 0f
        private var startLpX = 0
        private var startLpY = 0
        private var dragging = false
        private var moved = false
        private val slop = (8 * d)

        init {
            isClickable = true
        }

        fun poke() {
            pokeUntil = SystemClock.uptimeMillis() + 700
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val r = minOf(w, h) / 2f - 2 * d

            // 状态配色（与 App 内 orb.js 一致：就绪=青铜，听=青，想=紫，说=暖金，干活=金）
            val now = SystemClock.uptimeMillis()
            var ringR = 205
            var ringG = 127
            var ringB = 50
            when (FloatOverlay.voiceState) {
                "LISTENING", "LOADING", "INTERRUPTED" -> {
                    ringR = 64; ringG = 196; ringB = 200
                }
                "PROCESSING" -> {
                    ringR = 150; ringG = 130; ringB = 240
                }
                "SPEAKING" -> {
                    ringR = 240; ringG = 200; ringB = 95
                }
            }
            if (now < pokeUntil) {
                ringR = 255; ringG = 214; ringB = 90
            }

            // 底盘
            p.style = Paint.Style.FILL
            p.color = Color.argb(225, 18, 16, 14)
            canvas.drawCircle(cx, cy, r, p)

            // 外圈
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2.2f * d
            p.color = Color.argb(235, ringR, ringG, ringB)
            canvas.drawCircle(cx, cy, r - 1.5f * d, p)

            // 旋转角度（慢转）
            val deg = (now / 45.0 % 360.0)
            // 八卦：8 个方向，每个 3 条爻（实线/断线）
            val patterns = intArrayOf(7, 6, 5, 3, 2, 1, 0, 4)
            p.strokeWidth = 1.8f * d
            p.color = Color.argb(220, ringR, ringG, ringB)
            val barLen = r * 0.24f
            val gap = r * 0.115f
            for (i in 0 until 8) {
                val a = Math.toRadians(deg + i * 45.0).toFloat()
                val dirX = cos(a)
                val dirY = sin(a)
                val tanX = -dirY
                val tanY = dirX
                val baseR = r * 0.74f
                val pat = patterns[i]
                for (b in 0 until 3) {
                    val bit = (pat shr (2 - b)) and 1
                    val rr = baseR + (b - 1) * gap
                    val mx = cx + dirX * rr
                    val my = cy + dirY * rr
                    if (bit == 1) {
                        canvas.drawLine(
                            mx - tanX * barLen, my - tanY * barLen,
                            mx + tanX * barLen, my + tanY * barLen, p
                        )
                    } else {
                        canvas.drawLine(
                            mx - tanX * barLen, my - tanY * barLen,
                            mx - tanX * barLen * 0.28f, my - tanY * barLen * 0.28f, p
                        )
                        canvas.drawLine(
                            mx + tanX * barLen * 0.28f, my + tanY * barLen * 0.28f,
                            mx + tanX * barLen, my + tanY * barLen, p
                        )
                    }
                }
            }

            // 太极
            val tr = r * 0.42f
            canvas.save()
            canvas.rotate(deg.toFloat(), cx, cy)
            p.style = Paint.Style.FILL
            p.color = Color.rgb(244, 242, 232)
            canvas.drawCircle(cx, cy, tr, p)
            p.color = Color.rgb(20, 20, 20)
            val half = Path()
            half.addArc(RectF(cx - tr, cy - tr, cx + tr, cy + tr), -90f, 180f)
            half.close()
            canvas.drawPath(half, p)
            canvas.drawCircle(cx, cy - tr / 2f, tr / 2f, p)
            p.color = Color.rgb(244, 242, 232)
            canvas.drawCircle(cx, cy + tr / 2f, tr / 2f, p)
            p.color = Color.rgb(244, 242, 232)
            canvas.drawCircle(cx, cy - tr / 2f, tr / 7f, p)
            p.color = Color.rgb(20, 20, 20)
            canvas.drawCircle(cx, cy + tr / 2f, tr / 7f, p)
            canvas.restore()

            if (now < pokeUntil) {
                p.style = Paint.Style.STROKE
                p.strokeWidth = 2f * d
                p.color = Color.argb(120, 255, 214, 90)
                canvas.drawCircle(cx, cy, r + 2 * d, p)
            }

            if (isAttachedToWindow) postInvalidateOnAnimation()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val lp = FloatOverlay.ballLp ?: return true
            val w = FloatOverlay.wm ?: return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startLpX = lp.x
                    startLpY = lp.y
                    dragging = true
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return true
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (dx * dx + dy * dy) > slop * slop) moved = true
                    if (moved) {
                        FloatOverlay.px = startLpX + dx.toInt()
                        FloatOverlay.py = startLpY + dy.toInt()
                        lp.x = FloatOverlay.px
                        lp.y = FloatOverlay.py
                        try {
                            w.updateViewLayout(this, lp)
                        } catch (_: Throwable) {
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        // 轻点 = 照旧变虚拟人物进语音通话（再点一次挂断）
                        FloatOverlay.toggleCall()
                    } else {
                        FloatOverlay.savePos()
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}

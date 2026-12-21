package com.xundao.yongwuzhijing

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader

/**
 * 单 Activity 双 WebView：
 *  - splash：assets/ui/splash.html，5 秒青铜门开 + 太极八卦旋转
 *  - main  ：assets/ui/index.html（面板）
 * 两个 WebView 都注入 Native 桥；启动页通过原生回调切换到主界面（不依赖 window.Native 的时序）
 */
class MainActivity : Activity() {

    private lateinit var root: FrameLayout
    private var splash: WebView? = null
    private var main: WebView? = null
    @Volatile private var swiched = false
    // 2026-12-01：聊天发图需要系统选择器。<input type=file> 在 WebView 里必须由
    // onShowFileChooser 接管，否则点了没反应（这就是「不能发截图」的原因）。
    private var fileCb: ValueCallback<Array<Uri>>? = null
    // 2026-12-21 S91：浮层球点一下（麦克风没授权时）拉主界面 → 页面加载完派发一次 ywzj-orb-tap
    private var orbTapPending = false

    private fun bridge(): NativeBridge = NativeBridge(applicationContext)

    // 把 assets/ 目录映射到 https://appassets.androidplatform.net/assets/，
    // 使 ES module 能在 WebView 里正常 import（file:// 不行）。
    private val assetLoader: WebViewAssetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashCatcher.init(this)
        CrashCatcher.install(this)
        CrashCatcher.stage("MainActivity.onCreate")
        Boot.trace(this, "onCreate v" + NativeBridge.VERSION)
        root = FrameLayout(this)
        root.setBackgroundColor(0xFF0d0f13.toInt())
        setContentView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (intent?.getBooleanExtra("orb_tap", false) == true) orbTapPending = true
        showSplash()
        // 启动网关（前台服务）
        GatewayService.start(this)
        // 2026-12-21 S98：首次打开 App 走一次权限向导（通知→悬浮窗→无障碍→电池）；
        // 麦克风仍只在「点球进语音通话」时才申请（道友要求不变）。
        maybeStartPermWizard()
        // 2026-12-08：去掉启动即申请麦克风。道友明确要求：麦克风只在「点太极球→变成人物」的
        // 通话状态才用，退出人物就释放。授权时机放到点球进通话时（voice.start 发现无权限 → VoiceMic.request 弹框），
        // 语义上只在虚拟人物状态申请。
        // 桌宠语音：引擎状态变化推给太极球（orb.js 监听 window 的 ywzj-voice-state 事件）
        VoiceController.onState = { st ->
            val js = "try{window.dispatchEvent(new CustomEvent('ywzj-voice-state',{detail:" +
                org.json.JSONObject.quote(st.name) + "}))}catch(e){}"
            runOnUiThread {
                try { main?.evaluateJavascript(js, null) } catch (_: Throwable) {}
            }
        }
        // 识别到告别词 → 散回太极球（派发 ywzj-hangup 给前端 exitCall，并停引擎）
        VoiceController.onHangup = {
            runOnUiThread {
                try { main?.evaluateJavascript(
                    "try{window.dispatchEvent(new CustomEvent('ywzj-hangup'))}catch(e){}", null) } catch (_: Throwable) {}
            }
            VoiceController.stop()
        }
        // 语音麦克风权限：JS 调 VoiceController.start 发现未授权 → 弹系统授权。
        // NativeBridge 只有 context 没有 Activity，所以这里装一个请求器给它用。
        VoiceMic.request = {
            runOnUiThread {
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 4401)
                } else {
                    VoiceController.start(applicationContext)
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4301) {
            permNext()
            return
        }
        if (requestCode == 4401) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                // 2026-12-21 S94：浮层在线时，授权完直接把通话开在浮层里（人物就地出现）
                if (FloatOverlay.isRunning()) FloatOverlay.toggleCall()
                else VoiceController.start(applicationContext)
            } else {
                Boot.trace(this, "语音麦克风权限被拒")
            }
        }
    }

    // ===== 2026-12-21 S98：首次打开 App 的权限向导（麦克风除外） =====
    private var permStep = -1
    private var permWaiting = false

    private fun maybeStartPermWizard() {
        try {
            val sp = getSharedPreferences("perm", MODE_PRIVATE)
            if (sp.getBoolean("wizard_asked", false)) return
            permStep = 0
            root.postDelayed({ runPermWizard() }, 700)
        } catch (_: Throwable) {
        }
    }

    private fun permNext() {
        permStep++
        runPermWizard()
    }

    private fun notificationsOn(): Boolean {
        return try {
            val n = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            n.areNotificationsEnabled()
        } catch (_: Throwable) {
            true
        }
    }

    private fun runPermWizard() {
        if (permStep < 0) return
        try {
            when (permStep) {
                0 -> {
                    if (notificationsOn()) { permNext(); return }
                    if (Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4301)
                        return
                    }
                    permAsk("开启通知", "让通知栏显示「网关在跑」和通话状态。", "去开启") {
                        startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        )
                    }
                }
                1 -> {
                    if (Settings.canDrawOverlays(this)) { permNext(); return }
                    permAsk("显示悬浮球", "允许「显示在其他应用上层」，太极八卦球和 3D 人物才能浮在其他 App 上。", "去开启") {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName))
                        )
                    }
                }
                2 -> {
                    if (HandKit.enabled(this)) { permNext(); return }
                    permAsk("手机控制（无障碍）", "打开「永无止境」的无障碍服务，才能看屏幕、点按、输入（不需要可跳过）。", "去开启") {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                }
                3 -> {
                    val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
                    if (pm.isIgnoringBatteryOptimizations(packageName)) { permNext(); return }
                    permAsk("后台不被杀", "把永无止境加入电池白名单，防止后台被系统清理。", "去允许") {
                        startActivity(
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                .setData(Uri.parse("package:" + packageName))
                        )
                    }
                }
                else -> permFinish()
            }
        } catch (_: Throwable) {
            permFinish()
        }
    }

    private fun permAsk(title: String, msg: String, go: String, launch: () -> Unit) {
        try {
            android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setCancelable(false)
                .setPositiveButton(go) { d, _ ->
                    d.dismiss()
                    permWaiting = true
                    try {
                        launch()
                    } catch (_: Throwable) {
                        permWaiting = false
                        permNext()
                    }
                }
                .setNegativeButton("跳过") { _, _ -> permNext() }
                .show()
        } catch (_: Throwable) {
            permNext()
        }
    }

    private fun permFinish() {
        permStep = -1
        try {
            getSharedPreferences("perm", MODE_PRIVATE).edit().putBoolean("wizard_asked", true).apply()
        } catch (_: Throwable) {
        }
        try {
            FloatOverlay.startIfPermitted(this)
        } catch (_: Throwable) {
        }
        // S99：向导走完 → 正式进主界面
        try { enterMain() } catch (_: Throwable) {}
    }

    /** 2026-12-21 S94：浮层球点一下但麦克风未授权 → 只负责弹权限，不进 App 内人物（人物在浮层里）。 */
    private fun ensureMicForFloat() {
        try {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 4401)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 2026-12-05：原来没有 onResume → App 从后台切回来不会看一眼网关还在不在。
     * 服务被系统回收后，用户回到界面看到的是死界面，却没有任何重拉动作。
     *
     * 注意两件事：
     * 1. 只查「进程活不活」，不问模型状态 —— 网关与模型解耦（道友 12-05 要求）。
     * 2. 不在这里启动 AgentClient，不碰 brain，避免把「模型未就绪」误判为「网关没起来」。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("orb_tap", false)) ensureMicForFloat()
    }

    override fun onResume() {
        super.onResume()
        // 2026-12-21 S98：权限向导——从设置页/权限弹窗回来，继续下一项
        if (permWaiting) {
            permWaiting = false
            permNext()
        }
        // 2026-12-21 S97：有悬浮窗权限（或无障碍开着）就把系统级浮层球拉起来
        try { FloatOverlay.startIfPermitted(this) } catch (_: Throwable) {}
        try {
            val gw = GatewayLauncher.get(this)
            if (!gw.procAlive() && !gw.isRunning()) {
                Boot.trace(this, "onResume：网关不在了，重新拉起")
                GatewayService.start(this)
            }
        } catch (t: Throwable) {
            Boot.trace(this, "onResume 检查网关失败: " + t.message)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(): WebView {
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.allowFileAccess = true
        w.settings.allowContentAccess = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.loadWithOverviewMode = false
        w.settings.useWideViewPort = false
        w.settings.textZoom = 100
        w.setBackgroundColor(0xFF0d0f13.toInt())
        w.isVerticalScrollBarEnabled = false
        w.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        w.clearCache(true)
        w.addJavascriptInterface(bridge(), "Native")
        w.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                cb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                return try {
                    val types = params?.acceptTypes?.filter { it.isNotBlank() }?.toTypedArray()
                    val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        // 2026-12-21 s65：前端 input 有 multiple，但原生没放开多选 → 每次只能选 1 张。
                        if (params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        if (!types.isNullOrEmpty()) putExtra(Intent.EXTRA_MIME_TYPES, types)
                    }
                    startActivityForResult(Intent.createChooser(i, "选择图片"), 7301)
                    true
                } catch (t: Throwable) {
                    Boot.trace(this@MainActivity, "选图失败: " + t.message)
                    fileCb = null
                    false
                }
            }
        }
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url ?: return null
                return try { assetLoader.shouldInterceptRequest(u) } catch (_: Throwable) { null }
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                Boot.trace(this@MainActivity, "page loaded: " + url)
                CrashCatcher.stage("页面已加载: " + url)
                // 2026-12-21 S94：浮层球拉起的意图 —— 只补弹麦克风权限，不进 App 内人物
                if (orbTapPending && url != null && url.contains("index.html")) {
                    orbTapPending = false
                    ensureMicForFloat()
                }
            }

            // 2026-12-08：渲染进程崩溃兜底。
            // 症状：聊得好好的界面突然闪退，网关被连带重启（logcat: "Render process's crash
            // wasn't handled by all associated webviews, triggering application crash"）。
            // 根因：WebViewClient 没重写 onRenderProcessGone，渲染进程一崩系统就杀整个 App。
            // 修法：返回 true 表示已接管，系统不再杀进程；随后销毁坏掉的 WebView 并重建。
            // 网关跑在独立前台服务里，不受影响。
            override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                val didCrash = detail?.didCrash() ?: false
                val prio = detail?.rendererPriorityAtExit() ?: -1
                Boot.trace(this@MainActivity, "onRenderProcessGone didCrash=" + didCrash + " prio=" + prio)
                val wasSplash = (splash === view)
                try {
                    (view?.parent as? ViewGroup)?.removeView(view)
                    view?.destroy()
                } catch (_: Throwable) {}
                if (wasSplash) splash = null
                if (main === view) main = null
                // 在主线程重建。splash 崩了 → 直接进主界面；main 崩了 → 重载首页。
                // 网关跑在独立前台服务里，不受影响，前端重连即可。
                runOnUiThread {
                    try {
                        if (wasSplash) {
                            swiched = false
                            enterMain()
                        } else if (main == null) {
                            val nw = newWebView()
                            main = nw
                            root.addView(nw, FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                            nw.loadUrl("https://appassets.androidplatform.net/assets/ui/index.html")
                            CrashCatcher.stage("渲染进程崩溃后已重建 WebView")
                        }
                    } catch (t: Throwable) {
                        Boot.trace(this@MainActivity, "重建 WebView 失败: " + t.message)
                    }
                }
                return true
            }
        }
        return w
    }

    private fun showSplash() {
        val w = newWebView()
        splash = w
        root.addView(w, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        w.loadUrl("file:///android_asset/ui/splash.html")
        // 保底：3.6 秒后无论如何进主界面（页面脚本失败也不能卡住）
        root.postDelayed({ enterMain() }, 6000)
    }

    fun enterMain() {
        if (swiched) return
        // 2026-12-21 S99：首次权限向导没走完之前不正式进主界面（停在开屏）
        if (permStep >= 0) return
        swiched = true
        val r = Runnable {
            if (main == null) {
                val w = newWebView()
                main = w
                root.addView(w, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                w.loadUrl("https://appassets.androidplatform.net/assets/ui/index.html")
            }
            splash?.let { s ->
                s.animate().alpha(0f).setDuration(380).withEndAction {
                    try { root.removeView(s); s.destroy() } catch (_: Throwable) {}
                }.start()
            }
            splash = null
            CrashCatcher.stage("主界面")
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) r.run() else runOnUiThread(r)
    }

    /** Android 13+ 前台服务通知要用户授权，否则通知栏没有「网关在跑」的指示 */
    private fun requestNotifPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        try {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) return
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4301)
        } catch (_: Throwable) {}
    }

    /** U 盘式导出：把诊断包写到外部 Download 目录，用户能用文件管理器拿到 */
    fun exportToDownload(dir: java.io.File): String? {
        return try {
            val out = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), dir.name)
            dir.copyRecursively(out, overwrite = true)
            out.absolutePath
        } catch (_: Throwable) { null }
    }

    private fun requestBatteryExemptionOnce() {
        if (Build.VERSION.SDK_INT < 23) return
        try {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val helper = getSharedPreferences("ywzj_flags", MODE_PRIVATE)
            if (helper.getBoolean("asked_battery", false)) return
            helper.edit().putBoolean("asked_battery", true).apply()
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:$packageName")))
        } catch (_: Throwable) {}
    }

    @Deprecated("Activity 老回调：WebView 选图必须走它")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 7301) {
            val cb = fileCb
            fileCb = null
            if (cb != null) {
                val uris = ArrayList<Uri>()
                if (resultCode == RESULT_OK && data != null) {
                    val clip = data.clipData
                    if (clip != null) {
                        for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
                    } else {
                        data.data?.let { uris.add(it) }
                    }
                }
                cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
            }
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 面板内没有可退栈页面：退到桌面（网关继续跑）
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        // 2026-12-21 s65：这三个是进程级静态回调，lambda 捕获了 Activity → 内存泄漏；
        // 不清理的旧实例还会继续收 runOnUiThread。
        try { VoiceController.onState = null } catch (_: Throwable) {}
        try { VoiceController.onHangup = null } catch (_: Throwable) {}
        try { VoiceMic.request = null } catch (_: Throwable) {}
        try { main?.destroy(); splash?.destroy() } catch (_: Throwable) {}
        super.onDestroy()
    }
}

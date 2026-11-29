package com.xundao.yongwuzhijing

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity

/**
 * 主 Activity：太极启动页 → WebView 主界面
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var native: NativeBridge

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        Boot.trace(applicationContext, "MainActivity.onCreate 入口")
        CrashCatcher.install(applicationContext)
        CrashCatcher.init(applicationContext)
        CrashCatcher.stage("onCreate 开始")
        super.onCreate(savedInstanceState)
        Boot.trace(applicationContext, "super.onCreate 完成")

        try {
            native = NativeBridge(applicationContext)
            Boot.trace(applicationContext, "NativeBridge 创建完成")

            // 后台启动网关
            Thread({
                try {
                    val t0 = System.currentTimeMillis()
                    val ok = GatewayLauncher.get(applicationContext).start()
                    val ms = System.currentTimeMillis() - t0
                    Boot.trace(applicationContext, "网关启动=$ok 耗时=${ms}ms")
                    if (ok) {
                        AgentClient.loadToken(File(applicationContext.filesDir, "openclaw/home/openclaw.json"))
                    }
                } catch (t: Throwable) {
                    Boot.trace(applicationContext, "网关启动异常: ${t.message}")
                }
            }, "gateway-boot").start()

            // 启动前台服务
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(Intent(this, GatewayService::class.java))
            } else {
                startService(Intent(this, GatewayService::class.java))
            }

            // 创建 WebView
            web = WebView(this)
            setupWebView(web)
            setContentView(web)

            // 加载太极启动页
            web.loadUrl("file:///android_asset/ui/splash.html")
            Boot.trace(applicationContext, "已加载启动页")
            CrashCatcher.stage("onCreate 完成")

        } catch (t: Throwable) {
            Log.e(TAG, "onCreate 失败", t)
            CrashCatcher.stage("onCreate 失败: ${t.message}")
            finish()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            textZoom = 100
            mediaPlaybackRequiresUserGesture = false
        }
        wv.setBackgroundColor(0xFF0d0f13.toInt())
        wv.isVerticalScrollBarEnabled = false
        wv.overScrollMode = WebView.OVER_SCROLL_NEVER
        wv.addJavascriptInterface(native, "Native")

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                Log.i(TAG, "页面加载完成 $url")
                CrashCatcher.stage("页面加载完成: $url")
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.i(TAG, "[JS] ${m.message()} @${m.lineNumber()}")
                return true
            }
        }
    }

    override fun onDestroy() {
        CrashCatcher.stage("onDestroy")
        try {
            web.loadUrl("about:blank")
            web.removeJavascriptInterface("Native")
            web.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "清理异常", t)
        }
        GatewayLauncher.get(applicationContext).stop()
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        try { web.onPause() } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        try { web.onResume() } catch (_: Throwable) {}
    }

    override fun onBackPressed() {
        web.evaluateJavascript(
            "(function(){try{return window.__onBack&&window.__onBack()}catch(e){return false}})()"
        ) { r ->
            if (r == null || r == "null" || r == "false") {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    companion object { private const val TAG = "YWZJ" }
}

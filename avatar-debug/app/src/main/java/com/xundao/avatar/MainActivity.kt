package com.xundao.avatar

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.InputStream

class MainActivity : Activity() {
    private lateinit var web: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(0xFF0A0D14.toInt())
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.webViewClient = object : WebViewClient() {
            // file:// 下 fetch()/XHR 读不了本地文件（GLTFLoader 会 Failed to fetch），
            // 所以把 assets 映射到一个 https 虚拟域名，由这里拦截后直接从 AssetManager 读。
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url ?: return null
                if (url.host != ASSET_HOST) return null
                var path = url.path ?: return null
                if (path.startsWith("/assets/")) path = path.substring("/assets/".length)
                if (path.startsWith("/")) path = path.substring(1)
                val mime = when (path.substringAfterLast('.', "").lowercase()) {
                    "html", "htm" -> "text/html"
                    "js", "mjs" -> "text/javascript"
                    "json" -> "application/json"
                    "css" -> "text/css"
                    "webp" -> "image/webp"
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "svg" -> "image/svg+xml"
                    "wasm" -> "application/wasm"
                    else -> "application/octet-stream"
                }
                val charset = if (mime.startsWith("text/") || mime == "application/json") "utf-8" else null
                return try {
                    val ins: InputStream = assets.open(path)
                    val headers = mapOf("Cache-Control" to "no-cache", "Access-Control-Allow-Origin" to "*")
                    WebResourceResponse(mime, charset, 200, "OK", headers, ins)
                } catch (e: Exception) {
                    WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(),
                        ByteArrayInputStream(ByteArray(0)))
                }
            }
        }
        web.webChromeClient = WebChromeClient()
        setContentView(web)
        web.loadUrl("https://$ASSET_HOST/assets/debug.html")
    }

    override fun onPause() {
        super.onPause()
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onDestroy() {
        try { web.destroy() } catch (_: Throwable) {}
        super.onDestroy()
    }

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
    }
}

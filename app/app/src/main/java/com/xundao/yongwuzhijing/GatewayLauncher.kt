package com.xundao.yongwuzhijing

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 内嵌 OpenClaw 网关生命周期管理
 *
 * 架构：App = 面板 | OpenClaw = 手 | 模型 API = 脑
 * 网关跑在本 App 私有目录，端口 18800。
 */
class GatewayLauncher(private val ctx: Context) {

    companion object {
        private const val TAG = "YwzjGw"
        const val PORT = 18800
        const val TOKEN = "***"
        const val DEFAULT_MODEL = "step-3.7-flash"

        @Volatile private var lastProc: Process? = null
        @Volatile private var INSTANCE: GatewayLauncher? = null

        fun currentModel(): String = DEFAULT_MODEL

        fun procAlive(): Boolean = try { INSTANCE?.proc?.isAlive == true } catch (_: Throwable) { false }

        // ---- Encrypted API Key 存储 ----
        private const val PREF_KEY = "***"
        private const val PREF_NAME = "ywzj_secure_prefs"
        @Volatile private var securePrefs: android.content.SharedPreferences? = null

        fun initPrefs(ctx: Context) {
            if (securePrefs == null) {
                try {
                    securePrefs = EncryptedSharedPreferences.create(
                        PREF_NAME,
                        MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                        ctx,
                        android.content.SharedPreferences::class.java
                    )
                } catch (t: Throwable) { Boot.trace(ctx, "EncryptedSharedPreferences 创建失败: ${t.message}") }
            }
        }

        fun apiKey(): String = try { securePrefs?.getString(PREF_KEY, "").orEmpty() } catch (_: Throwable) { "" }

        fun setApiKey(key: String) {
            try { securePrefs?.edit()?.putString(PREF_KEY, key.trim())?.apply() } catch (_: Throwable) {}
        }

        fun get(ctx: Context): GatewayLauncher =
            INSTANCE ?: synchronized(this) {
                initPrefs(ctx.applicationContext)
                INSTANCE ?: GatewayLauncher(ctx.applicationContext).also { INSTANCE = it }
            }
    }

    // ---- 路径 ----
    private val root: File get() = File(ctx.filesDir, "openclaw")
    private val home: File get() = File(root, "home")
    private val runtimeDir: File get() = File(root, "runtime")
    private val configFile: File get() = File(home, "openclaw.json")

    @Volatile private var proc: Process? = null
    @Volatile private var lastError: String = ""

    fun lastError(): String = lastError

    fun diag(): String {
        val p = proc
        val myPid = if (p != null && p.isAlive) pidOf(p) else "-"
        val occupied = if (portBusy()) "是" else "否"
        val extracted = if (runtimeDir.exists()) runtimeDir.walkTopDown().count { it.isFile } else 0
        return "steps=[初始化→释放→配置→启动] pid=$myPid 端口占用=$occupied runtime文件=$extracted" +
                (if (lastError.isBlank()) "" else " err=$lastError")
    }

    // ---- 生命周期 ----
    fun isRunning(): Boolean {
        val p = proc
        if (p != null && p.isAlive && probePort()) return true
        return probePort()
    }

    private fun portBusy(): Boolean = try {
        val s = java.net.Socket()
        s.connect(java.net.InetSocketAddress("127.0.0.1", PORT), 1200)
        s.close()
        true
    } catch (_: Throwable) { false }

    private fun probePort(): Boolean = try {
        val s = java.net.Socket()
        s.connect(java.net.InetSocketAddress("127.0.0.1", PORT), 800)
        s.close()
        true
    } catch (_: Throwable) { false }

    // ---- 启动入口 ----
    fun start(): Boolean {
        Boot.trace(ctx, "网关启动中…")
        if (isRunning()) { Boot.trace(ctx, "网关已在运行"); return true }

        // 1. 释放运行时
        if (!extractRuntime()) { Boot.trace(ctx, "运行时释放失败: $lastError"); return false }

        // 2. 写入配置
        if (!rewriteConfig()) { Boot.trace(ctx, "配置写入失败: $lastError"); return false }

        // 3. 启动进程
        return launchProc()
    }

    // ---- 运行时释放 ----
    private fun extractRuntime(): Boolean {
        try {
            val stampFile = File(root, ".extracted-v4")
            if (stampFile.exists() && runtimeDir.exists()) {
                Boot.trace(ctx, "运行时已释放，跳过")
                return true
            }

            // 从 assets 释放
            val assetRuntime = "openclaw/runtime"
            val assetMgr = ctx.assets

            // 先清空
            root.deleteRecursively()
            root.mkdirs()
            home.mkdirs()

            // 递归复制 assets/openclaw/runtime/ → files/openclaw/runtime/
            copyAssetDir(assetMgr, assetRuntime, runtimeDir)

            // 复制 lib 目录（libnode.so 等）
            val libSrc = File(ctx.filesDir, "lib")
            if (libSrc.exists()) {
                val libDst = File(runtimeDir, "lib")
                libSrc.copyRecursively(libDst, overwrite = true)
            }

            stampFile.writeText("v4")
            Boot.trace(ctx, "运行时释放完成 (${runtimeDir.walkTopDown().count { it.isFile }} 文件)")
            return true
        } catch (t: Throwable) {
            lastError = "运行时释放异常: ${t.message}"
            Boot.trace(ctx, lastError)
            return false
        }
    }

    private fun copyAssetDir(assetMgr: android.content.res.AssetManager, assetPath: String, targetDir: File) {
        val files = assetMgr.list(assetPath) ?: emptyArray()
        targetDir.mkdirs()
        for (name in files) {
            val srcPath = "$assetPath/$name"
            val child = File(targetDir, name)
            if (assetMgr.list(srcPath)?.isNotEmpty() == true) {
                copyAssetDir(assetMgr, srcPath, child)
            } else {
                assetMgr.open(srcPath).use { input ->
                    FileOutputStream(child).use { output -> input.copyTo(output) }
                }
            }
        }
    }

    // ---- 配置写入 ----
    fun rewriteConfig(): Boolean {
        try {
            home.mkdirs()
            val key = apiKey()
            val model = DEFAULT_MODEL

            val cfg = JSONObject().apply {
                put("token", TOKEN)
                put("port", PORT)
                put("home", home.absolutePath)
                put("providers", JSONObject().apply {
                    put("stepfun", JSONObject().apply {
                        put("baseUrl", "https://api.stepfun.com/v1")
                        put("api", "openai-completions")
                        put("apiKey", key)
                        put("models", org.json.JSONArray().apply {
                            put(JSONObject().apply {
                                put("id", model)
                                put("name", "StepFun $model")
                                put("api", "openai-completions")
                            })
                        })
                    })
                })
                put("models", JSONObject().apply {
                    put("default", model)
                })
            }

            configFile.writeText(cfg.toString(2))
            Boot.trace(ctx, "配置已写入: ${configFile.absolutePath}")
            return true
        } catch (t: Throwable) {
            lastError = "配置写入异常: ${t.message}"
            Boot.trace(ctx, lastError)
            return false
        }
    }

    // ---- 进程管理 ----
    private fun launchProc(): Boolean {
        return try {
            killByPort(PORT)

            val nodeExe = File(runtimeDir, "node")
            val openclawMjs = File(runtimeDir, "openclaw.mjs")

            if (!nodeExe.exists()) { lastError = "node 不存在: ${nodeExe.absolutePath}"; return false }
            if (!openclawMjs.exists()) { lastError = "openclaw.mjs 不存在: ${openclawMjs.absolutePath}"; return false }

            val cmd = arrayOf(
                nodeExe.absolutePath,
                openclawMjs.absolutePath,
                "--home", home.absolutePath,
                "--port", PORT.toString(),
                "--token", TOKEN
            )

            Boot.trace(ctx, "启动命令: ${cmd.joinToString(" ")}")

            val pb = ProcessBuilder(*cmd)
                .directory(runtimeDir)
                .redirectOutput(File(root, "gateway.log"))
                .redirectErrorStream(true)
                .apply { environment()["HOME"] = home.absolutePath }
                .start()

            proc = pb

            // 等待端口就绪
            var ready = false
            for (i in 1..30) {
                Thread.sleep(500)
                if (probePort()) { ready = true; break }
            }

            if (ready) {
                Boot.trace(ctx, "网关启动完成 耗时${i * 500}ms")
                lastError = ""
                true
            } else {
                lastError = "端口未就绪（30s 超时）"
                Boot.trace(ctx, lastError)
                false
            }
        } catch (t: Throwable) {
            lastError = "启动异常: ${t.message}"
            Boot.trace(ctx, lastError)
            false
        }
    }

    private fun killByPort(port: Int) {
        try {
            val killed = Runtime.getRuntime().exec(arrayOf("sh", "-c", "fuser -k/tcp/$port 2>/dev/null || true"))
            killed.waitFor()
            Thread.sleep(300)
        } catch (t: Throwable) {
            Boot.trace(ctx, "killByPort 失败: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun pidOf(p: Process): String = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) p.pid().toString() else "-"
    } catch (_: Throwable) { "-" }

    // ---- 停止 ----
    fun stop() {
        try { proc?.destroy() } catch (_: Throwable) {}
        proc = null
        Boot.trace(ctx, "网关已停止")
    }

    // ---- 日志 ----
    fun exportLog(): String = try {
        val log = File(root, "gateway.log")
        if (!log.exists()) return "无日志"
        File(ctx.getExternalFilesDir(null), "gateway-${System.currentTimeMillis()}.log").apply {
            writeText(log.readText())
        }.absolutePath
    } catch (t: Throwable) { "导出失败: ${t.message}" }

    // ---- 电池优化 ----
    fun requestIgnoreBatteryOptimizations(activity: android.app.Activity) {
        try {
            val pm = activity.getSystemService(android.app.PowerManager::class.java)
            if (pm?.isIgnoringBatteryOptimizations(activity.packageName) != true) {
                val intent = android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:${activity.packageName}"))
                activity.startActivity(intent)
            }
        } catch (t: Throwable) {
            Boot.trace(ctx, "申请电池优化白名单失败: ${t.message}")
        }
    }
}

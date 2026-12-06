package com.xundao.voice.core

import android.content.Context
import android.net.Uri
import android.util.Log

/**
 * 从**宿主 App**拿到内嵌网关的地址与 token。
 *
 * 为什么不直接读配置：token 在宿主 App 的私有目录里，本进程无权限。
 * 宿主提供一个 ContentProvider 作为桥，用签名级权限保护。
 *
 * 本类故意**不含任何宿主包名字面量**：authority 与权限名由调用方传入。
 * 这样换宿主（独立 App → 永无止境 → 别的宿主）时，语音内核一行不用改。
 * 契约只有一条：宿主 provider 的 call("info") 返回这四个字段。
 *
 * 两种取法都试：
 *  1. contentResolver.call(...) —— 一次 Bundle，最快
 *  2. contentResolver.query(...) —— call 返回 null 时兜底
 *
 * 全部失败返回 null，调用方降级（提示「未连接宿主」而不是崩）。
 */
class GatewayBridgeClient(
    private val authority: String,
    /** 仅用于日志/诊断，可为空。 */
    private val hostLabel: String = ""
) {

    private companion object { const val TAG = "GatewayBridge" }

    data class Endpoint(val url: String, val token: String, val port: Int, val version: String,
                        /** 宿主当前模型，完整格式 provider/model（如 stepfun/step-3.7-flash）。*/
                        val model: String = "", val provider: String = "")

    fun fetch(ctx: Context): Endpoint? {
        val uri = Uri.parse("content://$authority/info")

        // 1) call()
        try {
            val b = ctx.contentResolver.call(uri, "info", null, null)
            if (b != null && !b.containsKey("error")) {
                val url = b.getString("url") ?: ""
                val token = b.getString("token") ?: ""
                val port = b.getInt("port", 0)
                if (url.isNotEmpty() && token.isNotEmpty() && port > 0) {
                    return Endpoint(url, token, port, b.getString("version") ?: "",
                        b.getString("model") ?: "", b.getString("provider") ?: "")
                }
                Log.w(TAG, "call() 返回不完整：url=$url port=$port tokenLen=${token.length}")
            } else if (b != null) {
                Log.w(TAG, "宿主报错：" + b.getString("error"))
            }
        } catch (t: Throwable) {
            // 签名不符 / 宿主未安装 / 宿主没有 provider，都会走到这
            Log.w(TAG, "call() 失败：${t.javaClass.simpleName} ${t.message}")
        }

        // 2) query()
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val url = c.getString(c.getColumnIndexOrThrow("url")) ?: ""
                    val token = c.getString(c.getColumnIndexOrThrow("token")) ?: ""
                    val port = c.getInt(c.getColumnIndexOrThrow("port"))
                    val version = c.getString(c.getColumnIndexOrThrow("version")) ?: ""
                    // model / provider 是后加的字段，老宿主没有 → 容错为空
                    fun col(name: String) = try { c.getString(c.getColumnIndexOrThrow(name)) ?: "" } catch (_: Throwable) { "" }
                    if (url.isNotEmpty() && token.isNotEmpty() && port > 0) {
                        return Endpoint(url, token, port, version, col("model"), col("provider"))
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "query() 失败：${t.javaClass.simpleName} ${t.message}")
        }

        return null
    }

    /** 给界面用的一句话说明。 */
    fun describe(ctx: Context): String = try {
        val e = fetch(ctx)
        val who = if (hostLabel.isBlank()) "宿主" else hostLabel
        if (e == null) "未拿到${who}网关信息（未安装/未启动，或签名不一致）"
        else "已连接${who}网关 :${e.port}（v${e.version}）"
    } catch (t: Throwable) {
        "桥探测异常：${t.message}"
    }
}

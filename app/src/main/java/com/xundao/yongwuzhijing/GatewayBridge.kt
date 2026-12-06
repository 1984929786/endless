package com.xundao.yongwuzhijing

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle

/**
 * 桥：把内嵌网关的「地址 + token」交给同签名的兄弟 App（桌宠语音）。
 *
 * 为什么需要它：token 存在 files/openclaw/home/openclaw.json 里，属于本 App 私有目录，
 * 其它 App 读不到。而语音插件要连 :18800 必须带 token。与其把 token 明文存到公共目录
 * （任何 App 都能读，等于把网关对全机开放），不如用 ContentProvider 走签名级权限。
 *
 * 安全边界：
 *  - android:permission 用自定义签名级权限，只有同签名的 App 能调用；
 *  - provider 不导出数据给第三方（exported=false 时同 uid 才能读，
 *    所以这里 exported=true + permission 锁定，是正确的组合）；
 *  - 只提供四个只读字段：url / token / port / version。没有任何写入口。
 *
 * 调用示例（插件侧）：
 *   val c = ctx.contentResolver.query(
 *       Uri.parse("content://com.xundao.yongwuzhijing.bridge/info"), null, null, null, null)
 *   // 一行数据：url=https://127.0.0.1:18800  token=xxx  port=18800
 */

class GatewayBridge : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        return try {
            val g = GatewayLauncher.get(ctx)
            val token = g.token()
            val port = g.port()
            // 2026-12-07 道友定：模型名不许手填，改成自动跟着主 App 当前模型走。
            // 格式和界面发请求完全一致：provider/model（如 stepfun/step-3.7-flash）。
            val store = BrainStore.get(ctx)
            val activeId = store.activeId()
            val activeModel = store.activeModel()
            val model = if (activeId.isNotBlank() && activeModel.isNotBlank()) "$activeId/$activeModel" else ""
            val cursor = MatrixCursor(arrayOf("url", "token", "port", "version", "running", "model", "provider"))
            cursor.addRow(
                arrayOf<Any>(
                    "http://127.0.0.1:$port",
                    token,
                    port,
                    NativeBridge.VERSION,
                    g.isRunning(),
                    model,
                    activeId
                )
            )
            cursor
        } catch (t: Throwable) {
            // 网关没起来或配置缺失时返回空 cursor，而不是让插件崩
            MatrixCursor(arrayOf("url", "token", "port", "version", "running", "model", "provider"))
        }
    }

    /** 让插件可以单字段取，避免它去解析 cursor。 */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val out = Bundle()
        return try {
            val g = GatewayLauncher.get(ctx)
            when (method) {
                "info" -> {
                    out.putString("url", "http://127.0.0.1:${g.port()}")
                    out.putString("token", g.token())
                    out.putInt("port", g.port())
                    out.putString("version", NativeBridge.VERSION)
                    out.putBoolean("running", g.isRunning())
                    // 模型跟着主 App 当前选择走，插件不用再手填（道友 2026-12-07）
                    val st = BrainStore.get(ctx)
                    val pid = st.activeId()
                    val mid = st.activeModel()
                    out.putString("provider", pid)
                    out.putString("model", if (pid.isNotBlank() && mid.isNotBlank()) "$pid/$mid" else "")
                    out
                }
                "token" -> { out.putString("token", g.token()); out }
                else -> null
            }
        } catch (t: Throwable) {
            out.putString("error", t.message ?: t.javaClass.simpleName)
            out
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/xundao.gateway.bridge"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0
}

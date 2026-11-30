package com.xundao.yongwuzhijing

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject

/** 启动器图标别名切换：外部换太极图不需要重新编译 APK */
object IconSwitcher {

    private val aliases = listOf(
        "com.xundao.yongwuzhijing.TaijiIcon",
        "com.xundao.yongwuzhijing.TaijiIconAlt",
        "com.xundao.yongwuzhijing.TaijiIconInk"
    )

    fun list(): List<Pair<String, String>> = listOf(
        "太极 · 青铜" to "TaijiIcon",
        "太极 · 素白" to "TaijiIconAlt",
        "太极 · 墨黑" to "TaijiIconInk"
    )

    private fun fqcn(alias: String) = "com.xundao.yongwuzhijing." + alias

    fun current(ctx: Context): String {
        val pm = ctx.packageManager
        for ((name, alias) in list()) {
            try {
                val st = pm.getComponentEnabledSetting(ComponentName(ctx.packageName, fqcn(alias)))
                if (st == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return alias
            } catch (_: Throwable) {}
        }
        return list()[0].second
    }

    fun set(ctx: Context, alias: String) {
        val pm = ctx.packageManager
        for ((_, a) in list()) {
            val state = if (a == alias) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            try {
                pm.setComponentEnabledSetting(
                    ComponentName(ctx.packageName, fqcn(a)), state,
                    android.content.pm.PackageManager.DONT_KILL_APP)
            } catch (t: Throwable) { Boot.trace(ctx, "换图标失败: " + t.message) }
        }
    }

    fun info(): JSONObject {
        val o = JSONObject()
        val arr = org.json.JSONArray()
        list().forEach { arr.put(it.first) }
        o.put("items", arr)
        return o
    }

    /** 打开系统壁纸选择器，定位到本 App 的壁纸 */
    fun openWallpaperPicker(ctx: Context) {
        try {
            val i = if (Build.VERSION.SDK_INT >= 24) {
                val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                intent.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(ctx.packageName, OrbWallpaper::class.java.name))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                intent
            } else {
                Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
        } catch (t: Throwable) {
            // 部分 ROM 不认 ACTION_CHANGE_LIVE_WALLPAPER，退回全局选择器
            try { ctx.startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Throwable) { Boot.trace(ctx, "壁纸选择器打不开: " + t.message) }
        }
    }
}

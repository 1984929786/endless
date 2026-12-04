package com.xundao.yongwuzhijing

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder

/**
 * 动态壁纸：把当前状态映射成颜色的呼吸
 *  - 网关就绪/正在回答：金铜色慢旋
 *  - 网关未起：暗灰静止
 * 皮肤概念落地处：换「皮肤」= 换这里的参数
 */
class OrbWallpaper : WallpaperService() {

    override fun onCreateEngine(): Engine = OrbEngine()

    inner class OrbEngine : WallpaperService.Engine() {
        private val handler = Handler(Looper.getMainLooper())
        private var visible = false
        private var angle = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        private val tick = object : Runnable {
            override fun run() {
                if (!visible) return
                angle = (angle + 0.6f) % 360f
                surfaceHolder?.let { h -> if (h.surface != null && h.surface.isValid) draw(h) }
                handler.postDelayed(this, 40)
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            this.visible = visible
            handler.removeCallbacks(tick)
            if (visible) handler.post(tick)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            if (holder.surface != null && holder.surface.isValid) draw(holder)
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            visible = false
            handler.removeCallbacks(tick)
        }

        override fun onDestroy() {
            super.onDestroy()
            handler.removeCallbacks(tick)
        }

        private fun draw(holder: SurfaceHolder) {
            var canvas: Canvas? = null
            try {
                canvas = if (android.os.Build.VERSION.SDK_INT >= 26) {
                    holder.lockHardwareCanvas()
                } else holder.lockCanvas()
                if (canvas == null) return
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                val cx = canvas.width / 2f
                val cy = canvas.height / 2f
                val gw = GatewayLauncher.get(applicationContext)
                val alive = gw.isRunning()
                val base = if (alive) Color.rgb(205, 127, 50) else Color.rgb(70, 78, 92)
                val r = minOf(cx, cy) * 0.62f

                // 呼吸光晕
                val pulse = (if (alive) 18f else 6f) * (0.6f + 0.4f * kotlin.math.sin(angle * Math.PI / 90f).toFloat())
                paint.style = Paint.Style.FILL
                paint.color = base
                paint.alpha = (if (alive) 26 else 14)
                canvas.drawCircle(cx, cy, r + pulse, paint)

                // 外环
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f
                paint.color = base
                paint.alpha = 120
                canvas.drawCircle(cx, cy, r, paint)

                // 旋转弧线
                paint.strokeWidth = 4f
                paint.alpha = 200
                path.reset()
                path.addArc(cx - r, cy - r, cx + r, cy + r, angle, 120f)
                path.addArc(cx - r, cy - r, cx + r, cy + r, angle + 180f, 60f)
                canvas.drawPath(path, paint)

                // 太极鱼身（缓慢旋转）
                canvas.save()
                canvas.rotate(angle, cx, cy)
                paint.style = Paint.Style.FILL
                paint.color = Color.rgb(240, 240, 232)
                paint.alpha = 235
                canvas.drawCircle(cx, cy, r * 0.42f, paint)
                paint.color = Color.rgb(26, 26, 26)
                canvas.drawArc(cx - r * 0.42f, cy - r * 0.42f, cx + r * 0.42f, cy + r * 0.42f, 180f, 180f, true, paint)
                canvas.drawCircle(cx, cy - r * 0.21f, r * 0.21f, paint)
                paint.color = Color.rgb(240, 240, 232)
                canvas.drawCircle(cx, cy + r * 0.21f, r * 0.21f, paint)
                paint.color = Color.rgb(26, 26, 26)
                canvas.drawCircle(cx, cy - r * 0.21f, r * 0.075f, paint)
                paint.color = Color.rgb(240, 240, 232)
                canvas.drawCircle(cx, cy + r * 0.21f, r * 0.075f, paint)
                canvas.restore()
            } catch (t: Throwable) {
                /* 壁纸不能崩 */
            } finally {
                try { if (canvas != null) holder.unlockCanvasAndPost(canvas) } catch (_: Throwable) {}
            }
        }
    }
}

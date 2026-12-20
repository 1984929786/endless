package com.xundao.yongwuzhijing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 网关前台服务：App 退到后台 / 息屏后网关仍在跑。
 * 状态显示在通知上（就绪/启动中/失败原因），点通知回主界面。
 */
class GatewayService : Service() {

    companion object {
        private const val CH = "ywzj_gateway"
        private const val ID = 7301
        const val ACTION_START = "com.xundao.yongwuzhijing.GW_START"
        const val ACTION_STOP = "com.xundao.yongwuzhijing.GW_STOP"

        fun start(ctx: Context) {
            try {
                val i = Intent(ctx, GatewayService::class.java).setAction(ACTION_START)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (t: Throwable) {
                Boot.trace(ctx, "前台服务启动失败: " + t.message)
            }
        }

        fun stop(ctx: Context) {
            try { ctx.startService(Intent(ctx, GatewayService::class.java).setAction(ACTION_STOP)) } catch (_: Throwable) {}
        }
    }

    @Volatile private var wake: PowerManager.WakeLock? = null
    private var lastText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            // 2026-12-21 s65：不先停守夜，15 秒后它会又把网关拉起来（用户点停止变成无效）。
            try { GatewayLauncher.get(this).stopGuard() } catch (_: Throwable) {}
            GatewayLauncher.get(this).stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val gw = GatewayLauncher.get(this)
        createChannel()
        startForeground(ID, build("网关启动中…", "正在加载运行时"))
        acquireWake()
        Thread({
            val ok = gw.start()
            val active = BrainStore.get(this)
            val brain = active.activeId().ifBlank { "未配置" }
            post(if (ok) "网关就绪 · $brain" else "网关未就绪 · " + (gw.lastError().ifBlank { "未知原因" }))
            CrashCatcher.stage(if (ok) "网关就绪" else "网关启动失败")
        }, "gw-boot").start()
        // 2026-12-03：服务托管 = 守夜。被系统清理后自动拉起，并保留计数。
        try {
            GatewayLauncher.get(this).startGuard { msg ->
                android.util.Log.e("gw-check", msg)
            }
        } catch (t: Throwable) { android.util.Log.e("gw-check", "守夜启动失败: " + t.message) }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CH) == null) {
                val ch = NotificationChannel(CH, "网关运行状态", NotificationManager.IMPORTANCE_LOW)
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun build(title: String, body: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
        return b.setContentTitle(title).setContentText(body)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun post(text: String) {
        if (text == lastText) return
        lastText = text
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(ID, build("永无止境 · AI 网关", text))
        } catch (_: Throwable) {}
    }

    /**
     * 2026-12-05：用户从最近任务里划掉 App 时，系统会顺手杀掉服务。
     * 原来没有任何回调 → 服务死了，看门狗线程也跟着死（它们在同一条命里），
     * 网关断了就再没东西把它拉起来。这里重新拉一次服务，靠 START_STICKY 兜底。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            Boot.trace(this, "任务被划掉 → 重新拉起网关服务")
            val i = Intent(this, GatewayService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (t: Throwable) {
            Boot.trace(this, "划掉后重拉失败: " + t.message)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun acquireWake() {
        if (wake == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ywzj:gateway")
            wake?.setReferenceCounted(false)
        }
        try { if (wake?.isHeld != true) wake?.acquire(12 * 60 * 60 * 1000L) } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        try { wake?.release(); wake = null } catch (_: Throwable) {}
        super.onDestroy()
    }
}

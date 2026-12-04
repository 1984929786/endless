package com.xundao.yongwuzhijing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * GatewayService —— 让 node 网关在锁屏 / 后台存活的前台服务。
 *
 * 【为什么必须有这个（2026-11-22 根因修复）】
 * 之前网关是在 Activity 里 ProcessBuilder 直接拉起的普通子进程。Android 的进程优先级里
 * 这种进程属于「cached/background」，一旦锁屏或内存紧张就被冻结、被华为省电策略杀掉。
 * 表现就是：文件释放到一半断了、网关启动一阵就死、每次都要从头来。
 *
 * 对照：能正常跑的 com.xundao.openclaw 同时具备
 *   WAKE_LOCK / FOREGROUND_SERVICE / REQUEST_IGNORE_BATTERY_OPTIMIZATIONS / RECEIVE_BOOT_COMPLETED
 * 我们之前只有 INTERNET。这不是打包问题，是进程生存问题。
 *
 * 本服务做三件事：
 *   1. startForeground 提升进程优先级（用户可见通知）
 *   2. 持有一个 PARTIAL_WAKE_LOCK，锁屏时 CPU 不停
 *   3. 网关进程本身仍由 GatewayLauncher 管理，这里只负责「活着」
 */
class GatewayService : Service() {

    companion object {
        const val CHANNEL_ID = "ywzj_gateway"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.xundao.yongwuzhijing.STOP_GATEWAY"
        // 2026-12-05：诊断用——告诉界面服务到底拉起过没有
        @Volatile var launched = false

        fun start(ctx: Context) {
            val i = Intent(ctx, GatewayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, GatewayService::class.java))
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    // 2026-12-05：看门狗
    @Volatile private var watchdog: Thread? = null
    @Volatile private var stopped = false
    @Volatile private var quickDeaths = 0
    @Volatile private var lastDeath = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        launched = true
        createChannel()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("网关运行中")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }

        // PARTIAL_WAKE_LOCK：锁屏后 CPU 继续跑，屏幕可以关。
        // 这是 node 网关能活过锁屏的关键。不设 timeout，由服务生命周期兜住。
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ywzj:gateway")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire()
            Boot.trace(this, "前台服务已启动，WAKE_LOCK 已持有")
        } catch (t: Throwable) {
            Boot.trace(this, "WAKE_LOCK 申请失败（不影响启动）: ${t.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureWatchdog()
        return START_STICKY
    }

    /**
     * 2026-12-05：看门狗。道友实测「重启又掉，每次拉起就立马掉」——网关进程死了没人管。
     * 现在前台服务存活期间每 15 秒看一眼：
     *   - 进程死且不是用户手动停 → 立即重启（不是等下一次打开 App）
     *   - 连续两次间隔 < 90 秒的死亡 → 停止自动重启，只报日志，避免无限 crash-loop 耗电耗流量
     * 重启动作由 GatewayLauncher.start() 自己完成（它内部幂等，并能记录退出码）。
     */
    private fun ensureWatchdog() {
        if (watchdog != null) return
        watchdog = Thread({
            while (!stopped) {
                try {
                    Thread.sleep(15000)
                    if (stopped) break
                    val gw = GatewayLauncher.get(this)
                    if (gw.isStarting) continue
                    if (!gw.procAlive()) {
                        val t = System.currentTimeMillis()
                        val quick = t - lastDeath < 90_000L
                        lastDeath = t
                        if (quick && quickDeaths >= 2) {
                            Boot.trace(this, "看门狗：连续快速退出，停止自动重启（会让用户看到崩溃日志）")
                            continue
                        }
                        if (quick) quickDeaths++ else quickDeaths = 0
                        Boot.trace(this, "看门狗：检测到网关进程死亡，立即重启")
                        gw.start()
                    } else {
                        quickDeaths = 0
                    }
                } catch (_: InterruptedException) { break } catch (_: Throwable) {}
            }
        }, "gw-watchdog")
        watchdog?.isDaemon = true
        watchdog?.start()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "网关运行", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    override fun onDestroy() {
        launched = false
        stopped = true
        watchdog?.interrupt()
        watchdog = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
        Boot.trace(this, "前台服务已停止，WAKE_LOCK 已释放")
        super.onDestroy()
    }
}

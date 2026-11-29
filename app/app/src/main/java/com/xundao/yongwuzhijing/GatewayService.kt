package com.xundao.yongwuzhijing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * 网关前台服务：锁屏后防止进程被杀
 * 通道：永无止境·网关保活
 */
class GatewayService : Service() {

    companion object {
        private const val CHANNEL_ID = "ywzj_gateway"
        private const val NOTIF_ID = 1001
    }

    override fun onCreate() {
        super.onCreate()
        Boot.trace(this, "GatewayService.onCreate")
        createChannel()
        startForeground(NOTIF_ID, buildNotification("永无止境 · 网关运行中"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Boot.trace(this, "GatewayService.onStartCommand")
        return START_STICKY
    }

    override fun onDestroy() {
        Boot.trace(this, "GatewayService.onDestroy")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "永无止境·网关保活",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 OpenClaw 网关在后台运行"
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("永无止境")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_taiji)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}

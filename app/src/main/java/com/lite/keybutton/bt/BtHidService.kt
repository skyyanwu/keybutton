/*
 * 作者：sky言午
 */

package com.lite.keybutton.bt

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.lite.keybutton.MainActivity
import com.lite.keybutton.R

/**
 * 蓝牙模式的前台服务：只为「保活 + 承载 BLE HID 外设」。
 *
 * BLE 广播和 GATT Server 必须在进程存活期间持续运行，否则切到后台被回收后
 * 主机就会断连。所以蓝牙键鼠模式也像键盘/鼠标悬浮窗一样，用常驻前台服务托住。
 */
class BtHidService : Service() {

    companion object {
        private const val CHANNEL_ID = "bt_hid_channel"
        private const val NOTIFY_ID = 21

        /** 同进程静态标志，供主界面按钮状态判断 */
        @Volatile
        private var alive = false

        fun isRunning(): Boolean = alive

        fun start(ctx: Context) {
            val i = Intent(ctx, BtHidService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, BtHidService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
        startAsForeground()
        if (!BtHidManager.enabled) {
            BtHidManager.start(this)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 被系统杀掉后自动重建：重新拉起广播
        if (!BtHidManager.enabled) {
            BtHidManager.start(this)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        BtHidManager.stop()
        alive = false
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "蓝牙键鼠服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_key)
            .setContentTitle("蓝牙键鼠模式运行中")
            .setContentText("本机正在作为蓝牙键盘鼠标，供 ${BtHidManager.deviceName} 连接")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        startForeground(NOTIFY_ID, notification)
    }
}

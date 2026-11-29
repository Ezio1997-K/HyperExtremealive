package com.frederic22.hyperextreme.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.frederic22.hyperextreme.BuildConfig
import com.frederic22.hyperextreme.MainActivity
import com.frederic22.hyperextreme.R
import com.frederic22.hyperextreme.data.LogCaptureManager

/**
 * 日志录制前台保活服务：
 * 录制期间常驻通知栏提示“正在录制日志”，并提供一键「停止并打包」快捷操作。
 */
class LogCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_AND_EXPORT -> {
                LogCaptureManager.stopAndExport(this)
                return START_NOT_STICKY
            }
            ACTION_STOP_SELF -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val notification = buildNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "日志录制",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "手动抓日志运行期间的前台保活提示"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, LogCaptureService::class.java).apply {
            action = ACTION_STOP_AND_EXPORT
        }
        val stopPi = PendingIntent.getService(
            this,
            1002,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAction = Notification.Action.Builder(
            null,
            "停止并打包",
            stopPi,
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("正在录制日志")
            .setContentText("HyperExtreme 正在后台抓取系统与模块日志")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(stopAction)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "hyperextreme_log_capture"
        private const val NOTIFICATION_ID = 41001
        private const val ACTION_START = BuildConfig.APPLICATION_ID + ".action.LOG_CAPTURE_START"
        private const val ACTION_STOP_SELF = BuildConfig.APPLICATION_ID + ".action.LOG_CAPTURE_STOP_SELF"
        private const val ACTION_STOP_AND_EXPORT =
            BuildConfig.APPLICATION_ID + ".action.LOG_CAPTURE_STOP_AND_EXPORT"

        fun start(ctx: Context) {
            runCatching {
                val intent = Intent(ctx.applicationContext, LogCaptureService::class.java).apply {
                    action = ACTION_START
                }
                ctx.applicationContext.startForegroundService(intent)
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                val intent = Intent(ctx.applicationContext, LogCaptureService::class.java).apply {
                    action = ACTION_STOP_SELF
                }
                ctx.applicationContext.stopService(intent)
            }
        }
    }
}

package com.autorecdav.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.autorecdav.R
import com.autorecdav.service.RecordingService
import com.autorecdav.ui.MainActivity
import com.autorecdav.util.AppLogger
import com.autorecdav.util.SecurePrefs

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        AppLogger.init(context)
        val config = SecurePrefs(context).loadConfig()
        if (!config.autoStartOnBoot) return

        try {
            AppLogger.log("BOOT", "检测到系统事件 ($action)，尝试自动启动录音服务")
            RecordingService.start(context)
        } catch (e: Exception) {
            // Android 14/15 限制从后台广播直接启动 microphone 类型前台服务时，发出高优通知供用户一键恢复
            AppLogger.log("BOOT", "系统限制后台自启麦克风 (${e.javaClass.simpleName})，已推送一键恢复通知")
            showTapToResumeNotification(context)
        }
    }

    private fun showTapToResumeNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            RecordingService.CHANNEL_ALERT,
            "存储与异常告警",
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(channel)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_AUTO_START, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            301,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(context, RecordingService.CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("设备已重启 · 点击恢复全天候录音")
            .setContentText("受 Android 后台麦克风限制，请轻点此通知一键续录。")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(302, notif)
    }
}

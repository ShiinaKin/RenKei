package io.sakurasou.renkei.call.bridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import io.sakurasou.renkei.MainActivity
import io.sakurasou.renkei.R

internal object CallBridgeNotificationFactory {
    const val CHANNEL_ID = "voice_call_bridge"
    const val NOTIFICATION_ID = 1002

    fun createNotification(
        context: Context,
        callerNumber: String,
        stopAction: String,
    ): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "语音通话转发", NotificationManager.IMPORTANCE_HIGH),
        )
        val openIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val stopIntent =
            PendingIntent.getService(
                context,
                1,
                Intent(context, CallBridgeService::class.java).setAction(stopAction),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_security)
            .setContentTitle("RenKei 语音通话转发中")
            .setContentText("当前会话：$callerNumber")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "结束转发", stopIntent).build())
            .build()
    }

    fun foregroundServiceType(context: Context): Int {
        val hasRecordAudio =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        return if (hasRecordAudio) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        }
    }
}

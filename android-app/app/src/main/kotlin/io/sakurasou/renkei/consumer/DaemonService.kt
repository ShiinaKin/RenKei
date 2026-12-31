package io.sakurasou.renkei.consumer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import io.sakurasou.renkei.MainActivity
import io.sakurasou.renkei.R
import io.sakurasou.renkei.root.KsuKeepAliveManager
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@AndroidEntryPoint
class DaemonService : Service() {
    enum class State { STOPPED, RUNNING, NOTIFICATIONS_DISABLED, START_FAILED }

    @Inject
    lateinit var listener: EventDatabaseListener

    @Inject
    lateinit var ksuKeepAliveManager: KsuKeepAliveManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (intent?.action == ACTION_STOP) {
            ksuKeepAliveManager.disableAsyncOnDaemonStopped()
            stopSelf()
            START_NOT_STICKY
        } else {
            startDaemonForeground()
        }

    private fun startDaemonForeground(): Int =
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            ensureNotificationChannel(manager)
            if (!areNotificationsAllowed(this)) {
                // Satisfy startForegroundService contract before stopping to prevent timeout crashes.
                startForeground(NOTIFICATION_ID, notification())
                status.value = State.NOTIFICATIONS_DISABLED
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                START_NOT_STICKY
            } else {
                startForeground(NOTIFICATION_ID, notification())
                // Reuse the application listener and its retry timer.
                listener.notifyNewEvent()
                status.value = State.RUNNING
                START_STICKY
            }
        }.getOrElse { error ->
            reportFailure(error)
            stopSelf()
            START_NOT_STICKY
        }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        status.compareAndSet(State.RUNNING, State.STOPPED)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, DaemonService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_security)
            .setContentTitle("RenKei 转发守护已开启")
            .setContentText("正在后台处理短信和来电提醒")
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "停止守护", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "forwarding"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "io.sakurasou.renkei.STOP_FORWARDING_SERVICE"
        private val status = MutableStateFlow(State.STOPPED)
        val state = status.asStateFlow()

        fun areNotificationsAllowed(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            ensureNotificationChannel(manager)
            return manager.areNotificationsEnabled() &&
                manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, DaemonService::class.java)
            if (enabled) {
                if (!areNotificationsAllowed(context)) {
                    status.value = State.NOTIFICATIONS_DISABLED
                    return
                }
                runCatching {
                    context.startForegroundService(intent)
                }.onFailure { error ->
                    reportFailure(error)
                }
            } else {
                context.stopService(intent)
            }
        }

        private fun ensureNotificationChannel(manager: NotificationManager) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "转发守护", NotificationManager.IMPORTANCE_LOW),
            )
        }

        private fun reportFailure(error: Throwable) {
            Log.e("DaemonService", "Unable to start foreground service", error)
            status.value = State.START_FAILED
        }
    }
}

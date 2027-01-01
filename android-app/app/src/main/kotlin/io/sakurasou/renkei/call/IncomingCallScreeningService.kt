package io.sakurasou.renkei.call

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import io.sakurasou.renkei.R
import io.sakurasou.renkei.call.bridge.CallBridgeService
import io.sakurasou.renkei.common.ContactNameResolver
import io.sakurasou.renkei.common.formatContactDisplay
import io.sakurasou.renkei.consumer.EventDatabaseListener
import io.sakurasou.renkei.data.SettingsRepository
import io.sakurasou.renkei.module.IoDispatcher
import io.sakurasou.renkei.module.dao.IncomingCallEventDAO
import io.sakurasou.renkei.module.entity.BaseEvent
import io.sakurasou.renkei.module.entity.IncomingCallEvent
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@AndroidEntryPoint
class IncomingCallScreeningService : CallScreeningService() {
    @Inject
    lateinit var incomingCallEventDAO: IncomingCallEventDAO

    @Inject
    lateinit var eventDatabaseListener: EventDatabaseListener

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var contactNameResolver: ContactNameResolver

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onScreenCall(callDetails: Call.Details) {
        if (callDetails.callDirection != Call.Details.DIRECTION_INCOMING) return

        respondToCall(
            callDetails,
            CallResponse
                .Builder()
                .setDisallowCall(false)
                .setRejectCall(false)
                .setSilenceCall(false)
                .build(),
        )

        val callerNumber = callDetails.callerNumber()
        val receivedAt = callDetails.creationTimeMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        persistIncomingCall(callerNumber, receivedAt, callDetails.creationTimeMillis)
    }

    private fun persistIncomingCall(
        callerNumber: String,
        receivedAt: Long,
        telecomCreatedAt: Long,
    ) {
        CoroutineScope(SupervisorJob() + ioDispatcher).launch {
            val callerName = contactNameResolver.resolveDisplayName(callerNumber)
            val receipt =
                IncomingCallReceipt(
                    receivedAtEpochMillis = receivedAt,
                    callerNumber = callerNumber,
                    callerName = callerName,
                )
            IncomingCallReceiptStore.record(applicationContext, receipt)
            showDebugNotification(applicationContext, receipt)

            val settings = runCatching { settingsRepository.settings.first() }.getOrNull()
            val bridgeEnabled = settings != null && settings.callForwardingEnabled && settings.token.isNotBlank()
            runCatching {
                val event = IncomingCallEvent(
                    number = receipt.callerNumber,
                    status = if (bridgeEnabled) BaseEvent.Status.BRIDGING else BaseEvent.Status.WAITING,
                    nextRetryAt =
                        if (bridgeEnabled) System.currentTimeMillis() + BRIDGE_RECOVERY_TIMEOUT_MILLIS else 0L,
                    createdTime = receipt.receivedAtEpochMillis,
                )
                val id = incomingCallEventDAO.save(event)
                val bridgeStarted =
                    bridgeEnabled &&
                        CallBridgeService.startForIncomingCall(
                            applicationContext,
                            receipt.callerNumber,
                            id,
                            event.eventId,
                            telecomCreatedAt,
                            receipt.callerName,
                        )
                if (!bridgeStarted) {
                    if (bridgeEnabled) incomingCallEventDAO.finishBridge(id, BaseEvent.Status.WAITING)
                    eventDatabaseListener.notifyNewEvent()
                }
            }.onFailure { error ->
                Log.e(TAG, "Failed to persist incoming call", error)
            }
        }
    }

    private fun showDebugNotification(
        context: Context,
        receipt: IncomingCallReceipt,
    ) {
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(
            NotificationChannel(
                DEBUG_CHANNEL_ID,
                "来电监听调试",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "用于确认 RenKei 已收到系统来电事件"
            },
        )

        val notification =
            NotificationCompat
                .Builder(context, DEBUG_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("RenKei 检测到来电")
                .setContentText(formatContactDisplay(receipt.callerNumber, receipt.callerName))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()

        NotificationManagerCompat
            .from(context)
            .notify(receipt.receivedAtEpochMillis.hashCode(), notification)
    }

    private fun Call.Details.callerNumber(): String {
        if (handlePresentation != TelecomManager.PRESENTATION_ALLOWED) {
            return IncomingCallReceiptStore.UNKNOWN_CALLER
        }

        return handle
            ?.schemeSpecificPart
            ?.takeIf(String::isNotBlank)
            ?: IncomingCallReceiptStore.UNKNOWN_CALLER
    }

    private companion object {
        const val TAG = "IncomingCallService"
        const val DEBUG_CHANNEL_ID = "incoming_call_debug"
        const val BRIDGE_RECOVERY_TIMEOUT_MILLIS = 60_000L
    }
}

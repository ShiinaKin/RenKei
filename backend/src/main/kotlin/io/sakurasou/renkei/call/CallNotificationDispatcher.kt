package io.sakurasou.renkei.call

import io.sakurasou.renkei.config.BarkConfig
import io.sakurasou.renkei.model.dao.message.Delivery
import io.sakurasou.renkei.model.dao.message.MessageDAOImpl
import io.sakurasou.renkei.model.dao.message.Outcome
import io.sakurasou.renkei.model.entity.message.Message
import io.sakurasou.renkei.model.dao.notification.NotificationTargetDAO
import io.sakurasou.renkei.model.dao.relation.SubcribeRelationDAO
import io.sakurasou.renkei.model.entity.device.DevicePlatform
import io.sakurasou.renkei.model.entity.notification.NotificationProvider
import io.sakurasou.renkei.notification.bark.BarkNotification
import io.sakurasou.renkei.notification.bark.BarkNotifier
import io.sakurasou.renkei.notification.bark.BarkPushResult
import io.sakurasou.renkei.util.logReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory

data class CallDeliverySummary(val accepted: Int, val queued: Int)

class CallNotificationDispatcher(
    private val subscribeRelationDAO: SubcribeRelationDAO,
    private val notificationTargetDAO: NotificationTargetDAO,
    private val barkNotifier: BarkNotifier,
    private val barkConfig: BarkConfig? = null,
    private val messageStore: MessageDAOImpl? = null,
) {
    private val logger = LoggerFactory.getLogger(CallNotificationDispatcher::class.java)

    suspend fun notifyIncomingCall(
        publisherDeviceId: String,
        sessionId: String,
        callerNumber: String,
        webTokenFor: suspend (String) -> String?,
        eventId: String? = null,
        callerName: String? = null,
    ): CallDeliverySummary =
        coroutineScope {
            val now = System.currentTimeMillis()
            val callerLabel = formatCallerLabel(callerNumber, callerName)
            val jobs: Map<String, Delivery?> = if (eventId != null && messageStore != null) {
                val message = Message(
                    deviceUniqueID = publisherDeviceId,
                    title = callerLabel,
                    previewContent = "来电",
                    content = "来电",
                    timestamp = now,
                )
                val lease = maxOf(120_000L, (barkConfig?.requestTimeout?.toMillis() ?: 0L) + 30_000L)
                messageStore.reserveCall(message, eventId, lease).associateBy { it.subscriber }
            } else {
                // Tests and older clients do not carry a persisted incoming-call ID.
                subscribeRelationDAO.getSubcribers(publisherDeviceId)
                    .filter { (_, platform) -> platform == DevicePlatform.IOS }
                    .associate { it.first to null }
            }

            val results = jobs.map { (subscriberId, job) ->
                async {
                    val outcome = sendOne(publisherDeviceId, subscriberId, job) {
                        val token = webTokenFor(subscriberId) ?: return@sendOne null
                        incomingNotification(callerLabel, sessionId, token, job, now)
                    }
                    if (job != null) checkNotNull(messageStore).acknowledge(job, outcome)
                    outcome
                }
            }.awaitAll()
            CallDeliverySummary(
                accepted = results.count { it == Outcome.SENT },
                queued = if (eventId != null && messageStore != null) results.count { it == Outcome.RETRY } else 0,
            )
        }

    private fun incomingNotification(
        callerLabel: String,
        sessionId: String,
        token: String,
        job: Delivery?,
        now: Long,
    ): BarkNotification {
        val url = barkConfig?.callURL(token)?.toString()
        return BarkNotification(
            title = "来电：$callerLabel",
            body = if (url != null) {
                "点击打开 RenKei 实时语音通话页接听或忽略"
            } else {
                "收到来自 $callerLabel 的来电（未配置 BARK_PUBLIC_BASE_URL，无法附带通话链接）"
            },
            url = url,
            group = barkConfig?.callGroup,
            icon = barkConfig?.callIcon?.toString(),
            suppressDefaultIcon = barkConfig != null && barkConfig.callIcon == null,
            call = true,
            level = "timeSensitive",
            idempotencyKey = job?.deliveryKey(now),
            notificationId = if (job == null) "renkei-call-$sessionId" else "renkei-message-" + job.messageId,
        )
    }

    private suspend fun sendOne(
        publisher: String,
        subscriber: String,
        job: Delivery?,
        notification: suspend () -> BarkNotification?,
    ): Outcome {
        return try {
            if (job != null && !subscribeRelationDAO.isSubscribed(publisher, subscriber)) return Outcome.SKIPPED
            val key = notificationTargetDAO.getTarget(subscriber, NotificationProvider.BARK)
                ?: return Outcome.SKIPPED
            val push = notification() ?: return Outcome.SKIPPED
            when (val result = barkNotifier.notifyNewMessage(key, job?.messageId ?: CALL_PUSH_ID, push)) {
                is BarkPushResult.Accepted -> Outcome.SENT
                is BarkPushResult.Rejected -> if (result.isRetryable) Outcome.RETRY else Outcome.FAILED
                BarkPushResult.Disabled -> Outcome.SKIPPED
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.warn("Failed to push call notification: subscriberRef={}", logReference(subscriber), error)
            Outcome.RETRY
        }
    }

    private companion object {
        const val CALL_PUSH_ID = 0L

        fun formatCallerLabel(
            callerNumber: String,
            callerName: String?,
        ): String {
            val number = callerNumber.trim().ifBlank { "未知号码" }
            val name = callerName?.trim()?.takeIf { it.isNotBlank() && it != number }
            return if (name != null) "$name ($number)" else number
        }
    }
}

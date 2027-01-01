package io.sakurasou.renkei.notification

import io.sakurasou.renkei.config.BarkConfig
import io.sakurasou.renkei.db.DatabaseSingleton
import io.sakurasou.renkei.model.dao.message.acknowledgeDelivery
import io.sakurasou.renkei.model.dao.message.Delivery
import io.sakurasou.renkei.model.dao.message.MessageDAO
import io.sakurasou.renkei.model.dao.message.NotificationOutbox
import io.sakurasou.renkei.model.dao.message.Outcome
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.model.dao.message.MessageAccessTokenDAO
import io.sakurasou.renkei.model.dao.notification.NotificationTargetDAO
import io.sakurasou.renkei.model.dao.relation.SubcribeRelationDAO
import io.sakurasou.renkei.model.entity.notification.NotificationProvider
import io.sakurasou.renkei.notification.bark.BarkNotifier
import io.sakurasou.renkei.notification.bark.BarkNotification
import io.sakurasou.renkei.notification.bark.BarkPushResult
import io.sakurasou.renkei.util.logReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

class MessageNotification(
    private val subscribeRelationDAO: SubcribeRelationDAO,
    private val notificationTargetDAO: NotificationTargetDAO,
    private val barkNotifier: BarkNotifier,
    private val messageAccessTokenDAO: MessageAccessTokenDAO? = null,
    private val barkConfig: BarkConfig? = null,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(MessageNotification::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    fun wake() {
        wakeups.trySend(Unit)
    }

    fun start(messages: MessageDAO) {
        val lease = maxOf(120_000L, (barkConfig?.requestTimeout?.toMillis() ?: 0L) + 30_000L)
        scope.launch {
            while (isActive) {
                try {
                    val job = DatabaseSingleton.dbQuery { NotificationOutbox.claim(System.currentTimeMillis(), lease) }
                    if (job == null) {
                        withTimeoutOrNull(5_000L) { wakeups.receive() }
                        continue
                    }
                    val outcome = deliver(job, messages)
                    acknowledgeDelivery(job, outcome)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    logger.error("Notification outbox unavailable", error)
                    delay(5_000L)
                }
            }
        }
    }

    internal suspend fun deliver(job: Delivery, messages: MessageDAO): Outcome {
        return try {
            val message = messages.getMessageById(job.messageId) ?: return Outcome.SKIPPED
            if (!subscribeRelationDAO.isSubscribed(message.deviceUniqueID, job.subscriber)) return Outcome.SKIPPED
            notifyBarkTarget(job.subscriber, job.messageId, message.title, message.content, job.category, job.deliveryKey(message.timestamp))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.warn("Delivery failed for message {}", job.messageId, error)
            Outcome.RETRY
        }
    }

    private suspend fun notifyBarkTarget(
        subscriberDeviceID: String,
        messageID: Long,
        title: String,
        content: String,
        category: MessageCategory?,
        key: String,
    ): Outcome {
        val deviceKey =
            notificationTargetDAO.getTarget(subscriberDeviceID, NotificationProvider.BARK)
                ?: run {
                    logger.warn("No Bark target registered: subscriberRef={}", logReference(subscriberDeviceID))
                    return Outcome.SKIPPED
                }

        val notification = buildNotification(subscriberDeviceID, messageID, title, content, category)
            .copy(idempotencyKey = key)

        return when (val result = barkNotifier.notifyNewMessage(deviceKey, messageID, notification)) {
            is BarkPushResult.Accepted -> Outcome.SENT
            is BarkPushResult.Rejected -> if (result.isRetryable) Outcome.RETRY else Outcome.FAILED
            BarkPushResult.Disabled -> Outcome.SKIPPED
        }
    }

    private suspend fun buildNotification(
        subscriberDeviceID: String,
        messageID: Long,
        title: String,
        content: String,
        category: MessageCategory?,
    ): BarkNotification {
        val (group, icon, suppressDefaultIcon) = resolveRouting(category)

        if (Json.encodeToString(content).toByteArray(Charsets.UTF_8).size <= MAX_INLINE_CONTENT_BYTES) {
            return BarkNotification(
                body = content,
                title = title,
                group = group,
                icon = icon,
                suppressDefaultIcon = suppressDefaultIcon,
            )
        }

        val config =
            barkConfig
                ?: return BarkNotification(
                    body = utf8Prefix(content, MAX_INLINE_CONTENT_BYTES),
                    title = title,
                    group = group,
                    icon = icon,
                    suppressDefaultIcon = suppressDefaultIcon,
                )
        val tokenDAO =
            messageAccessTokenDAO
                ?: return BarkNotification(
                    body = utf8Prefix(content, MAX_INLINE_CONTENT_BYTES),
                    title = title,
                    group = group,
                    icon = icon,
                    suppressDefaultIcon = suppressDefaultIcon,
                )
        val expiresAt = Math.addExact(System.currentTimeMillis(), config.messageLinkTTL.toMillis())
        val token = tokenDAO.issue(messageID, subscriberDeviceID, expiresAt)
        logger.info(
            "Issued one-time long-message link: messageId={}, subscriberRef={}, expiresAt={}",
            messageID,
            logReference(subscriberDeviceID),
            expiresAt,
        )
        return BarkNotification(
            body = utf8Prefix(content, LONG_MESSAGE_PREVIEW_BYTES) + "\n\n点击查看并复制全文",
            url = config.messageURL(token).toString(),
            title = title,
            group = group,
            icon = icon,
            suppressDefaultIcon = suppressDefaultIcon,
        )
    }

    private fun resolveRouting(category: MessageCategory?): Triple<String?, String?, Boolean> {
        val config = barkConfig ?: return Triple(null, null, false)
        return when (category) {
            MessageCategory.CALL ->
                Triple(config.callGroup, config.callIcon?.toString(), config.callIcon == null)
            MessageCategory.TEST ->
                Triple(config.group, config.icon?.toString(), config.icon == null)
            MessageCategory.SMS, null ->
                Triple(config.smsGroup, config.smsIcon?.toString(), config.smsIcon == null)
        }
    }

    private fun utf8Prefix(
        value: String,
        maxBytes: Int,
    ): String {
        var usedBytes = 0
        var endIndex = 0
        while (endIndex < value.length) {
            val codePoint = value.codePointAt(endIndex)
            val characterBytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
            if (usedBytes + characterBytes > maxBytes) break
            usedBytes += characterBytes
            endIndex += Character.charCount(codePoint)
        }
        return value.substring(0, endIndex)
    }

    override fun close() {
        scope.cancel()
    }

    private companion object {
        const val MAX_INLINE_CONTENT_BYTES = 2 * 1024
        const val LONG_MESSAGE_PREVIEW_BYTES = 180
    }
}

package io.sakurasou.renkei.call

import io.sakurasou.renkei.config.BarkConfig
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

class CallNotificationDispatcher(
    private val subscribeRelationDAO: SubcribeRelationDAO,
    private val notificationTargetDAO: NotificationTargetDAO,
    private val barkNotifier: BarkNotifier,
    private val barkConfig: BarkConfig? = null,
) {
    private val logger = LoggerFactory.getLogger(CallNotificationDispatcher::class.java)

    suspend fun notifyIncomingCall(
        publisherDeviceId: String,
        sessionId: String,
        callerNumber: String,
        webToken: String,
    ): Int =
        coroutineScope {
            val subscribers =
                subscribeRelationDAO
                    .getSubcribers(publisherDeviceId)
                    .filter { (_, platform) -> platform == DevicePlatform.IOS }

            val callUrl = barkConfig?.callURL(webToken)?.toString()
            val notification =
                BarkNotification(
                    title = "来电：$callerNumber",
                    body =
                        if (callUrl != null) {
                            "点击打开 RenKei 实时语音通话页接听或拒接"
                        } else {
                            "收到来自 $callerNumber 的来电（未配置 BARK_PUBLIC_BASE_URL，无法附带通话链接）"
                        },
                    url = callUrl,
                    group = barkConfig?.callGroup,
                    icon = barkConfig?.callIcon?.toString(),
                    suppressDefaultIcon = barkConfig != null && barkConfig.callIcon == null,
                    call = true,
                    level = "timeSensitive",
                    notificationId = "renkei-call-$sessionId",
                )

            subscribers
                .map { (subscriberId, _) ->
                    async {
                        val deviceKey =
                            notificationTargetDAO.getTarget(subscriberId, NotificationProvider.BARK)
                                ?: return@async false
                        runCatching {
                            val result = barkNotifier.notifyNewMessage(deviceKey, CALL_PUSH_ID, notification)
                            result is BarkPushResult.Accepted
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            logger.warn(
                                "Failed to push call notification: sessionId={}, subscriberRef={}",
                                sessionId.take(8),
                                logReference(subscriberId),
                                error,
                            )
                        }.getOrDefault(false)
                    }
                }.awaitAll()
                .count { it }
        }

    private companion object {
        const val CALL_PUSH_ID = 0L
    }
}

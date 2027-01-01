package io.sakurasou.renkei.di

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.sakurasou.renkei.call.CallNotificationDispatcher
import io.sakurasou.renkei.call.CallSessionManager
import io.sakurasou.renkei.call.quic.CallQuicServer
import io.sakurasou.renkei.config.loadBarkConfig
import io.sakurasou.renkei.config.loadCallForwardingConfig
import io.sakurasou.renkei.util.JwtUtils
import io.sakurasou.renkei.model.dao.device.DeviceDAO
import io.sakurasou.renkei.model.dao.device.DeviceDAOImpl
import io.sakurasou.renkei.model.dao.message.MessageDAO
import io.sakurasou.renkei.model.dao.message.MessageDAOImpl
import io.sakurasou.renkei.model.dao.message.MessageAccessTokenDAO
import io.sakurasou.renkei.model.dao.message.SqlMessageAccessTokenDAO
import io.sakurasou.renkei.model.dao.notification.NotificationTargetDAO
import io.sakurasou.renkei.model.dao.notification.SqlNotificationTargetDAO
import io.sakurasou.renkei.model.dao.relation.SubcribeRelationDAO
import io.sakurasou.renkei.model.dao.relation.SubcribeRelationDAOImpl
import io.sakurasou.renkei.notification.MessageNotification
import io.sakurasou.renkei.notification.bark.BarkClient
import io.sakurasou.renkei.notification.bark.BarkNotifier
import io.sakurasou.renkei.notification.bark.DisabledBarkNotifier
import org.slf4j.LoggerFactory

object InstanceCenter {
    private var notification: MessageNotification? = null
    private var barkNotifier: BarkNotifier? = null
    private var callSessionManager: CallSessionManager? = null
    private var callQuicServer: CallQuicServer? = null

    fun init(application: Application) {
        val barkConfig = application.loadBarkConfig()
        val callConfig = application.loadCallForwardingConfig()
        diOperation {
            regist<DeviceDAO> { DeviceDAOImpl() }
            regist { MessageDAOImpl() }
            regist<MessageDAO> { it.get<MessageDAOImpl>() }
            regist<MessageAccessTokenDAO> { SqlMessageAccessTokenDAO() }
            regist<SubcribeRelationDAO> { SubcribeRelationDAOImpl() }
            regist<NotificationTargetDAO> { SqlNotificationTargetDAO() }
            regist<BarkNotifier> {
                barkConfig?.let(::BarkClient) ?: DisabledBarkNotifier
            }
            regist { CallSessionManager(callConfig) }
            regist { scope ->
                CallNotificationDispatcher(
                    messageStore = scope.get(),
                    subscribeRelationDAO = scope.get(),
                    notificationTargetDAO = scope.get(),
                    barkNotifier = scope.get(),
                    barkConfig = barkConfig,
                )
            }
            regist { scope ->
                MessageNotification(
                    subscribeRelationDAO = scope.get(),
                    notificationTargetDAO = scope.get(),
                    barkNotifier = scope.get(),
                    messageAccessTokenDAO = scope.get(),
                    barkConfig = barkConfig,
                )
            }
        }
        notification = DIManager.getDIInstance().get<MessageNotification>().also { it.start(DIManager.getDIInstance().get()) }
        barkNotifier = DIManager.getDIInstance().get()
        callSessionManager = DIManager.getDIInstance().get()
        callQuicServer =
            callConfig.quic?.let { quicConfig ->
                CallQuicServer
                    .fromConfig(
                        config = quicConfig,
                        sessionManager = requireNotNull(callSessionManager),
                        jwtVerifier = JwtUtils.verifier(),
                    ).start()
            }
        logger.info(
            "Application dependencies initialized: barkEnabled={}, barkHost={}, callQuicEnabled={}",
            barkConfig != null,
            barkConfig?.baseURL?.host ?: "disabled",
            callQuicServer != null,
        )
    }

    fun close() {
        callQuicServer?.close()
        notification?.close()
        callSessionManager?.close()
        (barkNotifier as? AutoCloseable)?.close()
        callQuicServer = null
        notification = null
        callSessionManager = null
        barkNotifier = null
        logger.info("Application dependencies closed")
    }

    private val logger = LoggerFactory.getLogger(InstanceCenter::class.java)
}

fun Application.configureDependencies() {
    InstanceCenter.init(this)
    monitor.subscribe(ApplicationStopped) {
        InstanceCenter.close()
    }
}

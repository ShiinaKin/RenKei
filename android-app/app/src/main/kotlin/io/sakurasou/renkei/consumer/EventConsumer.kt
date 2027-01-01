package io.sakurasou.renkei.consumer

import io.sakurasou.renkei.common.ContactNameResolver
import io.sakurasou.renkei.common.formatContactDisplay
import io.sakurasou.renkei.crypto.CryptoKeyRepository
import io.sakurasou.renkei.data.SettingsRepository
import io.sakurasou.renkei.module.entity.IncomingCallEvent
import io.sakurasou.renkei.module.entity.SMSEvent
import io.sakurasou.renkei.network.RenkeiClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * @author Shiina Kin
 * 2026/8/19 00:03
 */
@Singleton
class EventConsumer
@Inject
constructor(
    private val settingsRepository: SettingsRepository,
    private val cryptoKeyRepository: CryptoKeyRepository,
    private val renkeiClient: RenkeiClient,
    private val contactNameResolver: ContactNameResolver,
) {
    suspend fun isRegistered(): Boolean = settingsRepository.settings.first().token.isNotBlank()

    suspend fun onSMSEvent(event: SMSEvent) {
        val displayTitle = formatContactDisplay(event.number, contactNameResolver.resolveDisplayName(event.number))
        send(
            eventId = event.eventId,
            title = displayTitle,
            content = event.message,
            category = CATEGORY_SMS,
        )
    }

    suspend fun onIncomingCallEvent(event: IncomingCallEvent) {
        val displayTitle = formatContactDisplay(event.number, contactNameResolver.resolveDisplayName(event.number))
        send(
            eventId = event.eventId,
            title = displayTitle,
            content = "来电",
            category = CATEGORY_CALL,
        )
    }

    suspend fun sendSimulatedNotification() {
        send(
            title = "RenKei 模拟通知",
            content = "这是一条从 Android 端发出的端到端测试消息。",
            category = CATEGORY_TEST,
        )
    }

    private suspend fun send(
        title: String,
        content: String,
        category: String,
        eventId: String? = null,
    ) {
        val settings = settingsRepository.settings.first()
        if (settings.token.isBlank()) throw RegistrationRequired()
        val payload = Json.encodeToString(ReportedMessage(title, content, category, eventId))
        val cipherText = cryptoKeyRepository.encryptWithPrivateKey(payload)
        renkeiClient.sendMessage(settings, settings.token, cipherText)
    }

    private companion object {
        const val CATEGORY_SMS = "SMS"
        const val CATEGORY_CALL = "CALL"
        const val CATEGORY_TEST = "TEST"
    }
}

@Serializable
internal data class ReportedMessage(
    val title: String,
    val content: String,
    val category: String,
    val eventId: String? = null,
)

internal class RegistrationRequired : IllegalStateException("设备尚未注册")

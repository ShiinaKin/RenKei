package io.sakurasou.renkei.model.dao.message

import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.db.DatabaseSingleton
import io.sakurasou.renkei.model.dao.device.Devices
import io.sakurasou.renkei.model.dao.relation.SubcribeRelation
import io.sakurasou.renkei.model.entity.device.DevicePlatform
import io.sakurasou.renkei.model.entity.message.Message
import java.sql.SQLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.jdbc.Database
import io.sakurasou.renkei.di.DIManager
import io.sakurasou.renkei.di.get
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

class MessageDAOImpl(private val database: Database? = null) : MessageDAO {
    private val eventLocks = Array(64) { Mutex() }

    private suspend fun <T> query(block: suspend () -> T): T =
        DatabaseSingleton.dbQuery(database ?: DIManager.getDIInstance().get(), block)

    override suspend fun saveMessage(
        message: Message,
        eventId: String?,
        category: MessageCategory?,
    ): Long = persist(message, eventId, category, onDuplicate = { it }) { it }

    internal suspend fun reserveCall(message: Message, eventId: String, leaseMillis: Long): List<Delivery> =
        persist(message, eventId, MessageCategory.CALL, onDuplicate = { emptyList() }) { id ->
            NotificationOutbox.reserveCall(id, System.currentTimeMillis() + leaseMillis)
        }

    internal suspend fun acknowledge(job: Delivery, outcome: Outcome) {
        acknowledgeDelivery(job, outcome) {
            query { NotificationOutbox.finish(job, outcome, System.currentTimeMillis()) }
        }
    }

    // Resolve only conflicts for a committed row with this publisher and event ID.
    // A separate transaction is necessary after a failed INSERT.
    private suspend fun <T> persist(
        message: Message,
        eventId: String?,
        category: MessageCategory?,
        onDuplicate: (Long) -> T,
        afterInsert: (Long) -> T,
    ): T {
        suspend fun save() = query { storeMessage(message, eventId, category, onDuplicate, afterInsert) }
        if (eventId == null) return save()
        val stripe = (message.deviceUniqueID.hashCode() xor eventId.hashCode()) and (eventLocks.size - 1)
        return eventLocks[stripe].withLock {
            try {
                save()
            } catch (error: Exception) {
                if (error is CancellationException || !error.hasSqlCause()) throw error
                query {
                    val existing = findMessageIdByEventId(message.deviceUniqueID, eventId) ?: throw error
                    onDuplicate(existing)
                }
            }
        }
    }

    internal fun findMessageIdByEventId(
        deviceUniqueID: String,
        eventId: String,
    ): Long? =
        Messages
            .innerJoin(Devices)
            .select(Messages.id)
            .where { (Devices.uniqueID eq deviceUniqueID) and (Messages.eventId eq eventId) }
            .singleOrNull()
            ?.get(Messages.id)
            ?.value

    internal fun storeMessage(message: Message, eventId: String?, category: MessageCategory?): Long =
        storeMessage(message, eventId, category, onDuplicate = { it }) { it }

    private fun <T> storeMessage(
        message: Message,
        eventId: String?,
        category: MessageCategory?,
        onDuplicate: (Long) -> T,
        afterInsert: (Long) -> T,
    ): T {
        if (eventId != null) {
            findMessageIdByEventId(message.deviceUniqueID, eventId)?.let { return onDuplicate(it) }
        }
        val deviceID =
            Devices
                .selectAll()
                .where { Devices.uniqueID eq message.deviceUniqueID }
                .singleOrNull()
                ?.get(Devices.id)
                ?: error("Unknown device: ${message.deviceUniqueID}")

        val messageId =
            Messages.insertAndGetId {
                it[Messages.eventId] = eventId
                it[Messages.deviceID] = deviceID
                it[title] = message.title
                it[previewContent] = message.previewContent
                it[content] = message.content
                it[timestamp] = message.timestamp
            }
        // Snapshot recipients now so new subscribers cannot receive historical notifications.
        val recipients = SubcribeRelation
            .join(Devices, JoinType.INNER, SubcribeRelation.subcriberDeviceID, Devices.uniqueID)
            .select(SubcribeRelation.subcriberDeviceID)
            .where {
                (SubcribeRelation.providerDeviceID eq message.deviceUniqueID) and
                    (Devices.platform eq DevicePlatform.IOS.name)
            }.map { it[SubcribeRelation.subcriberDeviceID] }
        for (recipient in recipients) {
            NotificationOutbox.insert {
                it[NotificationOutbox.message] = messageId
                it[subscriber] = recipient
                it[NotificationOutbox.category] = category?.name
            }
        }
        return afterInsert(messageId.value)
    }

    override suspend fun getMessageById(id: Long): Message? =
        query {
            Messages
                .innerJoin(Devices)
                .selectAll()
                .where { Messages.id eq id }
                .singleOrNull()
                ?.let { row ->
                    Message(
                        id = row[Messages.id].value,
                        deviceUniqueID = row[Devices.uniqueID],
                        title = row[Messages.title],
                        previewContent = row[Messages.previewContent],
                        content = row[Messages.content],
                        timestamp = row[Messages.timestamp],
                    )
                }
        }
}

private fun Throwable.hasSqlCause(): Boolean =
    generateSequence(this) { it.cause }.any { it is SQLException }

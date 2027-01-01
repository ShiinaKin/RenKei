package io.sakurasou.renkei.model.dao.message

import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.db.DatabaseSingleton
import io.sakurasou.renkei.model.dao.device.Devices
import io.sakurasou.renkei.model.dao.relation.SubcribeRelation
import io.sakurasou.renkei.model.entity.device.DevicePlatform
import io.sakurasou.renkei.model.entity.message.Message
import java.sql.SQLException
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

class MessageDAOImpl : MessageDAO {
    override suspend fun saveMessage(
        message: Message,
        eventId: String?,
        category: MessageCategory?,
    ): Long =
        try {
            DatabaseSingleton.dbQuery { storeMessage(message, eventId, category) }
        } catch (error: RuntimeException) {
            if (eventId != null && error.hasSqlCause()) {
                DatabaseSingleton.dbQuery { findMessageIdByEventId(message.deviceUniqueID, eventId) }
                    ?: throw error
            } else {
                throw error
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

    internal fun storeMessage(message: Message, eventId: String?, category: MessageCategory?): Long {
        val deviceID =
            Devices
                .selectAll()
                .where { Devices.uniqueID eq message.deviceUniqueID }
                .singleOrNull()
                ?.get(Devices.id)
                ?: error("Unknown device: ${message.deviceUniqueID}")

        if (eventId != null) {
            Messages.select(Messages.id)
                .where { (Messages.deviceID eq deviceID) and (Messages.eventId eq eventId) }
                .singleOrNull()?.let { return it[Messages.id].value }
        }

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
        return messageId.value
    }

    override suspend fun getMessageById(id: Long): Message? =
        DatabaseSingleton.dbQuery {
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

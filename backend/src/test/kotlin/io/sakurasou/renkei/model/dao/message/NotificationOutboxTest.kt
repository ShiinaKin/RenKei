package io.sakurasou.renkei.model.dao.message

import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.db.DatabaseInit
import io.sakurasou.renkei.model.dao.device.Devices
import io.sakurasou.renkei.model.dao.relation.SubcribeRelation
import io.sakurasou.renkei.model.entity.message.Message
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

class NotificationOutboxTest {
    @Test
    fun concurrentUploadsShareOneReceipt() = runBlocking {
        val url = "jdbc:sqlite:" + createTempDirectory("renkei-duplicates").resolve("test.db")
        val database = Database.connect(url, driver = "org.sqlite.JDBC")
        DatabaseInit.init(database)
        transaction(database) {
            Devices.insert {
                it[uniqueID] = "phone"
                it[name] = "phone"
                it[publicKey] = "test"
                it[platform] = "ANDROID"
            }
        }
        val dao = MessageDAOImpl(database)
        val payload = Message(deviceUniqueID = "phone", title = "test", previewContent = "a", content = "a", timestamp = 1)
        val ids = List(12) {
            async(Dispatchers.IO) { dao.saveMessage(payload, "same-event", MessageCategory.SMS) }
        }.awaitAll()
        assertEquals(1, ids.distinct().size)
        assertEquals(1L, transaction(database) { Messages.selectAll().count() })
    }

    @Test
    fun retriesOnlyTheAcknowledgementOnDatabaseFailure() = runBlocking {
        var writes = 0
        acknowledgeDelivery(Delivery(1, 2, "ios", null, 1), Outcome.SENT) {
            if (++writes == 1) throw java.sql.SQLException("busy")
        }
        assertEquals(2, writes)
    }

    @Test
    fun duplicatesAndWorkerRestartDoNotLosePendingRecipients() {
        val url = "jdbc:sqlite:" + createTempDirectory("renkei-outbox").resolve("test.db")
        val database = Database.connect(url, driver = "org.sqlite.JDBC")
        DatabaseInit.init(database)
        val dao = MessageDAOImpl()
        val payload = Message(deviceUniqueID = "phone", title = "test", previewContent = "a", content = "a", timestamp = 1)
        transaction(database) {
            for (device in listOf("phone", "a", "b")) {
                Devices.insert {
                    it[uniqueID] = device
                    it[name] = device
                    it[publicKey] = "test"
                    it[platform] = if (device == "phone") "ANDROID" else "IOS"
                }
                if (device != "phone") {
                    SubcribeRelation.insert {
                        it[providerDeviceID] = "phone"
                        it[subcriberDeviceID] = device
                    }
                }
            }
            val first = dao.storeMessage(payload, "event", MessageCategory.SMS)
            assertEquals(first, dao.storeMessage(payload, "event", MessageCategory.SMS))
            assertEquals(1L, Messages.selectAll().count())
            assertEquals(2L, NotificationOutbox.selectAll().count())
            val sent = assertNotNull(NotificationOutbox.claim(0))
            NotificationOutbox.finish(sent, Outcome.SENT, 0)
            assertNotNull(NotificationOutbox.claim(0)) // simulate crash after claiming
        }
        val reopened = Database.connect(url, driver = "org.sqlite.JDBC")
        DatabaseInit.init(reopened)
        transaction(reopened) {
            assertNull(NotificationOutbox.claim(119_999))
            val recovered = assertNotNull(NotificationOutbox.claim(120_000))
            assertEquals(MessageCategory.SMS, recovered.category)
            assertEquals(2, recovered.attempt)
            NotificationOutbox.finish(recovered, Outcome.RETRY, 120_000)
            assertNull(NotificationOutbox.claim(129_999))
            val retry = assertNotNull(NotificationOutbox.claim(130_000))
            NotificationOutbox.finish(retry, Outcome.FAILED, 130_000)
            assertNull(NotificationOutbox.claim(Long.MAX_VALUE))
            dao.storeMessage(payload, null, null)
            dao.storeMessage(payload, null, null)
            assertEquals(3L, Messages.selectAll().count())
        }
    }

    @Test
    fun unknownOutboxCategoryDoesNotPoisonQueueAndEventLookupFindsExistingRow() {
        val url = "jdbc:sqlite:" + createTempDirectory("renkei-outbox-poison").resolve("test.db")
        val database = Database.connect(url, driver = "org.sqlite.JDBC")
        DatabaseInit.init(database)
        val dao = MessageDAOImpl()
        val payload = Message(deviceUniqueID = "phone", title = "test", previewContent = "a", content = "a", timestamp = 1)
        transaction(database) {
            for (device in listOf("phone", "ios")) {
                Devices.insert {
                    it[uniqueID] = device
                    it[name] = device
                    it[publicKey] = "test"
                    it[platform] = if (device == "phone") "ANDROID" else "IOS"
                }
            }
            val msgId = dao.storeMessage(payload, "evt-123", null)
            assertEquals(msgId, dao.findMessageIdByEventId("phone", "evt-123"))
            NotificationOutbox.insert {
                it[NotificationOutbox.message] = msgId
                it[subscriber] = "ios"
                it[NotificationOutbox.category] = "FUTURE_UNKNOWN"
            }
            val claimed = assertNotNull(NotificationOutbox.claim(0))
            assertEquals(msgId, claimed.messageId)
            assertNull(claimed.category)
        }
    }
}

package io.sakurasou.renkei.db

import io.sakurasou.renkei.model.dao.device.Devices
import io.sakurasou.renkei.model.dao.message.Messages
import io.sakurasou.renkei.model.dao.message.NotificationOutbox
import io.sakurasou.renkei.model.dao.message.MessageAccessTokens
import io.sakurasou.renkei.model.dao.notification.NotificationTargets
import io.sakurasou.renkei.model.dao.relation.SubcribeRelation
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.migration.jdbc.MigrationUtils

/**
 * @author Shiina Kin
 * 2026/9/2 00:11
 */
object DatabaseInit {
    fun init(database: Database) {
        transaction(database) {
            // SQLite may emit the new composite index before ALTER TABLE on a legacy database.
            if (database.url.startsWith("jdbc:sqlite:")) {
                val needsEventId = exec(
                    "SELECT COUNT(*) > 0 AND SUM(name = 'event_id') = 0 FROM pragma_table_info('messages')",
                ) { rows -> rows.next() && rows.getBoolean(1) }
                if (needsEventId == true) exec("ALTER TABLE messages ADD COLUMN event_id VARCHAR(64)")
            }
            MigrationUtils
                .statementsRequiredForDatabaseMigration(
                    Devices,
                    Messages,
                    NotificationOutbox,
                    MessageAccessTokens,
                    SubcribeRelation,
                    NotificationTargets,
                ).forEach { statement -> exec(statement) }
        }
    }
}

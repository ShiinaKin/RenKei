package io.sakurasou.renkei.model.dao.message

import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.model.dao.device.Devices
import io.sakurasou.renkei.db.DatabaseSingleton
import java.sql.SQLException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

internal data class Delivery(
    val id: Long,
    val messageId: Long,
    val subscriber: String,
    val category: MessageCategory?,
    val attempt: Int,
) {
    // Stable across all retries and across live call -> ordinary call alert fallback.
    fun deliveryKey(timestamp: Long) = "renkei-$timestamp-$messageId-$id"
}

internal enum class Outcome { SENT, SKIPPED, FAILED, RETRY }

// Each method runs in a short transaction. Never hold a database lock during HTTP.
internal object NotificationOutbox : LongIdTable("notification_outbox") {
    val message = reference("message_id", Messages, onDelete = ReferenceOption.CASCADE)
    val subscriber = varchar("subscriber", 255).references(Devices.uniqueID, onDelete = ReferenceOption.CASCADE)
    val category = varchar("category", 16).nullable()
    private val state = varchar("state", 16).default("PENDING")
    private val due = long("due").default(0)
    private val attempts = integer("attempts").default(0)

    init {
        uniqueIndex(message, subscriber)
        index(false, state, due)
    }

    // This runs in the same transaction as message insertion. Only the first request
    // owns the live push. A crash leaves a normal call alert for the outbox worker.
    fun reserveCall(messageId: Long, deadline: Long): List<Delivery> {
        val rows = selectAll().where {
            (message eq messageId) and (state eq "PENDING") and (attempts eq 0) and
                (category eq MessageCategory.CALL.name)
        }.toList()
        return rows.mapNotNull { row ->
            val key = row[id]
            val count = update({ (id eq key) and (attempts eq 0) and (state eq "PENDING") }) {
                it[attempts] = 1
                it[due] = deadline
            }
            if (count == 1) Delivery(key.value, messageId, row[subscriber], MessageCategory.CALL, 1) else null
        }
    }

    fun claim(now: Long, leaseMillis: Long = 120_000L): Delivery? {
        val row = selectAll().where { (state eq "PENDING") and (due lessEq now) }
            .orderBy(due).orderBy(id).limit(1).singleOrNull() ?: return null
        val key = row[id]
        val attempt = row[attempts] + 1
        val claimed = update({ (id eq key) and (state eq "PENDING") and (due lessEq now) and (attempts eq row[attempts]) }) {
            it[due] = now + leaseMillis // Lease expires after worker/process death.
            it[attempts] = attempt
        }
        if (claimed != 1) return null
        val parsedCategory = row[category]?.let { raw -> MessageCategory.entries.firstOrNull { it.name == raw } }
        return Delivery(key.value, row[message].value, row[subscriber], parsedCategory, attempt)
    }

    fun finish(job: Delivery, result: Outcome, now: Long) {
        update({ (id eq job.id) and (attempts eq job.attempt) and (state eq "PENDING") }) {
            if (result == Outcome.RETRY && job.attempt < 6) {
                it[due] = now + (5_000L shl (job.attempt - 1))
            } else {
                it[state] = if (result == Outcome.RETRY) Outcome.FAILED.name else result.name
            }
        }
    }
}

// After the upstream response, retry only the database write, never the HTTP request.
// Even a graceful shutdown must give an accepted notification a chance to commit.
internal suspend fun acknowledgeDelivery(
    job: Delivery,
    outcome: Outcome,
    write: suspend () -> Unit = {
        DatabaseSingleton.dbQuery { NotificationOutbox.finish(job, outcome, System.currentTimeMillis()) }
    },
) = withContext(NonCancellable) {
    var pause = 100L
    while (true) {
        try {
            write()
            break
        } catch (error: SQLException) {
            if (pause > 800L) throw error
            delay(pause)
            pause *= 2
        }
    }
}

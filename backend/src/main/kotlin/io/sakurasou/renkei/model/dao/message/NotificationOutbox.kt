package io.sakurasou.renkei.model.dao.message

import io.sakurasou.renkei.controller.request.MessageCategory
import io.sakurasou.renkei.model.dao.device.Devices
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
)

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

    fun claim(now: Long): Delivery? {
        val row = selectAll().where { (state eq "PENDING") and (due lessEq now) }
            .orderBy(due).orderBy(id).limit(1).singleOrNull() ?: return null
        val key = row[id]
        val attempt = row[attempts] + 1
        val claimed = update({ (id eq key) and (state eq "PENDING") and (due lessEq now) and (attempts eq row[attempts]) }) {
            it[due] = now + 120_000L // Lease expires after worker/process death.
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

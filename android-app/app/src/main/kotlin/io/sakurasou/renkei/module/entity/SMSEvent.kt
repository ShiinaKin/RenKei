package io.sakurasou.renkei.module.entity

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.PrimaryKey
import io.sakurasou.renkei.common.getUTCTimestamp
import kotlinx.serialization.Serializable

/**
 * @author Shiina Kin
 * 2026/8/16 15:31
 */
@Entity(
    tableName = "sms_event",
    indices = [
        Index(value = ["created_time"]),
        Index(value = ["number", "created_time"]),
    ],
)
@Serializable
data class SMSEvent(
    val number: String,
    val message: String,
    @ColumnInfo(name = "received_at")
    val receivedAt: Long,
    @PrimaryKey(autoGenerate = true)
    override val id: Long = 0,
    override val status: BaseEvent.Status = BaseEvent.Status.WAITING,
    @ColumnInfo(name = "created_time")
    override val createdTime: Long = getUTCTimestamp(),
    @ColumnInfo(name = "updated_time")
    override val updatedTime: Long? = null,
    @ColumnInfo(name = "event_id", defaultValue = "''")
    override val eventId: String = java.util.UUID.randomUUID().toString(),
    @ColumnInfo(name = "retry_count", defaultValue = "0")
    override val retryCount: Int = 0,
    @ColumnInfo(name = "next_retry_at", defaultValue = "0")
    override val nextRetryAt: Long = 0,
    @ColumnInfo(name = "last_error")
    override val lastError: String? = null,
) : BaseEvent

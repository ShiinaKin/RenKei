package io.sakurasou.renkei.module.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import io.sakurasou.renkei.common.getUTCTimestamp
import io.sakurasou.renkei.module.entity.BaseEvent
import io.sakurasou.renkei.module.entity.IncomingCallEvent
import kotlinx.coroutines.flow.Flow

/**
 * @author Shiina Kin
 * 2026/8/18 21:58
 */
@Dao
interface IncomingCallEventDAO {
    @Query(
        """
        SELECT * FROM incoming_call_event
        WHERE status IN ('WAITING', 'FAILED', 'SENDING') AND next_retry_at <= :now
        ORDER BY created_time, id
        LIMIT :limit
        """,
    )
    suspend fun findPending(now: Long = getUTCTimestamp(), limit: Int = BATCH_SIZE): List<IncomingCallEvent>

    @Query("SELECT * FROM incoming_call_event ORDER BY created_time DESC, id DESC LIMIT 1")
    fun observeLatest(): Flow<IncomingCallEvent?>

    @Query(
        """
        UPDATE incoming_call_event
        SET status = :status, updated_time = :updatedTime
        WHERE id = :id
        """,
    )
    suspend fun updateStatus(
        id: Long,
        status: BaseEvent.Status,
        updatedTime: Long = getUTCTimestamp(),
    ): Int

    @Query(
        """
        UPDATE incoming_call_event
        SET status = :status, retry_count = retry_count + 1, next_retry_at = :nextRetryAt,
            last_error = :error, updated_time = :now
        WHERE id = :id
        """,
    )
    suspend fun recordFailure(
        id: Long,
        status: BaseEvent.Status,
        nextRetryAt: Long,
        error: String,
        now: Long = getUTCTimestamp(),
    )

    @Query(
        """
        UPDATE incoming_call_event
        SET status = :status, next_retry_at = 0, updated_time = :now
        WHERE id = :id AND status = 'BRIDGING'
        """,
    )
    suspend fun finishBridge(
        id: Long,
        status: BaseEvent.Status,
        now: Long = getUTCTimestamp(),
    ): Int

    @Query("UPDATE incoming_call_event SET status = 'WAITING' WHERE status = 'BRIDGING' AND next_retry_at <= :now")
    suspend fun recoverExpiredBridges(now: Long = getUTCTimestamp())

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun save(event: IncomingCallEvent): Long
}

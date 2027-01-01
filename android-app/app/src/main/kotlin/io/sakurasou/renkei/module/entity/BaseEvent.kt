package io.sakurasou.renkei.module.entity

import kotlinx.serialization.Serializable

/**
 * @author Shiina Kin
 * 2026/8/18 21:22
 */
@Serializable
sealed interface BaseEvent {
    val id: Long
    val status: Status
    val createdTime: Long
    val updatedTime: Long?

    val eventId: String
    val retryCount: Int
    val nextRetryAt: Long
    val lastError: String?

    enum class Status {
        BRIDGING,
        PERMANENT_FAILURE,
        SENDING,
        SENT,
        WAITING,
        FAILED,
    }
}

package io.sakurasou.renkei.controller.request

import kotlinx.serialization.Serializable

@Serializable
enum class MessageCategory {
    SMS,
    CALL,
    TEST,
}

@Serializable
data class MessageRequest(
    val title: String,
    val content: String,
    val category: MessageCategory? = null,
)

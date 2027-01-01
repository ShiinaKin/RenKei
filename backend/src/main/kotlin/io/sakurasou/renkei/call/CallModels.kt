package io.sakurasou.renkei.call

import io.sakurasou.renkei.config.CallForwardingConfig
import kotlinx.serialization.Serializable

@Serializable
data class CreateCallSessionRequest(
    val callerNumber: String,
    val audioMode: String = "AUTO",
    val callerName: String? = null,
)

@Serializable
data class CreateCallSessionResponse(
    val sessionId: String,
    val sampleRate: Int = CallForwardingConfig.AUDIO_SAMPLE_RATE,
    val codec: String = CallForwardingConfig.DEFAULT_CODEC,
    val quicUrl: String? = null,
    val expiresAtEpochMillis: Long,
    val notifiedSubscribers: Int,
    val queuedSubscribers: Int = 0,
)

@Serializable
data class RedeemCallSessionRequest(
    val token: String,
)

@Serializable
data class RedeemCallSessionResponse(
    val sessionId: String,
    val callerNumber: String,
    val callerName: String? = null,
    val audioMode: String,
    val state: String,
    val sampleRate: Int = CallForwardingConfig.AUDIO_SAMPLE_RATE,
    val codec: String = CallForwardingConfig.DEFAULT_CODEC,
    val wsToken: String,
    val wtUrl: String? = null,
    val expiresAtEpochMillis: Long,
)

@Serializable
data class EndCallSessionRequest(
    val reason: String = "ended",
)

@Serializable
data class CallControlMessage(
    val type: String,
    val token: String? = null,
    val sessionId: String? = null,
    val callerNumber: String? = null,
    val callerName: String? = null,
    val state: String? = null,
    val audioMode: String? = null,
    val sampleRate: Int? = null,
    val codec: String? = null,
    val transport: String? = null,
    val connected: Boolean? = null,
    val detail: String? = null,
    val digit: String? = null,
    val dtmfId: Long? = null,
    val dtmfEpoch: Long? = null,
    val reason: String? = null,
    val message: String? = null,
)

enum class CallSessionState {
    RINGING,
    REJECTING,
    CONNECTING,
    ACTIVE,
    ENDED,
}

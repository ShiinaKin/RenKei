package io.sakurasou.renkei.config

import io.ktor.server.application.Application
import java.time.Duration

data class CallForwardingConfig(
    val ringingSessionTtl: Duration = Duration.ofSeconds(DEFAULT_RINGING_TTL_SECONDS),
    val activeSessionTtl: Duration = Duration.ofSeconds(DEFAULT_ACTIVE_TTL_SECONDS),
) {
    companion object {
        const val AUDIO_SAMPLE_RATE = 16_000
        private const val DEFAULT_RINGING_TTL_SECONDS = 120L
        private const val DEFAULT_ACTIVE_TTL_SECONDS = 7_200L
    }
}

fun Application.loadCallForwardingConfig(): CallForwardingConfig {
    val ringingSeconds =
        environment.config.propertyOrNull("call.ringingTtlSeconds")?.getString()?.trim()?.toLongOrNull()
            ?.takeIf { it > 0 } ?: 120L
    val activeSeconds =
        environment.config.propertyOrNull("call.activeTtlSeconds")?.getString()?.trim()?.toLongOrNull()
            ?.takeIf { it > 0 } ?: 7_200L
    return CallForwardingConfig(
        ringingSessionTtl = Duration.ofSeconds(ringingSeconds),
        activeSessionTtl = Duration.ofSeconds(activeSeconds),
    )
}

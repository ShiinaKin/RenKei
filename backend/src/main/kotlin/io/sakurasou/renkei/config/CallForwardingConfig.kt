package io.sakurasou.renkei.config

import io.ktor.server.application.Application
import java.net.URI
import java.time.Duration

data class CallQuicConfig(
    val host: String = DEFAULT_QUIC_HOST,
    val port: Int = DEFAULT_QUIC_PORT,
    val publicUrl: URI,
    val certPath: String,
    val keyPath: String,
) {
    init {
        require(host.isNotBlank()) { "Call QUIC bind host is required" }
        require(port in 1..65_535) { "Call QUIC port must be between 1 and 65535" }
        require(publicUrl.isAbsolute && publicUrl.scheme.equals("https", ignoreCase = true) && publicUrl.host != null) {
            "Call QUIC publicUrl must be an absolute HTTPS URL"
        }
        require(certPath.isNotBlank()) { "Call QUIC certPath is required" }
        require(keyPath.isNotBlank()) { "Call QUIC keyPath is required" }
    }

    val publicOrigin: String
        get() =
            if (publicUrl.port > 0) {
                "https://${publicUrl.host}:${publicUrl.port}"
            } else {
                "https://${publicUrl.host}"
            }

    fun webTransportUrl(sessionId: String): String =
        "${publicUrl.toString().trimEnd('/')}/call/wt/web/$sessionId"

    fun androidQuicUrl(): String = publicUrl.toString().trimEnd('/')

    companion object {
        const val DEFAULT_QUIC_HOST = "0.0.0.0"
        const val DEFAULT_QUIC_PORT = 8443
    }
}

data class CallForwardingConfig(
    val ringingSessionTtl: Duration = Duration.ofSeconds(DEFAULT_RINGING_TTL_SECONDS),
    val activeSessionTtl: Duration = Duration.ofSeconds(DEFAULT_ACTIVE_TTL_SECONDS),
    val quic: CallQuicConfig? = null,
) {
    companion object {
        const val AUDIO_SAMPLE_RATE = 16_000
        const val OPUS_SAMPLE_RATE = 48_000
        const val DEFAULT_CODEC = "opus"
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

    val quicEnabled =
        environment.config.propertyOrNull("call.quic.enabled")?.getString()?.trim()?.toBooleanStrictOrNull() ?: false
    val quicConfig =
        if (quicEnabled) {
            val host =
                environment.config.propertyOrNull("call.quic.host")?.getString()?.trim()
                    ?.takeIf(String::isNotEmpty) ?: CallQuicConfig.DEFAULT_QUIC_HOST
            val port =
                environment.config.propertyOrNull("call.quic.port")?.getString()?.trim()?.toIntOrNull()
                    ?: CallQuicConfig.DEFAULT_QUIC_PORT
            val publicUrlRaw =
                environment.config.propertyOrNull("call.quic.publicUrl")?.getString()?.trim().orEmpty()
            require(publicUrlRaw.isNotEmpty()) { "CALL_QUIC_PUBLIC_URL is required when CALL_QUIC_ENABLED=true" }
            val certPath =
                environment.config.propertyOrNull("call.quic.certPath")?.getString()?.trim().orEmpty()
            val keyPath =
                environment.config.propertyOrNull("call.quic.keyPath")?.getString()?.trim().orEmpty()
            CallQuicConfig(
                host = host,
                port = port,
                publicUrl = URI.create(publicUrlRaw),
                certPath = certPath,
                keyPath = keyPath,
            )
        } else {
            null
        }

    return CallForwardingConfig(
        ringingSessionTtl = Duration.ofSeconds(ringingSeconds),
        activeSessionTtl = Duration.ofSeconds(activeSeconds),
        quic = quicConfig,
    )
}

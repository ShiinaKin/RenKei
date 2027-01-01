package io.sakurasou.renkei.call.bridge

import android.util.Log
import io.sakurasou.renkei.module.IoDispatcher
import io.sakurasou.renkei.network.ServerRequestException
import io.sakurasou.renkei.settings.AppSettings
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener

@Serializable
data class CreateCallSessionRequest(
    val callerNumber: String,
    val audioMode: String,
    val callerName: String? = null,
)

@Serializable
data class CreateCallSessionResponse(
    val sessionId: String,
    val sampleRate: Int = PcmAudioUtils.WIRE_SAMPLE_RATE,
    val codec: String = WireAudioCodec.OPUS.wireName,
    val quicUrl: String? = null,
    val expiresAtEpochMillis: Long,
    val notifiedSubscribers: Int = 0,
    val queuedSubscribers: Int = 0,
)

@Serializable
data class EndCallSessionRequest(
    val reason: String,
)

@Serializable
data class CallControlMessage(
    val type: String,
    val token: String? = null,
    val sessionId: String? = null,
    val state: String? = null,
    val audioMode: String? = null,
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

@Singleton
class CallSignalingClient
@Inject
constructor(
    private val okHttpClient: OkHttpClient,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    suspend fun createSession(
        settings: AppSettings,
        callerNumber: String,
        audioMode: CallAudioMode,
        eventId: String? = null,
        callerName: String? = null,
    ): CreateCallSessionResponse =
        withContext(ioDispatcher) {
            require(settings.token.isNotBlank()) { "设备尚未注册，无法创建通话会话" }
            val payload =
                CreateCallSessionRequest(
                    callerNumber = callerNumber,
                    audioMode = audioMode.name,
                    callerName = callerName,
                )
            val request =
                Request
                    .Builder()
                    .url(httpEndpoint(settings, "call/sessions"))
                    .apply { if (eventId != null) header("X-RenKei-Event-Id", eventId) }
                    .header("Authorization", "Bearer ${settings.token}")
                    .post(json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE))
                    .build()

            okHttpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    throw ServerRequestException(response.code, body)
                }
                json.decodeFromString<CreateCallSessionResponse>(body)
            }
        }

    suspend fun notifySessionEnded(
        settings: AppSettings,
        sessionId: String,
        reason: String,
    ) {
        withContext(ioDispatcher) {
            if (settings.token.isBlank()) return@withContext
            val request =
                Request
                    .Builder()
                    .url(httpEndpoint(settings, "call/sessions/$sessionId/ended"))
                    .header("Authorization", "Bearer ${settings.token}")
                    .post(json.encodeToString(EndCallSessionRequest(reason)).toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            okHttpClient.newCall(request).execute().close()
        }
    }

    suspend fun openTransport(
        settings: AppSettings,
        sessionId: String,
        quicUrl: String?,
        listener: CallTransportListener,
    ): CallTransport =
        withContext(ioDispatcher) {
            require(settings.token.isNotBlank()) { "设备尚未注册，无法建立语音通道" }
            val normalizedQuicUrl = quicUrl?.trim()?.takeIf(String::isNotEmpty)
            if (normalizedQuicUrl != null) {
                val quicTransport =
                    runCatching {
                        CallQuicTransport.connect(
                            quicUrl = normalizedQuicUrl,
                            sessionId = sessionId,
                            jwtToken = settings.token,
                            encodeControl = ::encodeControl,
                            decodeControl = ::decodeControl,
                            listener = listener,
                        )
                    }.onFailure { error ->
                        if (error is CancellationException || error is InterruptedException || error is Error) {
                            throw error
                        }
                        Log.w(TAG, "QUIC transport failed, falling back to WSS: ${error.message}")
                    }.getOrNull()
                if (quicTransport != null) {
                    return@withContext quicTransport
                }
            }
            val wsListener = CallWebSocketTransport.createListener(::encodeControl, ::decodeControl, listener)
            CallWebSocketTransport(
                webSocket = openWebSocket(settings, sessionId, wsListener),
                encodeControl = ::encodeControl,
            )
        }

    fun openWebSocket(
        settings: AppSettings,
        sessionId: String,
        listener: WebSocketListener,
    ): WebSocket {
        require(settings.token.isNotBlank()) { "设备尚未注册，无法建立语音通道" }
        val request =
            Request
                .Builder()
                .url(wsEndpoint(settings, "call/ws/android/$sessionId"))
                .header("Authorization", "Bearer ${settings.token}")
                .build()
        val wsClient =
            okHttpClient
                .newBuilder()
                .pingInterval(WS_PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        return wsClient.newWebSocket(request, listener)
    }

    fun encodeControl(message: CallControlMessage): String = json.encodeToString(message)

    fun decodeControl(raw: String): CallControlMessage? =
        runCatching { json.decodeFromString<CallControlMessage>(raw) }.getOrNull()

    private fun httpEndpoint(
        settings: AppSettings,
        path: String,
    ): String = "${settings.serverAddress.trimEnd('/')}:${settings.serverPort}/${path.trimStart('/')}"

    private fun wsEndpoint(
        settings: AppSettings,
        path: String,
    ): String {
        val base = settings.serverAddress.trimEnd('/')
        val wsBase =
            when {
                base.startsWith("https://", ignoreCase = true) -> "wss://" + base.drop(HTTPS_PREFIX_LEN)
                base.startsWith("http://", ignoreCase = true) -> "ws://" + base.drop(HTTP_PREFIX_LEN)
                else -> base
            }
        return "$wsBase:${settings.serverPort}/${path.trimStart('/')}"
    }

    private companion object {
        const val TAG = "CallSignalingClient"
        const val HTTPS_PREFIX_LEN = 8
        const val HTTP_PREFIX_LEN = 7
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val WS_PING_INTERVAL_SECONDS = 15L
    }
}

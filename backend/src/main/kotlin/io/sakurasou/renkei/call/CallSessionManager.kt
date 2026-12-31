package io.sakurasou.renkei.call

import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.sakurasou.renkei.config.CallForwardingConfig
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

data class CreatedCallSession(
    val sessionId: String,
    val webToken: String,
    val sampleRate: Int,
    val expiresAtEpochMillis: Long,
)

class CallSessionManager(
    private val config: CallForwardingConfig = CallForwardingConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(CallSessionManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val random = SecureRandom()
    private val sessions = ConcurrentHashMap<String, CallSessionRecord>()
    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    fun createSession(
        publisherDeviceId: String,
        callerNumber: String,
        audioMode: String,
    ): CreatedCallSession {
        purgeExpired()
        val now = clock()
        val sessionId = randomToken(SESSION_ID_BYTES)
        val webToken = randomToken(TOKEN_BYTES)
        val wsToken = randomToken(TOKEN_BYTES)
        val expiresAt = now + config.ringingSessionTtl.toMillis()

        val record =
            CallSessionRecord(
                sessionId = sessionId,
                publisherDeviceId = publisherDeviceId,
                callerNumber = callerNumber.trim().ifBlank { "未知号码" }.take(MAX_CALLER_LENGTH),
                audioMode = audioMode.trim().ifBlank { "AUTO" }.take(MAX_MODE_LENGTH),
                webTokenHash = sha256(webToken),
                wsToken = wsToken,
                wsTokenHash = sha256(wsToken),
                expiresAtEpochMillis = expiresAt,
            )
        sessions[sessionId] = record
        return CreatedCallSession(
            sessionId = sessionId,
            webToken = webToken,
            sampleRate = CallForwardingConfig.AUDIO_SAMPLE_RATE,
            expiresAtEpochMillis = expiresAt,
        )
    }

    suspend fun redeemWebToken(token: String): RedeemCallSessionResponse? {
        purgeExpired()
        val tokenHash = sha256(token)
        val now = clock()
        val matched =
            sessions.values.firstOrNull { record ->
                MessageDigest.isEqual(record.webTokenHash, tokenHash)
            } ?: return null

        return matched.mutex.withLock {
            if (matched.state == CallSessionState.ENDED || matched.expiresAtEpochMillis <= now) {
                null
            } else {
                RedeemCallSessionResponse(
                    sessionId = matched.sessionId,
                    callerNumber = matched.callerNumber,
                    audioMode = matched.audioMode,
                    state = matched.state.name,
                    sampleRate = CallForwardingConfig.AUDIO_SAMPLE_RATE,
                    wsToken = matched.wsToken,
                    expiresAtEpochMillis = matched.expiresAtEpochMillis,
                )
            }
        }
    }

    suspend fun verifyAndroidOwnership(
        sessionId: String,
        publisherDeviceId: String,
    ): Boolean {
        val record = sessions[sessionId] ?: return false
        return record.mutex.withLock {
            record.publisherDeviceId == publisherDeviceId &&
                record.state != CallSessionState.ENDED &&
                record.expiresAtEpochMillis > clock()
        }
    }

    suspend fun verifyWebSocketToken(
        sessionId: String,
        wsToken: String,
    ): RedeemCallSessionResponse? {
        val record = sessions[sessionId] ?: return null
        val tokenHash = sha256(wsToken)
        return record.mutex.withLock {
            if (
                record.state == CallSessionState.ENDED ||
                record.expiresAtEpochMillis <= clock() ||
                !MessageDigest.isEqual(record.wsTokenHash, tokenHash)
            ) {
                null
            } else {
                RedeemCallSessionResponse(
                    sessionId = record.sessionId,
                    callerNumber = record.callerNumber,
                    audioMode = record.audioMode,
                    state = record.state.name,
                    sampleRate = CallForwardingConfig.AUDIO_SAMPLE_RATE,
                    wsToken = record.wsToken,
                    expiresAtEpochMillis = record.expiresAtEpochMillis,
                )
            }
        }
    }

    suspend fun attachAndroidSocket(
        sessionId: String,
        socket: WebSocketSession,
    ): Boolean {
        val record = sessions[sessionId] ?: return false
        val pending = mutableListOf<String>()
        var webPeer: PeerChannel? = null
        val attached =
            record.mutex.withLock {
                if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) {
                    false
                } else {
                    record.androidPeer?.closeQuietly()
                    val peer = PeerChannel(socket, scope)
                    record.androidPeer = peer
                    pending.addAll(record.pendingControlsForAndroid)
                    record.pendingControlsForAndroid.clear()
                    webPeer = record.webPeer
                    true
                }
            }
        if (!attached) return false

        val androidPeer = record.androidPeer
        pending.forEach { androidPeer?.sendText(it) }
        webPeer?.sendText(json.encodeToString(CallControlMessage(type = "peer", connected = true)))
        if (webPeer != null) {
            androidPeer?.sendText(json.encodeToString(CallControlMessage(type = "peer", connected = true)))
        }
        return true
    }

    suspend fun attachWebSocket(
        sessionId: String,
        socket: WebSocketSession,
    ): Boolean {
        val record = sessions[sessionId] ?: return false
        val pending = mutableListOf<String>()
        var androidPeer: PeerChannel? = null
        val attached =
            record.mutex.withLock {
                if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) {
                    false
                } else {
                    record.webPeer?.closeQuietly()
                    val peer = PeerChannel(socket, scope)
                    record.webPeer = peer
                    pending.addAll(record.pendingControlsForWeb)
                    record.pendingControlsForWeb.clear()
                    androidPeer = record.androidPeer
                    true
                }
            }
        if (!attached) return false

        val webPeer = record.webPeer
        pending.forEach { webPeer?.sendText(it) }
        androidPeer?.sendText(json.encodeToString(CallControlMessage(type = "peer", connected = true)))
        if (androidPeer != null) {
            webPeer?.sendText(json.encodeToString(CallControlMessage(type = "peer", connected = true)))
        }
        return true
    }

    suspend fun detachAndroidSocket(
        sessionId: String,
        socket: WebSocketSession,
    ) {
        val record = sessions[sessionId] ?: return
        var webPeer: PeerChannel? = null
        record.mutex.withLock {
            if (record.androidPeer?.socket === socket) {
                record.androidPeer?.stop()
                record.androidPeer = null
                webPeer = record.webPeer
            }
        }
        webPeer?.sendText(json.encodeToString(CallControlMessage(type = "peer", connected = false)))
    }

    suspend fun detachWebSocket(
        sessionId: String,
        socket: WebSocketSession,
    ) {
        val record = sessions[sessionId] ?: return
        var androidPeer: PeerChannel? = null
        record.mutex.withLock {
            if (record.webPeer?.socket === socket) {
                record.webPeer?.stop()
                record.webPeer = null
                androidPeer = record.androidPeer
            }
        }
        androidPeer?.sendText(json.encodeToString(CallControlMessage(type = "peer", connected = false)))
    }

    suspend fun relayControlFromAndroid(
        sessionId: String,
        rawText: String,
    ) {
        val record = sessions[sessionId] ?: return
        val message = runCatching { json.decodeFromString<CallControlMessage>(rawText) }.getOrNull()
        var target: PeerChannel? = null
        var shouldEnd = false
        var endReason = "ended"

        record.mutex.withLock {
            if (record.state == CallSessionState.ENDED) return
            when (message?.type) {
                "state" -> {
                    message.audioMode?.takeIf(String::isNotBlank)?.let { record.audioMode = it }
                    when (message.state) {
                        "OFFHOOK" -> {
                            record.state = CallSessionState.ACTIVE
                            record.expiresAtEpochMillis = clock() + config.activeSessionTtl.toMillis()
                        }

                        "IDLE" -> {
                            shouldEnd = true
                            endReason = message.detail?.takeIf(String::isNotBlank) ?: "call_ended"
                        }
                    }
                }

                "ended" -> {
                    shouldEnd = true
                    endReason = message.reason?.takeIf(String::isNotBlank) ?: "android_ended"
                }
            }
            target = record.webPeer
            if (!shouldEnd && target == null) {
                record.enqueueForWeb(rawText)
            }
        }

        if (shouldEnd) {
            endSession(sessionId, endReason)
        } else {
            target?.sendText(rawText)
        }
    }

    suspend fun relayControlFromWeb(
        sessionId: String,
        rawText: String,
    ) {
        val record = sessions[sessionId] ?: return
        val message = runCatching { json.decodeFromString<CallControlMessage>(rawText) }.getOrNull()
        var target: PeerChannel? = null

        record.mutex.withLock {
            if (record.state == CallSessionState.ENDED) return
            if (message?.type == "accept") {
                record.state = CallSessionState.CONNECTING
                record.expiresAtEpochMillis = clock() + config.activeSessionTtl.toMillis()
            }
            target = record.androidPeer
            if (target == null) {
                record.enqueueForAndroid(rawText)
            }
        }

        target?.sendText(rawText)
    }

    fun relayAudioFromAndroid(
        sessionId: String,
        pcmBytes: ByteArray,
    ) {
        val record = sessions[sessionId] ?: return
        if (record.state == CallSessionState.ENDED) return
        record.webPeer?.sendAudio(pcmBytes)
    }

    fun relayAudioFromWeb(
        sessionId: String,
        pcmBytes: ByteArray,
    ) {
        val record = sessions[sessionId] ?: return
        if (record.state == CallSessionState.ENDED) return
        record.androidPeer?.sendAudio(pcmBytes)
    }

    suspend fun endSession(
        sessionId: String,
        reason: String,
    ): Boolean {
        val record = sessions.remove(sessionId) ?: return false
        var androidPeer: PeerChannel? = null
        var webPeer: PeerChannel? = null
        record.mutex.withLock {
            record.state = CallSessionState.ENDED
            androidPeer = record.androidPeer
            webPeer = record.webPeer
            record.androidPeer = null
            record.webPeer = null
        }

        val endFrame = json.encodeToString(CallControlMessage(type = "ended", reason = reason))
        androidPeer?.sendTextAndClose(endFrame, reason)
        webPeer?.sendTextAndClose(endFrame, reason)
        logger.info("Ended call session {}: reason={}", sessionId.take(8), reason)
        return true
    }

    override fun close() {
        sessions.values.forEach { record ->
            record.androidPeer?.stop()
            record.webPeer?.stop()
        }
        sessions.clear()
        scope.cancel()
    }

    private fun purgeExpired() {
        val now = clock()
        sessions.entries.removeIf { (_, record) ->
            val expired = record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= now
            if (expired) {
                record.androidPeer?.stop()
                record.webPeer?.stop()
            }
            expired
        }
    }

    private fun randomToken(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun sha256(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private companion object {
        const val SESSION_ID_BYTES = 18
        const val TOKEN_BYTES = 32
        const val MAX_CALLER_LENGTH = 64
        const val MAX_MODE_LENGTH = 32
    }
}

private class CallSessionRecord(
    val sessionId: String,
    val publisherDeviceId: String,
    val callerNumber: String,
    @Volatile var audioMode: String,
    val webTokenHash: ByteArray,
    val wsToken: String,
    val wsTokenHash: ByteArray,
    @Volatile var expiresAtEpochMillis: Long,
) {
    val mutex = Mutex()

    @Volatile
    var state: CallSessionState = CallSessionState.RINGING

    @Volatile
    var androidPeer: PeerChannel? = null

    @Volatile
    var webPeer: PeerChannel? = null

    val pendingControlsForAndroid = ArrayDeque<String>()
    val pendingControlsForWeb = ArrayDeque<String>()

    fun enqueueForAndroid(text: String) {
        if (pendingControlsForAndroid.size >= MAX_PENDING_CONTROLS) {
            pendingControlsForAndroid.removeFirst()
        }
        pendingControlsForAndroid.addLast(text)
    }

    fun enqueueForWeb(text: String) {
        if (pendingControlsForWeb.size >= MAX_PENDING_CONTROLS) {
            pendingControlsForWeb.removeFirst()
        }
        pendingControlsForWeb.addLast(text)
    }

    private companion object {
        const val MAX_PENDING_CONTROLS = 32
    }
}

private class PeerChannel(
    val socket: WebSocketSession,
    scope: CoroutineScope,
) {
    private val controlChannel = Channel<String>(capacity = CONTROL_QUEUE_CAPACITY)
    private val audioChannel =
        Channel<ByteArray>(
            capacity = AUDIO_QUEUE_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    private val writerJob: Job =
        scope.launch {
            launch {
                for (text in controlChannel) {
                    runCatching { socket.send(Frame.Text(text)) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            return@launch
                        }
                }
            }
            launch {
                for (audio in audioChannel) {
                    runCatching { socket.send(Frame.Binary(fin = true, data = audio)) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            return@launch
                        }
                }
            }
        }

    fun sendText(text: String) {
        controlChannel.trySend(text)
    }

    fun sendAudio(pcmBytes: ByteArray) {
        audioChannel.trySend(pcmBytes)
    }

    suspend fun sendTextAndClose(
        text: String,
        reason: String,
    ) {
        stop()
        try {
            socket.send(Frame.Text(text))
            socket.close(CloseReason(CloseReason.Codes.NORMAL, reason.take(64)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Peer socket may already be closed.
        }
    }

    suspend fun closeQuietly() {
        stop()
        try {
            socket.close(CloseReason(CloseReason.Codes.NORMAL, "replaced"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Peer socket may already be closed.
        }
    }

    fun stop() {
        controlChannel.close()
        audioChannel.close()
        writerJob.cancel()
    }

    private companion object {
        const val CONTROL_QUEUE_CAPACITY = 64
        const val AUDIO_QUEUE_CAPACITY = 8
    }
}

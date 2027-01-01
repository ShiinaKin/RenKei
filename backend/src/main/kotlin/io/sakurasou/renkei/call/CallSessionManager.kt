package io.sakurasou.renkei.call

import io.ktor.websocket.WebSocketSession
import io.sakurasou.renkei.config.CallForwardingConfig
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

data class CreatedCallSession(
    val sessionId: String,
    val webToken: String,
    val sampleRate: Int,
    val codec: String,
    val quicUrl: String?,
    val expiresAtEpochMillis: Long,
)

class CallSessionManager(
    val config: CallForwardingConfig = CallForwardingConfig(),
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

    init {
        scope.launch {
            while (isActive) {
                delay(1_000L)
                purgeExpired()
            }
        }
    }

    fun createSession(
        publisherDeviceId: String,
        callerNumber: String,
        audioMode: String,
    ): CreatedCallSession {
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
            codec = CallForwardingConfig.DEFAULT_CODEC,
            quicUrl = config.quic?.androidQuicUrl(),
            expiresAtEpochMillis = expiresAt,
        )
    }

    suspend fun redeemWebToken(token: String): RedeemCallSessionResponse? {
        val tokenHash = sha256(token)
        val matched =
            sessions.values.firstOrNull { record ->
                MessageDigest.isEqual(record.webTokenHash, tokenHash)
            } ?: return null

        return matched.mutex.withLock {
            if (matched.state == CallSessionState.ENDED || matched.expiresAtEpochMillis <= clock()) {
                null
            } else {
                matched.toRedeemResponse(config)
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
                record.toRedeemResponse(config)
            }
        }
    }

    suspend fun attachAndroidSocket(
        sessionId: String,
        socket: WebSocketSession,
    ): Boolean = attachAndroidPeer(sessionId, WebSocketPeerTransport(socket, scope))

    suspend fun attachWebSocket(
        sessionId: String,
        socket: WebSocketSession,
    ): Boolean = attachWebPeer(sessionId, WebSocketPeerTransport(socket, scope))

    suspend fun detachAndroidSocket(
        sessionId: String,
        socket: WebSocketSession,
    ) {
        val record = sessions[sessionId] ?: return
        var webPeer: CallPeerTransport? = null
        record.mutex.withLock {
            val current = record.androidPeer as? WebSocketPeerTransport
            if (current?.socket === socket) {
                current.stop()
                record.androidPeer = null
                webPeer = record.webPeer
            }
        }
        webPeer?.sendControl(json.encodeToString(CallControlMessage(type = "peer", connected = false)))
    }

    suspend fun detachWebSocket(
        sessionId: String,
        socket: WebSocketSession,
    ) {
        val record = sessions[sessionId] ?: return
        var androidPeer: CallPeerTransport? = null
        record.mutex.withLock {
            val current = record.webPeer as? WebSocketPeerTransport
            if (current?.socket === socket) {
                current.stop()
                record.webPeer = null
                record.discardAbandonedAccept()
                androidPeer = record.androidPeer
            }
        }
        androidPeer?.sendControl(json.encodeToString(CallControlMessage(type = "peer", connected = false)))
    }

    suspend fun attachAndroidPeer(
        sessionId: String,
        peer: CallPeerTransport,
    ): Boolean {
        val record = sessions[sessionId] ?: return false
        val pending = mutableListOf<String>()
        var webPeer: CallPeerTransport? = null
        val attached =
            record.mutex.withLock {
                if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) {
                    false
                } else {
                    record.androidPeer?.closeQuietly()
                    record.androidPeer = peer
                    pending.addAll(record.pendingControlsForAndroid)
                    record.pendingControlsForAndroid.clear()
                    webPeer = record.webPeer
                    true
                }
            }
        if (!attached) {
            peer.stop()
            return false
        }

        pending.forEach { peer.sendControl(it) }
        webPeer?.sendControl(
            json.encodeToString(CallControlMessage(type = "peer", connected = true, transport = peer.transportName)),
        )
        if (webPeer != null) {
            peer.sendControl(
                json.encodeToString(
                    CallControlMessage(type = "peer", connected = true, transport = webPeer.transportName),
                ),
            )
        }
        return true
    }

    suspend fun attachWebPeer(
        sessionId: String,
        peer: CallPeerTransport,
    ): Boolean {
        val record = sessions[sessionId] ?: return false
        val pending = mutableListOf<String>()
        var androidPeer: CallPeerTransport? = null
        val attached =
            record.mutex.withLock {
                if (record.state != CallSessionState.RINGING || record.expiresAtEpochMillis <= clock()) {
                    false
                } else {
                    record.webPeer?.closeQuietly()
                    record.webPeer = peer
                    pending.addAll(record.pendingControlsForWeb)
                    record.pendingControlsForWeb.clear()
                    androidPeer = record.androidPeer
                    true
                }
            }
        if (!attached) {
            peer.stop()
            return false
        }

        pending.forEach { peer.sendControl(it) }
        androidPeer?.sendControl(
            json.encodeToString(CallControlMessage(type = "peer", connected = true, transport = peer.transportName)),
        )
        if (androidPeer != null) {
            peer.sendControl(
                json.encodeToString(
                    CallControlMessage(type = "peer", connected = true, transport = androidPeer.transportName),
                ),
            )
        }
        return true
    }

    suspend fun detachAndroidPeer(
        sessionId: String,
        peer: CallPeerTransport,
    ) {
        val record = sessions[sessionId] ?: return
        var webPeer: CallPeerTransport? = null
        record.mutex.withLock {
            if (record.androidPeer === peer) {
                peer.stop()
                record.androidPeer = null
                webPeer = record.webPeer
            }
        }
        webPeer?.sendControl(json.encodeToString(CallControlMessage(type = "peer", connected = false)))
    }

    suspend fun detachWebPeer(
        sessionId: String,
        peer: CallPeerTransport,
    ) {
        val record = sessions[sessionId] ?: return
        var androidPeer: CallPeerTransport? = null
        record.mutex.withLock {
            if (record.webPeer === peer) {
                peer.stop()
                record.webPeer = null
                record.discardAbandonedAccept()
                androidPeer = record.androidPeer
            }
        }
        androidPeer?.sendControl(json.encodeToString(CallControlMessage(type = "peer", connected = false)))
    }

    suspend fun relayControlFromAndroid(
        sessionId: String,
        rawText: String,
    ) {
        val record = sessions[sessionId] ?: return
        val message = runCatching { json.decodeFromString<CallControlMessage>(rawText) }.getOrNull()
        var target: CallPeerTransport? = null
        var shouldEnd = false
        var endReason = "ended"

        record.mutex.withLock {
            if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) return
            when (message?.type) {
                "state" -> {
                    message.audioMode?.takeIf(String::isNotBlank)?.let { record.audioMode = it }
                    message.codec?.takeIf(String::isNotBlank)?.let { record.codec = it }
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
            target?.sendControl(rawText)
        }
    }

    suspend fun relayControlFromWeb(
        sessionId: String,
        rawText: String,
    ) {
        val record = sessions[sessionId] ?: return
        val message = runCatching { json.decodeFromString<CallControlMessage>(rawText) }.getOrNull()
        var target: CallPeerTransport? = null

        record.mutex.withLock {
            if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) return
            if (message?.type == "accept") {
                if (record.state != CallSessionState.RINGING || record.webPeer == null) return
                message.codec?.takeIf(String::isNotBlank)?.let { record.codec = it }
                record.state = CallSessionState.CONNECTING
                record.expiresAtEpochMillis = clock() + config.activeSessionTtl.toMillis()
            }
            target = record.androidPeer
            if (target == null) {
                record.enqueueForAndroid(rawText)
            }
        }

        target?.sendControl(rawText)
    }

    fun relayAudioFromAndroid(
        sessionId: String,
        audioPacket: ByteArray,
    ) {
        val record = sessions[sessionId] ?: return
        if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) return
        record.webPeer?.sendAudio(audioPacket)
    }

    fun relayAudioFromWeb(
        sessionId: String,
        audioPacket: ByteArray,
    ) {
        val record = sessions[sessionId] ?: return
        if (record.state == CallSessionState.ENDED || record.expiresAtEpochMillis <= clock()) return
        record.androidPeer?.sendAudio(audioPacket)
    }

    suspend fun endSession(
        sessionId: String,
        reason: String,
    ): Boolean {
        val record = sessions.remove(sessionId) ?: return false
        var androidPeer: CallPeerTransport? = null
        var webPeer: CallPeerTransport? = null
        record.mutex.withLock {
            record.state = CallSessionState.ENDED
            androidPeer = record.androidPeer
            webPeer = record.webPeer
            record.androidPeer = null
            record.webPeer = null
        }

        val endFrame = json.encodeToString(CallControlMessage(type = "ended", reason = reason))
        androidPeer?.sendControlAndClose(endFrame, reason)
        webPeer?.sendControlAndClose(endFrame, reason)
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

    internal suspend fun purgeExpired() {
        for ((id, record) in sessions) {
            if (record.expiresAtEpochMillis > clock()) continue
            val peers = record.mutex.withLock {
                if (record.expiresAtEpochMillis > clock() || !sessions.remove(id, record)) return@withLock null
                record.state = CallSessionState.ENDED
                val attached = listOfNotNull(record.androidPeer, record.webPeer)
                record.androidPeer = null
                record.webPeer = null
                attached
            } ?: continue
            for (peer in peers) {
                scope.launch {
                    try {
                        withTimeoutOrNull(2_000L) { peer.closeQuietly("expired") }
                    } finally {
                        peer.stop()
                    }
                }
            }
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
    val ringingDeadline = expiresAtEpochMillis
    val mutex = Mutex()

    @Volatile
    var state: CallSessionState = CallSessionState.RINGING

    @Volatile
    var codec: String = CallForwardingConfig.DEFAULT_CODEC

    @Volatile
    var androidPeer: CallPeerTransport? = null

    @Volatile
    var webPeer: CallPeerTransport? = null

    val pendingControlsForAndroid = ArrayDeque<String>()
    val pendingControlsForWeb = ArrayDeque<String>()

    // A departed browser must not answer a call later when Android connects.
    fun discardAbandonedAccept() {
        if (androidPeer == null && state == CallSessionState.CONNECTING) {
            pendingControlsForAndroid.clear()
            state = CallSessionState.RINGING
            expiresAtEpochMillis = ringingDeadline
        }
    }

    fun toRedeemResponse(config: CallForwardingConfig): RedeemCallSessionResponse =
        RedeemCallSessionResponse(
            sessionId = sessionId,
            callerNumber = callerNumber,
            audioMode = audioMode,
            state = state.name,
            sampleRate = CallForwardingConfig.AUDIO_SAMPLE_RATE,
            codec = codec,
            wsToken = wsToken,
            wtUrl = config.quic?.webTransportUrl(sessionId),
            expiresAtEpochMillis = expiresAtEpochMillis,
        )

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

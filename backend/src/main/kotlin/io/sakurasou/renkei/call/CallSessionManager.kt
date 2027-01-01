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

private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

data class CreatedCallSession(
    val sessionId: String,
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
        callerName: String? = null,
    ): CreatedCallSession {
        val now = clock()
        val sessionId = randomToken(SESSION_ID_BYTES)
        val expiresAt = now + config.ringingSessionTtl.toMillis()
        val normalizedCallerNumber = callerNumber.trim().ifBlank { "未知号码" }.take(MAX_CALLER_LENGTH)
        val normalizedCallerName =
            callerName
                ?.trim()
                ?.takeIf { it.isNotBlank() && it != normalizedCallerNumber }
                ?.take(MAX_CALLER_LENGTH)

        val record =
            CallSessionRecord(
                sessionId = sessionId,
                publisherDeviceId = publisherDeviceId,
                callerNumber = normalizedCallerNumber,
                callerName = normalizedCallerName,
                audioMode = audioMode.trim().ifBlank { "AUTO" }.take(MAX_MODE_LENGTH),
                expiresAtEpochMillis = expiresAt,
            )
        sessions[sessionId] = record
        return CreatedCallSession(
            sessionId = sessionId,
            sampleRate = CallForwardingConfig.AUDIO_SAMPLE_RATE,
            codec = CallForwardingConfig.DEFAULT_CODEC,
            quicUrl = config.quic?.androidQuicUrl(),
            expiresAtEpochMillis = expiresAt,
        )
    }

    // Each Bark target gets a separate invitation. An invitation can open a ringing
    // page, but cannot recreate the secret of a browser that already answered.
    suspend fun issueWebToken(sessionId: String, subscriber: String): String? {
        val record = sessions[sessionId] ?: return null
        return record.mutex.withLock {
            if (sessions[sessionId] !== record || !record.live(clock()) || record.state != CallSessionState.RINGING) {
                return@withLock null
            }
            val token = sessionId + "." + randomToken(TOKEN_BYTES)
            record.invitations[digest(token)] = subscriber
            token
        }
    }

    suspend fun redeemWebToken(token: String): RedeemCallSessionResponse? {
        val record = sessions[token.substringBefore('.')] ?: return null
        return record.mutex.withLock {
            val now = clock()
            if (!record.live(now)) return null
            val subscriber = record.invitations[digest(token)] ?: return null
            val state = when {
                record.state == CallSessionState.RINGING -> "RINGING"
                record.state == CallSessionState.REJECTING -> return null
                record.canTransferTo(subscriber, now) -> "TRANSFER"
                else -> "ANSWERED_ELSEWHERE"
            }
            val wsToken = if (state == "ANSWERED_ELSEWHERE") "" else randomToken(TOKEN_BYTES)
            if (wsToken.isNotEmpty()) {
                // Bound unused credentials without evicting an attached browser or its resume key.
                val pending = record.tickets.filterValues { it == subscriber }
                if (pending.size >= MAX_TICKETS_PER_DEVICE) record.tickets.remove(pending.keys.first())
                record.tickets[digest(wsToken)] = subscriber
            }
            RedeemCallSessionResponse(
                sessionId = record.sessionId,
                callerNumber = record.callerNumber,
                callerName = record.callerName,
                audioMode = record.audioMode,
                state = state,
                codec = record.codec,
                wsToken = wsToken,
                wtUrl = config.quic?.webTransportUrl(record.sessionId),
                expiresAtEpochMillis = record.expiresAtEpochMillis,
            )
        }
    }

    suspend fun verifyAndroidOwnership(sessionId: String, publisherDeviceId: String): Boolean {
        val record = sessions[sessionId] ?: return false
        return record.mutex.withLock { record.publisherDeviceId == publisherDeviceId && record.live(clock()) }
    }

    suspend fun attachAndroidSocket(sessionId: String, socket: WebSocketSession): Boolean =
        attachAndroidPeer(sessionId, WebSocketPeerTransport(socket, scope))

    suspend fun detachAndroidSocket(sessionId: String, socket: WebSocketSession) {
        val peer = sessions[sessionId]?.androidPeer as? WebSocketPeerTransport ?: return
        if (peer.socket === socket) detachAndroidPeer(sessionId, peer)
    }

    suspend fun attachAndroidPeer(sessionId: String, peer: CallPeerTransport): Boolean {
        val record = sessions[sessionId]
        if (record == null) {
            peer.stop()
            return false
        }
        return record.mutex.withLock {
            if (!record.live(clock())) {
                peer.stop()
                return false
            }
            record.androidPeer?.let { previous -> scope.launch { previous.closeQuietly() } }
            record.androidPeer = peer
            if (record.dtmfEpoch > 0L) peer.sendControl(record.dtmfResetFrame())
            if (record.activePeer != null || record.candidates.isNotEmpty()) {
                peer.sendControl(peerFrame(record.activePeer ?: record.candidates.keys.first()))
                record.webPeers().forEach { it.sendControl(peerFrame(peer)) }
            }
            record.pendingAccept?.let { peer.sendControl(it) }
            record.pendingAccept = null
            true
        }
    }

    suspend fun detachAndroidPeer(sessionId: String, peer: CallPeerTransport) {
        val record = sessions[sessionId] ?: return
        record.mutex.withLock {
            if (record.androidPeer !== peer) return
            record.androidPeer = null
            peer.stop()
            record.webPeers().forEach { it.sendControl(peerFrame(null)) }
        }
    }

    fun webSocketPeer(socket: WebSocketSession) = WebSocketPeerTransport(socket, scope)

    // Authenticate and attach under the same lock. A redemption can race an answer.
    suspend fun attachWebPeer(sessionId: String, peer: CallPeerTransport, token: String): Boolean {
        val record = sessions[sessionId]
        if (record == null) {
            peer.stop()
            return false
        }
        val key = digest(token)
        val rejection = record.mutex.withLock {
            val now = clock()
            if (!record.live(now)) return@withLock "expired"
            val first = record.webPeers().isEmpty()
            val state = if (record.owner?.key == key) {
                // Only the original browser knows this key. A replacement invalidates
                // all delayed frames and detach events from the old transport.
                cancelTransfer(record)
                record.activePeer?.let { previous -> dismiss(previous, "reconnected") }
                record.switchPeer(peer)
                record.resumeUntil = 0
                record.state.name
            } else {
                val subscriber = record.tickets.remove(key)
                    ?: return@withLock if (record.owner != null) "answered_elsewhere" else "invalid_token"
                if (record.candidates.values.count { it.subscriber == subscriber } >= MAX_TICKETS_PER_DEVICE) {
                    return@withLock "too_many_pages"
                }
                val phase = when {
                    record.state == CallSessionState.RINGING -> "RINGING"
                    record.canTransferTo(subscriber, now) -> "TRANSFER"
                    else -> return@withLock "answered_elsewhere"
                }
                record.candidates[peer] = BrowserTicket(key, subscriber)
                phase
            }
            peer.sendControl(json.encodeToString(CallControlMessage(
                type = "ready", sessionId = sessionId, callerNumber = record.callerNumber,
                callerName = record.callerName,
                state = state, audioMode = record.audioMode, codec = record.codec,
                sampleRate = CallForwardingConfig.AUDIO_SAMPLE_RATE, transport = peer.transportName,
            )))
            record.androidPeer?.let { android ->
                peer.sendControl(peerFrame(android))
                if (first) android.sendControl(peerFrame(peer))
            }
            null
        }
        if (rejection != null) {
            peer.sendControlAndClose(endFrame(rejection), rejection)
            return false
        }
        return true
    }

    suspend fun detachWebPeer(sessionId: String, peer: CallPeerTransport) {
        val record = sessions[sessionId] ?: return
        record.mutex.withLock {
            if (record.activePeer === peer) {
                record.switchPeer(null)
                cancelTransfer(record)
                if (record.pendingAccept != null) {
                    // The phone never received this answer. Do not answer on behalf of a departed page.
                    record.pendingAccept = null
                    record.owner = null
                    record.state = CallSessionState.RINGING
                    record.expiresAtEpochMillis = record.ringingDeadline
                } else {
                    record.resumeUntil = clock() + RESUME_MILLIS
                }
            } else if (record.candidates.remove(peer) == null) {
                return
            }
            peer.stop()
            if (record.owner == null && record.candidates.isEmpty()) record.androidPeer?.sendControl(peerFrame(null))
        }
    }

    suspend fun relayControlFromAndroid(sessionId: String, rawText: String) {
        val record = sessions[sessionId] ?: return
        val message = runCatching { json.decodeFromString<CallControlMessage>(rawText) }.getOrNull() ?: return
        val end = record.mutex.withLock {
            if (!record.live(clock())) return
            when (message.type) {
                "dtmf_result" -> {
                    // No acknowledgement goes to a transfer candidate or a replacement browser.
                    if (record.state == CallSessionState.ACTIVE && message.dtmfEpoch == record.dtmfEpoch) {
                        record.activePeer?.sendControl(rawText)
                    }
                    return
                }
                "ended" -> return@withLock message.reason ?: "android_ended"
                "state" -> {
                    if (message.state == "IDLE") return@withLock message.detail ?: "call_ended"
                    if (message.state == "OFFHOOK") {
                        if (record.owner == null) return@withLock "answered_locally"
                        record.state = CallSessionState.ACTIVE
                        record.expiresAtEpochMillis = clock() + config.activeSessionTtl.toMillis()
                    } else if (record.state != CallSessionState.RINGING) return
                    message.audioMode?.takeIf(String::isNotBlank)?.let { record.audioMode = it }
                    message.codec?.takeIf(String::isNotBlank)?.let { record.codec = it }
                }
            }
            record.webPeers().forEach { it.sendControl(rawText) }
            null
        }
        if (end != null) endSession(sessionId, end)
    }

    suspend fun relayControlFromWeb(sessionId: String, peer: CallPeerTransport, rawText: String) {
        val record = sessions[sessionId] ?: return
        val message = runCatching { json.decodeFromString<CallControlMessage>(rawText) }.getOrNull() ?: return
        record.mutex.withLock {
            val now = clock()
            if (!record.live(now)) return
            val ticket = record.candidates[peer]
            if (ticket != null) {
                when (message.type) {
                    "accept" -> accept(record, peer, ticket, message, now)
                    "reject" -> {
                        // Only a ringing candidate may reject globally. A late command
                        // from a losing page cannot hang up the winning call.
                        if (record.state != CallSessionState.RINGING) return
                        val phone = record.androidPeer ?: return
                        record.state = CallSessionState.REJECTING
                        phone.sendControl(json.encodeToString(CallControlMessage(type = "reject")))
                        record.candidates.keys.forEach { dismiss(it, "rejected") }
                        record.candidates.clear()
                        record.tickets.clear()
                    }
                    "ignore" -> {
                        val local = record.candidates.filterValues { it.subscriber == ticket.subscriber }
                        local.keys.forEach {
                            record.candidates.remove(it)
                            dismiss(it, "ignored")
                        }
                        if (record.webPeers().isEmpty()) record.androidPeer?.sendControl(peerFrame(null))
                    }
                }
                return
            }
            if (record.activePeer !== peer) return
            when (message.type) {
                "hangup" -> {
                    if (record.pendingAccept != null) {
                        record.pendingAccept = null
                        record.state = CallSessionState.ENDED
                        scope.launch { endSession(sessionId, "cancelled") }
                    } else {
                        cancelTransfer(record)
                        record.androidPeer?.sendControl(rawText)
                    }
                }
                "dtmf" -> forwardDtmf(record, peer, message)
                "offer_transfer" -> if (record.state == CallSessionState.ACTIVE) {
                    record.transferUntil = now + TRANSFER_MILLIS
                    peer.sendControl(json.encodeToString(CallControlMessage(type = "transfer", connected = true)))
                }
                "cancel_transfer" -> cancelTransfer(record)
            }
        }
    }

    private fun forwardDtmf(record: CallSessionRecord, peer: CallPeerTransport, message: CallControlMessage) {
        val digit = message.digit?.singleOrNull()
        val failure = when {
            record.state != CallSessionState.ACTIVE -> "inactive"
            digit == null || digit !in "0123456789*#" -> "invalid"
            else -> {
                val command = CallControlMessage(
                    type = "dtmf", digit = digit.toString(), dtmfId = message.dtmfId, dtmfEpoch = record.dtmfEpoch,
                )
                if (record.androidPeer?.trySendControl(json.encodeToString(command)) == true) return
                "unavailable"
            }
        }
        peer.sendControl(json.encodeToString(CallControlMessage(
            type = "dtmf_result", dtmfId = message.dtmfId, reason = failure,
        )))
    }

    private fun accept(
        record: CallSessionRecord,
        peer: CallPeerTransport,
        ticket: BrowserTicket,
        message: CallControlMessage,
        now: Long,
    ) {
        val transfer = record.state == CallSessionState.ACTIVE
        if (transfer) {
            if (!record.canTransferTo(ticket.subscriber, now)) return
            if (message.codec != record.codec) {
                peer.sendControl(json.encodeToString(CallControlMessage(type = "error", message = "设备不支持当前通话编码")))
                return
            }
            record.activePeer?.let { dismiss(it, "transferred") }
        } else {
            if (record.state != CallSessionState.RINGING) return
            record.codec = message.codec?.takeIf { it == "opus" || it == "pcm" } ?: record.codec
            record.state = CallSessionState.CONNECTING
            record.expiresAtEpochMillis = now + config.activeSessionTtl.toMillis()
        }
        record.owner = ticket
        record.switchPeer(peer)
        record.transferUntil = 0
        record.tickets.clear()
        record.candidates.remove(peer)
        record.candidates.keys.forEach { dismiss(it, "answered_elsewhere") }
        record.candidates.clear()
        if (transfer) {
            peer.sendControl(json.encodeToString(CallControlMessage(type = "state", state = "OFFHOOK", codec = record.codec)))
        } else {
            val command = json.encodeToString(CallControlMessage(type = "accept", codec = record.codec))
            record.androidPeer?.sendControl(command) ?: run { record.pendingAccept = command }
        }
    }

    private fun cancelTransfer(record: CallSessionRecord) {
        if (record.transferUntil == 0L) return
        record.transferUntil = 0
        record.tickets.clear()
        record.candidates.keys.forEach { dismiss(it, "transfer_cancelled") }
        record.candidates.clear()
        record.activePeer?.sendControl(json.encodeToString(CallControlMessage(type = "transfer", connected = false)))
    }

    fun relayAudioFromAndroid(sessionId: String, audioPacket: ByteArray) {
        sessions[sessionId]?.sendToBrowser(audioPacket, clock())
    }

    fun relayAudioFromWeb(sessionId: String, peer: CallPeerTransport, audioPacket: ByteArray) {
        sessions[sessionId]?.sendToPhone(peer, audioPacket, clock())
    }

    suspend fun endSession(sessionId: String, reason: String): Boolean {
        val record = sessions.remove(sessionId) ?: return false
        val peers = record.mutex.withLock { record.finish() }
        peers.forEach { dismiss(it, reason) }
        logger.info("Ended call session {}: reason={}", sessionId.take(8), reason)
        return true
    }

    override fun close() {
        sessions.values.forEach { record ->
            record.androidPeer?.stop()
            record.webPeers().forEach { it.stop() }
        }
        sessions.clear()
        scope.cancel()
    }

    internal suspend fun purgeExpired() {
        for ((id, record) in sessions) {
            val now = clock()
            if (record.live(now) && (record.transferUntil == 0L || record.transferUntil > now)) continue
            record.mutex.withLock {
                if (!record.live(now)) {
                    if (!sessions.remove(id, record)) return@withLock
                    val reason = if (record.resumeUntil != 0L) "web_disconnected" else "expired"
                    record.finish().forEach { dismiss(it, reason) }
                } else if (record.transferUntil in 1..now) {
                    cancelTransfer(record)
                }
            }
        }
    }

    private fun peerFrame(peer: CallPeerTransport?) =
        json.encodeToString(CallControlMessage(type = "peer", connected = peer != null, transport = peer?.transportName))

    private fun endFrame(reason: String) = json.encodeToString(CallControlMessage(type = "ended", reason = reason))

    // Never wait for a slow losing browser while holding the session mutex.
    private fun dismiss(peer: CallPeerTransport, reason: String) {
        scope.launch {
            try {
                withTimeoutOrNull(2_000L) { peer.sendControlAndClose(endFrame(reason), reason) }
            } finally {
                peer.stop()
            }
        }
    }

    private fun randomToken(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun digest(value: String): String =
        Base64.getUrlEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

    private companion object {
        const val SESSION_ID_BYTES = 18
        const val TOKEN_BYTES = 32
        const val MAX_CALLER_LENGTH = 64
        const val MAX_MODE_LENGTH = 32
        const val MAX_TICKETS_PER_DEVICE = 8
        const val RESUME_MILLIS = 15_000L
        const val TRANSFER_MILLIS = 30_000L
    }
}

private data class BrowserTicket(val key: String, val subscriber: String)

private class CallSessionRecord(
    val sessionId: String,
    val publisherDeviceId: String,
    val callerNumber: String,
    val callerName: String?,
    var audioMode: String,
    @Volatile var expiresAtEpochMillis: Long,
) {
    val ringingDeadline = expiresAtEpochMillis
    val mutex = Mutex()
    val invitations = mutableMapOf<String, String>()
    val tickets = linkedMapOf<String, String>()
    val candidates = ConcurrentHashMap<CallPeerTransport, BrowserTicket>()
    var owner: BrowserTicket? = null
    var pendingAccept: String? = null
    var dtmfEpoch = 0L
        private set
    var codec = CallForwardingConfig.DEFAULT_CODEC
    @Volatile var state = CallSessionState.RINGING
    @Volatile var resumeUntil = 0L
    @Volatile var transferUntil = 0L
    @Volatile var androidPeer: CallPeerTransport? = null
    @Volatile var activePeer: CallPeerTransport? = null
        private set

    fun live(now: Long) = state != CallSessionState.ENDED && expiresAtEpochMillis > now &&
        (resumeUntil == 0L || resumeUntil > now)

    fun canTransferTo(subscriber: String, now: Long) =
        state == CallSessionState.ACTIVE && activePeer != null && transferUntil > now && owner?.subscriber != subscriber

    fun webPeers() = candidates.keys.toList() + listOfNotNull(activePeer)

    fun finish(): List<CallPeerTransport> {
        state = CallSessionState.ENDED
        val peers = webPeers() + listOfNotNull(androidPeer)
        androidPeer = null
        switchPeer(null)
        candidates.clear()
        return peers
    }

    @Synchronized
    fun sendToBrowser(packet: ByteArray, now: Long) {
        if (state == CallSessionState.ACTIVE && live(now)) activePeer?.sendAudio(packet)
    }

    private var lastSequence: Int? = null
    private var offset: Int? = null

    fun dtmfResetFrame() = json.encodeToString(CallControlMessage(type = "dtmf_reset", dtmfEpoch = dtmfEpoch))

    @Synchronized
    fun switchPeer(peer: CallPeerTransport?) {
        // The first owner starts at zero. Invalidate pending keys immediately when
        // the owner leaves, even while the call remains open for reconnection.
        if (activePeer != null && activePeer !== peer) {
            dtmfEpoch++
            androidPeer?.sendControl(dtmfResetFrame())
        }
        activePeer = peer
        offset = null
    }

    // Preserve the phone's sequence filter across browsers. Offset the new stream
    // once, keeping gaps, wrap-around and out-of-order packets intact.
    @Synchronized
    fun sendToPhone(peer: CallPeerTransport, packet: ByteArray, now: Long) {
        if (activePeer !== peer || state != CallSessionState.ACTIVE || !live(now)) return
        if (packet.size >= 6) {
            val header = java.nio.ByteBuffer.wrap(packet)
            val seq = header.getInt(2)
            val last = lastSequence
            val shift = offset ?: (if (last == null) 0 else last + 1 - seq).also { offset = it }
            val mapped = seq + shift
            if (last == null || mapped - last > 0) lastSequence = mapped
            if (shift != 0) header.putInt(2, mapped)
        }
        androidPeer?.sendAudio(packet)
    }
}

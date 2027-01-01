package io.sakurasou.renkei.call.quic

import com.auth0.jwt.interfaces.JWTVerifier
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicStreamChannel
import io.netty.handler.codec.quic.QuicStreamType
import io.netty.util.ReferenceCountUtil
import io.sakurasou.renkei.call.CallControlMessage
import io.sakurasou.renkei.call.CallPeerTransport
import io.sakurasou.renkei.call.CallSessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

internal class NettyRawQuicPeer(
    private val quicChannel: QuicChannel,
    private val controlStream: QuicStreamChannel,
) : CallPeerTransport {
    override val transportName: String = "quic"

    override fun sendControl(text: String) {
        trySendControl(text)
    }

    override fun trySendControl(text: String): Boolean {
        if (!controlStream.isActive) return false
        val bytes = (text + "\n").toByteArray(Charsets.UTF_8)
        val write = controlStream.writeAndFlush(Unpooled.wrappedBuffer(bytes))
        return !write.isDone || write.isSuccess
    }

    override fun sendAudio(bytes: ByteArray) {
        if (!quicChannel.isActive || bytes.isEmpty()) return
        val buf = quicChannel.alloc().buffer(bytes.size)
        buf.writeBytes(bytes)
        quicChannel.writeAndFlush(buf)
    }

    override suspend fun sendControlAndClose(
        text: String,
        reason: String,
    ) {
        sendControl(text)
        closeQuietly(reason)
    }

    override suspend fun closeQuietly(reason: String) {
        stop()
    }

    override fun stop() {
        if (controlStream.isActive) {
            controlStream.close()
        }
        if (quicChannel.isActive) {
            quicChannel.close()
        }
    }
}

/**
 * Handles Android raw QUIC connections negotiated via ALPN `renkei-quic`.
 * - Bidirectional QuicStreamChannel carries newline-delimited JSON control frames (first line = JWT auth).
 * - RFC 9221 QUIC Datagrams carry bare audio packets `[codec, flags, seq(4B), payload]`.
 */
internal class AndroidQuicConnectionHandler(
    private val sessionManager: CallSessionManager,
    private val jwtVerifier: JWTVerifier,
    private val scope: CoroutineScope,
) : ChannelInboundHandlerAdapter() {
    @Volatile
    private var authenticatedSessionId: String? = null

    @Volatile
    private var attachedPeer: NettyRawQuicPeer? = null

    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        when (msg) {
            is ByteBuf -> {
                try {
                    val sessionId = authenticatedSessionId
                    if (sessionId != null && msg.isReadable) {
                        val payload = ByteArray(msg.readableBytes())
                        msg.readBytes(payload)
                        sessionManager.relayAudioFromAndroid(sessionId, payload)
                    }
                } finally {
                    ReferenceCountUtil.release(msg)
                }
            }

            is QuicStreamChannel -> {
                if (msg.type() == QuicStreamType.BIDIRECTIONAL) {
                    msg.pipeline().addLast(
                        AndroidQuicControlStreamHandler(
                            connectionHandler = this,
                            sessionManager = sessionManager,
                            jwtVerifier = jwtVerifier,
                            scope = scope,
                        ),
                    )
                }
                ctx.fireChannelRead(msg)
            }

            else -> ctx.fireChannelRead(msg)
        }
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        detachIfAttached()
        super.channelInactive(ctx)
    }

    internal fun onAuthenticated(
        sessionId: String,
        peer: NettyRawQuicPeer,
    ) {
        authenticatedSessionId = sessionId
        attachedPeer = peer
    }

    internal fun detachIfAttached() {
        val sessionId = authenticatedSessionId ?: return
        val peer = attachedPeer ?: return
        authenticatedSessionId = null
        attachedPeer = null
        scope.launch { sessionManager.detachAndroidPeer(sessionId, peer) }
    }
}

private class AndroidQuicControlStreamHandler(
    private val connectionHandler: AndroidQuicConnectionHandler,
    private val sessionManager: CallSessionManager,
    private val jwtVerifier: JWTVerifier,
    private val scope: CoroutineScope,
) : ChannelInboundHandlerAdapter() {
    private enum class AuthState { WAITING_AUTH, AUTHENTICATING, AUTHENTICATED }

    private val lineBuffer = StringBuilder()
    private val pendingLines = ArrayDeque<String>()
    private var authState = AuthState.WAITING_AUTH

    @Volatile
    private var sessionId: String? = null

    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        if (msg !is ByteBuf) {
            ctx.fireChannelRead(msg)
            return
        }
        try {
            lineBuffer.append(msg.toString(Charsets.UTF_8))
            if (lineBuffer.length > MAX_CONTROL_LINE_CHARS) {
                androidQuicLogger.warn("Android QUIC control stream exceeded max line length")
                ctx.close()
                return
            }
            drainLines(ctx)
        } finally {
            ReferenceCountUtil.release(msg)
        }
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        connectionHandler.detachIfAttached()
        super.channelInactive(ctx)
    }

    private fun drainLines(ctx: ChannelHandlerContext) {
        while (true) {
            val newlineIdx = lineBuffer.indexOf("\n")
            if (newlineIdx < 0) break
            val line = lineBuffer.substring(0, newlineIdx).trim()
            lineBuffer.delete(0, newlineIdx + 1)
            if (line.isNotEmpty()) {
                handleLine(ctx, line)
            }
        }
    }

    private fun handleLine(
        ctx: ChannelHandlerContext,
        line: String,
    ) {
        when (authState) {
            AuthState.AUTHENTICATED -> {
                val currentSessionId = sessionId ?: return
                scope.launch { sessionManager.relayControlFromAndroid(currentSessionId, line) }
                return
            }

            AuthState.AUTHENTICATING -> {
                if (pendingLines.size < MAX_PENDING_CONTROL_LINES) {
                    pendingLines.addLast(line)
                }
                return
            }

            AuthState.WAITING_AUTH -> Unit
        }

        val authMsg = runCatching { androidQuicJson.decodeFromString<CallControlMessage>(line) }.getOrNull()
        val reqSessionId = authMsg?.takeIf { it.type == "auth" }?.sessionId?.trim()
        val jwtToken = authMsg?.takeIf { it.type == "auth" }?.token?.trim()
        if (reqSessionId.isNullOrBlank() || jwtToken.isNullOrBlank()) {
            androidQuicLogger.warn("Android QUIC control stream first frame was not valid auth")
            ctx.close()
            return
        }

        val deviceId =
            runCatching { jwtVerifier.verify(jwtToken).getClaim("device_id").asString() }
                .getOrNull()
                ?.takeIf(String::isNotBlank)
        if (deviceId == null) {
            androidQuicLogger.warn("Rejected invalid JWT on Android QUIC auth")
            ctx.close()
            return
        }

        authState = AuthState.AUTHENTICATING
        val stream = ctx.channel() as QuicStreamChannel
        val quicChannel = stream.parent()
        scope.launch {
            if (!sessionManager.verifyAndroidOwnership(reqSessionId, deviceId)) {
                androidQuicLogger.warn("Rejected unauthorized Android QUIC session={}", reqSessionId.take(8))
                stream.close()
                return@launch
            }
            val peer = NettyRawQuicPeer(quicChannel = quicChannel, controlStream = stream)
            val attached = sessionManager.attachAndroidPeer(reqSessionId, peer)
            if (!attached) {
                stream.close()
                return@launch
            }
            ctx.executor().execute {
                sessionId = reqSessionId
                authState = AuthState.AUTHENTICATED
                connectionHandler.onAuthenticated(reqSessionId, peer)
                peer.sendControl(
                    androidQuicJson.encodeToString(
                        CallControlMessage(
                            type = "ready",
                            sessionId = reqSessionId,
                            transport = peer.transportName,
                        ),
                    ),
                )
                androidQuicLogger.info("Attached Android QUIC peer for session={}", reqSessionId.take(8))
                val queued = pendingLines.toList()
                pendingLines.clear()
                if (queued.isNotEmpty()) {
                    scope.launch {
                        queued.forEach { queuedLine ->
                            sessionManager.relayControlFromAndroid(reqSessionId, queuedLine)
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_CONTROL_LINE_CHARS = 16_384
        const val MAX_PENDING_CONTROL_LINES = 16
    }
}

private val androidQuicJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
private val androidQuicLogger = LoggerFactory.getLogger("AndroidQuicHandlers")

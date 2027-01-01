package io.sakurasou.renkei.call.quic

import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.ByteToMessageDecoder
import io.netty.handler.codec.http3.DefaultHttp3Headers
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame
import io.netty.handler.codec.http3.Http3DataFrame
import io.netty.handler.codec.http3.Http3HeadersFrame
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler
import io.netty.handler.codec.quic.QuicChannel
import io.netty.handler.codec.quic.QuicStreamChannel
import io.netty.handler.codec.quic.QuicStreamResetException
import io.netty.handler.codec.quic.QuicStreamType
import io.netty.util.ReferenceCountUtil
import io.sakurasou.renkei.call.CallControlMessage
import io.sakurasou.renkei.call.CallPeerTransport
import io.sakurasou.renkei.call.CallSessionManager
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

internal class WebTransportSession(
    val connectStream: QuicStreamChannel,
    val connectStreamId: Long,
    val quarterStreamId: Long,
    val callSessionId: String,
) {
    @Volatile
    var peer: NettyWebTransportPeer? = null

    @Volatile
    var authenticated: Boolean = false

    // Accessed only on the parent QUIC event loop.
    var controlClaimed: Boolean = false
}

internal class WebTransportSessionRegistry {
    private val byConnectStreamId = ConcurrentHashMap<Long, WebTransportSession>()
    private val byQuarterStreamId = ConcurrentHashMap<Long, WebTransportSession>()

    fun register(session: WebTransportSession) {
        byConnectStreamId[session.connectStreamId] = session
        byQuarterStreamId[session.quarterStreamId] = session
    }

    fun findByConnectStreamId(connectStreamId: Long): WebTransportSession? = byConnectStreamId[connectStreamId]

    fun findByQuarterStreamId(quarterStreamId: Long): WebTransportSession? = byQuarterStreamId[quarterStreamId]

    fun remove(connectStreamId: Long): WebTransportSession? {
        val removed = byConnectStreamId.remove(connectStreamId) ?: return null
        byQuarterStreamId.remove(removed.quarterStreamId, removed)
        return removed
    }

    fun clearAll(): List<WebTransportSession> {
        val all = byConnectStreamId.values.toList()
        byConnectStreamId.clear()
        byQuarterStreamId.clear()
        return all
    }
}

private suspend fun ChannelFuture.awaitSuccess(): Boolean =
    suspendCancellableCoroutine { continuation ->
        val listener = ChannelFutureListener { continuation.resume(it.isSuccess) }
        addListener(listener)
        continuation.invokeOnCancellation { removeListener(listener) }
    }

internal class NettyWebTransportPeer(
    private val quicChannel: QuicChannel,
    private val controlStream: QuicStreamChannel,
    private val connectStream: QuicStreamChannel,
    private val quarterStreamId: Long,
) : CallPeerTransport {
    override val transportName: String = "wt"

    override fun sendControl(text: String) {
        if (!controlStream.isActive) return
        val bytes = (text + "\n").toByteArray(Charsets.UTF_8)
        controlStream.writeAndFlush(Unpooled.wrappedBuffer(bytes))
    }

    override fun sendAudio(bytes: ByteArray) {
        if (!quicChannel.isActive || bytes.isEmpty()) return
        val headerLen = QuicVarInt.encodedLength(quarterStreamId)
        val buf = quicChannel.alloc().buffer(headerLen + bytes.size)
        QuicVarInt.writeVarInt(buf, quarterStreamId)
        buf.writeBytes(bytes)
        quicChannel.writeAndFlush(buf)
    }

    override suspend fun sendControlAndClose(
        text: String,
        reason: String,
    ) {
        try {
            if (!controlStream.isActive) return
            // The CONNECT stream owns the WebTransport session. Keep it open while
            // the browser drains the final control frame and closes its side.
            withTimeoutOrNull(END_DRAIN_TIMEOUT_MS) {
                val frame = Unpooled.copiedBuffer(text + "\n", Charsets.UTF_8)
                if (!controlStream.writeAndFlush(frame).awaitSuccess()) return@withTimeoutOrNull
                if (!controlStream.shutdownOutput().awaitSuccess()) return@withTimeoutOrNull
                connectStream.closeFuture().awaitSuccess()
            }
        } finally {
            stop()
        }
    }

    override suspend fun closeQuietly(reason: String) {
        stop()
    }

    override fun stop() {
        if (controlStream.isActive) {
            controlStream.close()
        }
        if (connectStream.isActive) {
            connectStream.close()
        }
    }

    private companion object {
        const val END_DRAIN_TIMEOUT_MS = 1_500L
    }
}

/**
 * Sits before Http3ServerConnectionHandler on a QuicChannel to intercept incoming
 * RFC 9221/9297 HTTP/3 WebTransport datagrams (`ByteBuf`), while letting QuicStreamChannel pass through.
 */
internal class WebTransportDatagramHandler(
    private val registry: WebTransportSessionRegistry,
    private val sessionManager: CallSessionManager,
    private val scope: CoroutineScope,
) : ChannelInboundHandlerAdapter() {
    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        if (msg is ByteBuf) {
            try {
                val quarterStreamId = QuicVarInt.readVarInt(msg)
                if (quarterStreamId >= 0L && msg.isReadable) {
                    val wtSession = registry.findByQuarterStreamId(quarterStreamId)
                    if (wtSession != null && wtSession.authenticated) {
                        val payload = ByteArray(msg.readableBytes())
                        msg.readBytes(payload)
                        wtSession.peer?.let { sessionManager.relayAudioFromWeb(wtSession.callSessionId, it, payload) }
                    }
                }
            } finally {
                ReferenceCountUtil.release(msg)
            }
            return
        }
        ctx.fireChannelRead(msg)
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        val sessions = registry.clearAll()
        sessions.forEach { wtSession ->
            wtSession.peer?.let { peer ->
                scope.launch { sessionManager.detachWebPeer(wtSession.callSessionId, peer) }
            }
        }
        ctx.fireChannelInactive()
    }
}

/**
 * Sits after Http3ServerConnectionHandler on a QuicChannel so every new bidirectional
 * QuicStreamChannel gets a sniffer at pipeline head before Http3FrameCodec.
 */
internal class WebTransportBidiSnifferInstaller(
    private val registry: WebTransportSessionRegistry,
    private val sessionManager: CallSessionManager,
    private val scope: CoroutineScope,
) : ChannelInboundHandlerAdapter() {
    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        if (msg is QuicStreamChannel && msg.type() == QuicStreamType.BIDIRECTIONAL) {
            msg.pipeline().addFirst(
                SNIFFER_HANDLER_NAME,
                WebTransportBidiSniffer(registry, sessionManager, scope),
            )
        }
        ctx.fireChannelRead(msg)
    }

    private companion object {
        const val SNIFFER_HANDLER_NAME = "wt-bidi-sniffer"
    }
}

/**
 * Peeks the opening QUIC varint on an inbound bidirectional stream.
 * - 0x41 (WEBTRANSPORT_STREAM) + connectStreamId -> strips HTTP/3 handlers and attaches control stream handler.
 * - Anything else (e.g. 0x01 HTTP/3 HEADERS) -> removes itself and replays untouched bytes into Http3FrameCodec.
 */
internal class WebTransportBidiSniffer(
    private val registry: WebTransportSessionRegistry,
    private val sessionManager: CallSessionManager,
    private val scope: CoroutineScope,
) : ByteToMessageDecoder() {
    override fun decode(
        ctx: ChannelHandlerContext,
        buf: ByteBuf,
        out: MutableList<Any>,
    ) {
        val startIndex = buf.readerIndex()
        val firstVarInt = QuicVarInt.readVarInt(buf)
        if (firstVarInt < 0L) {
            buf.readerIndex(startIndex)
            return
        }

        val pipeline = ctx.pipeline()
        if (firstVarInt == WEBTRANSPORT_BIDI_STREAM_TYPE) {
            val connectStreamId = QuicVarInt.readVarInt(buf)
            if (connectStreamId < 0L) {
                buf.readerIndex(startIndex)
                return
            }
            val namesToRemove = pipeline.names().filter { it != ctx.name() }
            namesToRemove.forEach { name ->
                if (pipeline.get(name) != null) {
                    pipeline.remove(name)
                }
            }
            pipeline.addLast(
                WebTransportControlStreamHandler(
                    connectStreamId = connectStreamId,
                    registry = registry,
                    sessionManager = sessionManager,
                    scope = scope,
                ),
            )
            pipeline.remove(this)
        } else {
            buf.readerIndex(startIndex)
            pipeline.remove(this)
        }
    }

    private companion object {
        const val WEBTRANSPORT_BIDI_STREAM_TYPE = 0x41L
    }
}

/**
 * Handles HTTP/3 Extended CONNECT (`:protocol = webtransport`) requests on `/call/wt/web/{sessionId}`.
 */
internal class WebTransportConnectHandler(
    private val registry: WebTransportSessionRegistry,
    private val sessionManager: CallSessionManager,
    private val scope: CoroutineScope,
) : Http3RequestStreamInboundHandler() {
    private var registeredStreamId: Long? = null

    override fun channelRead(
        ctx: ChannelHandlerContext,
        frame: Http3HeadersFrame,
    ) {
        val headers = frame.headers()
        val method = headers.method()?.toString().orEmpty()
        val protocol = headers.protocol()?.toString().orEmpty()
        val rawPath = headers.path()?.toString().orEmpty().substringBefore('?')

        val isWebTransportProtocol =
            protocol.equals("webtransport", ignoreCase = true) ||
                protocol.equals("webtransport-h3", ignoreCase = true)
        if (method.equals("CONNECT", ignoreCase = true) && isWebTransportProtocol) {
            val callSessionId = extractWebSessionId(rawPath)
            if (callSessionId != null) {
                val stream = ctx.channel() as QuicStreamChannel
                val connectStreamId = stream.streamId()
                val session =
                    WebTransportSession(
                        connectStream = stream,
                        connectStreamId = connectStreamId,
                        quarterStreamId = connectStreamId ushr 2,
                        callSessionId = callSessionId,
                    )
                registry.register(session)
                registeredStreamId = connectStreamId

                val responseHeaders =
                    DefaultHttp3Headers()
                        .status("200")
                        .apply {
                            if (protocol.equals("webtransport", ignoreCase = true)) {
                                add("sec-webtransport-http3-draft", "draft02")
                            }
                        }
                ctx.writeAndFlush(DefaultHttp3HeadersFrame(responseHeaders))
                wtLogger.info(
                    "Accepted WebTransport CONNECT: callSession={}, connectStreamId={}",
                    callSessionId.take(8),
                    connectStreamId,
                )
                return
            }
            val notFound = DefaultHttp3Headers().status("404")
            ctx.writeAndFlush(DefaultHttp3HeadersFrame(notFound))
            ctx.close()
            return
        }

        val badRequest = DefaultHttp3Headers().status("400")
        ctx.writeAndFlush(DefaultHttp3HeadersFrame(badRequest))
        ctx.close()
    }

    override fun channelRead(
        ctx: ChannelHandlerContext,
        frame: Http3DataFrame,
    ) {
        ReferenceCountUtil.release(frame)
    }

    override fun channelInputClosed(ctx: ChannelHandlerContext) {
        cleanupSession()
        ctx.close()
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        cleanupSession()
        super.channelInactive(ctx)
    }

    private fun cleanupSession() {
        val streamId = registeredStreamId ?: return
        registeredStreamId = null
        val removed = registry.remove(streamId) ?: return
        removed.peer?.let { peer ->
            scope.launch { sessionManager.detachWebPeer(removed.callSessionId, peer) }
        }
    }

    private companion object {
        const val WEB_PATH_PREFIX = "/call/wt/web/"

        fun extractWebSessionId(path: String): String? {
            if (!path.startsWith(WEB_PATH_PREFIX)) return null
            val id = path.removePrefix(WEB_PATH_PREFIX).trim('/')
            return id.takeIf { it.isNotBlank() && '/' !in it }
        }
    }
}

/**
 * Newline-delimited JSON control channel over a WebTransport bidirectional stream.
 * First line must authenticate with `{"type":"auth","token":"<wsToken>"}`.
 */
internal class WebTransportControlStreamHandler(
    private val connectStreamId: Long,
    private val registry: WebTransportSessionRegistry,
    private val sessionManager: CallSessionManager,
    private val scope: CoroutineScope,
) : ChannelInboundHandlerAdapter() {
    private enum class AuthState { WAITING_AUTH, AUTHENTICATING, AUTHENTICATED }

    private val lineBuffer = StringBuilder()
    // One reader processes controls in stream order, including controls sent during auth.
    private val controls = Channel<String>(MAX_PENDING_CONTROL_LINES)
    private var authState = AuthState.WAITING_AUTH

    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        if (msg !is ByteBuf) {
            ctx.fireChannelRead(msg)
            return
        }
        try {
            val chunk = msg.toString(Charsets.UTF_8)
            lineBuffer.append(chunk)
            if (lineBuffer.length > MAX_CONTROL_LINE_CHARS) {
                wtLogger.warn("WebTransport control stream exceeded max line length")
                ctx.close()
                return
            }
            drainLines(ctx)
        } finally {
            ReferenceCountUtil.release(msg)
        }
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        controls.close()
        super.channelInactive(ctx)
    }

    override fun exceptionCaught(
        ctx: ChannelHandlerContext,
        cause: Throwable,
    ) {
        if (cause is QuicStreamResetException) {
            wtLogger.debug("WebTransport control stream reset by peer: {}", cause.message)
        } else {
            wtLogger.warn("WebTransport control stream error", cause)
        }
        ctx.close()
    }

    private fun drainLines(ctx: ChannelHandlerContext) {
        while (true) {
            val newlineIdx = lineBuffer.indexOf("\n")
            if (newlineIdx < 0) break
            val line = lineBuffer.substring(0, newlineIdx).trim()
            lineBuffer.delete(0, newlineIdx + 1)
            if (line.isNotEmpty()) {
                handleControlLine(ctx, line)
            }
        }
    }

    private fun handleControlLine(
        ctx: ChannelHandlerContext,
        line: String,
    ) {
        when (authState) {
            AuthState.AUTHENTICATED, AuthState.AUTHENTICATING -> {
                if (!controls.trySend(line).isSuccess) ctx.close()
                return
            }
            AuthState.WAITING_AUTH -> Unit
        }

        val wtSession = registry.findByConnectStreamId(connectStreamId)
        if (wtSession == null) {
            wtLogger.warn("WebTransport control stream references unknown sessionId={}", connectStreamId)
            ctx.close()
            return
        }
        val authMsg = runCatching { wtJson.decodeFromString<CallControlMessage>(line) }.getOrNull()
        val token = authMsg?.takeIf { it.type == "auth" }?.token?.trim()
        if (token.isNullOrBlank()) {
            wtLogger.warn("WebTransport control stream first frame was not auth")
            ctx.close()
            return
        }

        if (wtSession.controlClaimed) {
            ctx.close()
            return
        }
        wtSession.controlClaimed = true
        authState = AuthState.AUTHENTICATING
        val stream = ctx.channel() as QuicStreamChannel
        val quicChannel = stream.parent()
        scope.launch {
            val peer =
                NettyWebTransportPeer(
                    quicChannel = quicChannel,
                    controlStream = stream,
                    connectStream = wtSession.connectStream,
                    quarterStreamId = wtSession.quarterStreamId,
                )
            val attached = sessionManager.attachWebPeer(wtSession.callSessionId, peer, token)
            if (!attached) {
                stream.close()
                return@launch
            }
            ctx.executor().execute {
                if (!stream.isActive || !wtSession.connectStream.isActive || wtSession.peer != null) {
                    scope.launch { sessionManager.detachWebPeer(wtSession.callSessionId, peer) }
                    stream.close()
                    return@execute
                }
                wtSession.peer = peer
                wtSession.authenticated = true
                authState = AuthState.AUTHENTICATED
                scope.launch {
                    try {
                        for (control in controls) {
                            sessionManager.relayControlFromWeb(wtSession.callSessionId, peer, control)
                        }
                    } finally {
                        sessionManager.detachWebPeer(wtSession.callSessionId, peer)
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

private val wtJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
private val wtLogger = LoggerFactory.getLogger("WebTransportHandlers")

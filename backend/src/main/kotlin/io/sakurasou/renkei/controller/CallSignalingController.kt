package io.sakurasou.renkei.controller

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.sakurasou.renkei.call.CallControlMessage
import io.sakurasou.renkei.call.CallNotificationDispatcher
import io.sakurasou.renkei.call.CallSessionManager
import io.sakurasou.renkei.call.CreateCallSessionRequest
import io.sakurasou.renkei.call.CreateCallSessionResponse
import io.sakurasou.renkei.call.EndCallSessionRequest
import io.sakurasou.renkei.call.RedeemCallSessionRequest
import io.sakurasou.renkei.extension.getDeviceUniqueID
import io.sakurasou.renkei.util.logReference
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

private val callJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
private val callLogger = LoggerFactory.getLogger("CallSignalingController")
private const val WEB_AUTH_TIMEOUT_MILLIS = 10_000L
private const val IMMUTABLE_ASSET_CACHE_CONTROL = "public, max-age=31536000, immutable"
private val CALL_CSS_CONTENT_TYPE = ContentType.Text.CSS.withCharset(Charsets.UTF_8)
private val CALL_JS_CONTENT_TYPE = ContentType.Text.JavaScript.withCharset(Charsets.UTF_8)

private suspend fun ApplicationCall.respondCallStaticAsset(
    bytes: ByteArray,
    contentType: ContentType,
    version: String,
) {
    val cacheControl =
        if (request.queryParameters["v"] == version) IMMUTABLE_ASSET_CACHE_CONTROL else "no-cache"
    response.header(HttpHeaders.CacheControl, cacheControl)
    response.header("X-Content-Type-Options", "nosniff")
    respondBytes(bytes, contentType, HttpStatusCode.OK)
}

fun Route.publicCallRoutes(sessionManager: CallSessionManager) {
    route("call") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("Referrer-Policy", "no-referrer")
            call.response.header("X-Robots-Tag", "noindex, nofollow")
            call.response.header("X-Content-Type-Options", "nosniff")
            val quicOrigin = sessionManager.config.quic?.publicOrigin?.let { " $it" }.orEmpty()
            call.response.header(
                "Content-Security-Policy",
                "default-src 'none'; img-src 'self'; style-src 'self'; script-src 'self'; worker-src 'self'; connect-src 'self' ws: wss:$quicOrigin",
            )
            call.respondText(CallWebAssets.indexHtml, ContentType.Text.Html, HttpStatusCode.OK)
        }

        get("call.css") {
            call.respondCallStaticAsset(CallWebAssets.cssBytes, CALL_CSS_CONTENT_TYPE, CallWebAssets.cssVersion)
        }

        get("call.js") {
            call.respondCallStaticAsset(CallWebAssets.jsBytes, CALL_JS_CONTENT_TYPE, CallWebAssets.jsVersion)
        }

        get("audio-worklet.js") {
            call.respondCallStaticAsset(CallWebAssets.workletBytes, CALL_JS_CONTENT_TYPE, CallWebAssets.workletVersion)
        }

        post("redeem") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val request = call.receive<RedeemCallSessionRequest>()
            val token = request.token.trim()
            if (token.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, "Missing call token")
                return@post
            }
            val session = sessionManager.redeemWebToken(token)
            if (session == null) {
                call.respond(HttpStatusCode.Gone, "Call session is invalid, expired, or ended")
                return@post
            }
            call.respond(HttpStatusCode.OK, session)
        }

        webSocket("ws/web/{sessionId}") {
            val sessionId = call.parameters["sessionId"]?.trim().orEmpty()
            if (sessionId.isBlank()) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Missing sessionId"))
                return@webSocket
            }

            val authFrame = withTimeoutOrNull(WEB_AUTH_TIMEOUT_MILLIS) { incoming.receiveCatching().getOrNull() }
            val authMsg =
                (authFrame as? Frame.Text)
                    ?.let { runCatching { callJson.decodeFromString<CallControlMessage>(it.readText()) }.getOrNull() }
            val wsToken = authMsg?.takeIf { it.type == "auth" }?.token?.trim()
            if (wsToken.isNullOrBlank()) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                return@webSocket
            }

            val peer = sessionManager.webSocketPeer(this)
            try {
                if (!sessionManager.attachWebPeer(sessionId, peer, wsToken)) return@webSocket
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Text -> sessionManager.relayControlFromWeb(sessionId, peer, frame.readText())
                        is Frame.Binary -> sessionManager.relayAudioFromWeb(sessionId, peer, frame.readBytes())
                        else -> Unit
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    sessionManager.detachWebPeer(sessionId, peer)
                    peer.stop()
                }
            }
        }
    }
}

fun Route.authenticatedCallRoutes(
    sessionManager: CallSessionManager,
    callNotificationDispatcher: CallNotificationDispatcher,
) {
    route("call") {
        post("sessions") {
            val publisherDeviceId = call.getDeviceUniqueID()
            val request = call.receive<CreateCallSessionRequest>()
            val eventId = call.request.headers["X-RenKei-Event-Id"]
            if (eventId != null && (eventId.isBlank() || eventId.length > 64)) {
                call.respond(HttpStatusCode.BadRequest, "Invalid event ID")
                return@post
            }
            val created =
                sessionManager.createSession(
                    publisherDeviceId = publisherDeviceId,
                    callerNumber = request.callerNumber,
                    audioMode = request.audioMode,
                    callerName = request.callerName,
                )
            val notified =
                callNotificationDispatcher.notifyIncomingCall(
                    publisherDeviceId = publisherDeviceId,
                    sessionId = created.sessionId,
                    callerNumber = request.callerNumber,
                    webTokenFor = { subscriber -> sessionManager.issueWebToken(created.sessionId, subscriber) },
                    eventId = eventId,
                    callerName = request.callerName,
                )
            callLogger.info(
                "Created call session: sessionId={}, publisherRef={}, notifiedSubscribers={}",
                created.sessionId.take(8),
                logReference(publisherDeviceId),
                notified.accepted,
            )
            call.respond(
                HttpStatusCode.Created,
                CreateCallSessionResponse(
                    sessionId = created.sessionId,
                    sampleRate = created.sampleRate,
                    codec = created.codec,
                    quicUrl = created.quicUrl,
                    expiresAtEpochMillis = created.expiresAtEpochMillis,
                    notifiedSubscribers = notified.accepted,
                    queuedSubscribers = notified.queued,
                ),
            )
        }

        post("sessions/{sessionId}/ended") {
            val publisherDeviceId = call.getDeviceUniqueID()
            val sessionId = call.parameters["sessionId"]?.trim().orEmpty()
            if (sessionId.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, "Missing sessionId")
                return@post
            }
            if (!sessionManager.verifyAndroidOwnership(sessionId, publisherDeviceId)) {
                call.respond(HttpStatusCode.NotFound, "Call session not found")
                return@post
            }
            val request = runCatching { call.receive<EndCallSessionRequest>() }.getOrDefault(EndCallSessionRequest())
            sessionManager.endSession(sessionId, request.reason)
            call.respond(HttpStatusCode.NoContent)
        }

        webSocket("ws/android/{sessionId}") {
            val publisherDeviceId = call.getDeviceUniqueID()
            val sessionId = call.parameters["sessionId"]?.trim().orEmpty()
            if (sessionId.isBlank() || !sessionManager.verifyAndroidOwnership(sessionId, publisherDeviceId)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized or unknown session"))
                return@webSocket
            }

            val attached = sessionManager.attachAndroidSocket(sessionId, this)
            if (!attached) {
                close(CloseReason(CloseReason.Codes.NORMAL, "Session ended"))
                return@webSocket
            }

            try {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Text -> sessionManager.relayControlFromAndroid(sessionId, frame.readText())
                        is Frame.Binary -> sessionManager.relayAudioFromAndroid(sessionId, frame.readBytes())
                        else -> Unit
                    }
                }
            } finally {
                sessionManager.detachAndroidSocket(sessionId, this)
            }
        }
    }
}

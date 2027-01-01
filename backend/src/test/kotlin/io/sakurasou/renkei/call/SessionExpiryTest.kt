package io.sakurasou.renkei.call

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class SessionExpiryTest {
    @Test
    fun anotherBrowserCannotReplaceAcceptedSessionOrInheritPendingAccept() = runBlocking {
        val manager = CallSessionManager()
        try {
            val session = manager.createSession("device", "caller", "AUTO")
            val invite = checkNotNull(manager.issueWebToken(session.sessionId, "ios"))
            val ticket = checkNotNull(manager.redeemWebToken(invite)).wsToken
            val second = checkNotNull(manager.redeemWebToken(invite)).wsToken
            val controls = mutableListOf<String>()
            fun peer() = object : CallPeerTransport {
                override val transportName = "test"
                override fun sendAudio(bytes: ByteArray) = Unit
                override fun sendControl(text: String) { controls.add(text) }
                override suspend fun sendControlAndClose(text: String, reason: String) = Unit
                override suspend fun closeQuietly(reason: String) = Unit
                override fun stop() = Unit
            }
            val browser = peer()
            assertTrue(manager.attachWebPeer(session.sessionId, browser, ticket))
            manager.relayControlFromWeb(session.sessionId, browser, """{"type":"accept"}""")
            assertFalse(manager.attachWebPeer(session.sessionId, peer(), second))
            manager.detachWebPeer(session.sessionId, browser)
            assertTrue(manager.attachAndroidPeer(session.sessionId, peer()))
            assertTrue(controls.none { "accept" in it })
        } finally {
            manager.close()
        }
    }

    @Test
    fun expiryBlocksMediaAndLateAcceptAndClosesPeerWithoutNewRequests() = runBlocking {
        var now = 1L
        val manager = CallSessionManager(clock = { now })
        try {
            val session = manager.createSession("device", "caller", "AUTO")
            val closed = CompletableDeferred<Unit>()
            var packets = 0
            val peer = object : CallPeerTransport {
                override val transportName = "test"
                override fun sendAudio(bytes: ByteArray) { packets++ }
                override fun sendControl(text: String) = Unit
                override suspend fun sendControlAndClose(text: String, reason: String) = stop()
                override suspend fun closeQuietly(reason: String) = stop()
                override fun stop() { closed.complete(Unit) }
            }
            val invite = checkNotNull(manager.issueWebToken(session.sessionId, "ios"))
            manager.attachWebPeer(session.sessionId, peer, checkNotNull(manager.redeemWebToken(invite)).wsToken)
            now = session.expiresAtEpochMillis
            manager.relayControlFromWeb(session.sessionId, peer, """{"type":"accept"}""")
            manager.relayAudioFromAndroid(session.sessionId, byteArrayOf(1))
            assertEquals(0, packets)
            withTimeout(4_000L) { closed.await() }
            assertNull(manager.redeemWebToken(invite))
        } finally {
            manager.close()
        }
    }
}

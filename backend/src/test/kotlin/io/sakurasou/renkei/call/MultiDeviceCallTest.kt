package io.sakurasou.renkei.call

import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class MultiDeviceCallTest {
    private class Peer : CallPeerTransport {
        override val transportName = "test"
        val controls = CopyOnWriteArrayList<CallControlMessage>()
        val audio = CopyOnWriteArrayList<ByteArray>()
        val closed = CompletableDeferred<String>()

        var lastControlText = ""
        override fun sendControl(text: String) {
            lastControlText = text
            controls.add(Json.decodeFromString<CallControlMessage>(text))
        }
        override fun sendAudio(bytes: ByteArray) { audio.add(bytes.copyOf()) }
        override suspend fun sendControlAndClose(text: String, reason: String) {
            sendControl(text)
            closed.complete(reason)
        }
        override suspend fun closeQuietly(reason: String) { closed.complete(reason) }
        override fun stop() = Unit
        suspend fun reason() = withTimeout(2_000) { closed.await() }
    }

    private class Call : AutoCloseable {
        var now = 1L
        val manager = CallSessionManager(clock = { now })
        val id = manager.createSession("phone", "caller", "AUTO").sessionId
        val phone = Peer()
        suspend fun invite(subscriber: String) = checkNotNull(manager.issueWebToken(id, subscriber))
        suspend fun redeem(invite: String) = checkNotNull(manager.redeemWebToken(invite))
        suspend fun open(key: String) = Peer().also { assertTrue(manager.attachWebPeer(id, it, key)) }
        suspend fun send(peer: Peer, type: String, codec: String = "opus") {
            val control = CallControlMessage(type, codec = codec, digit = if (type == "dtmf") "1" else null)
            manager.relayControlFromWeb(id, peer, Json.encodeToString(control))
        }
        suspend fun answer(peer: Peer) {
            send(peer, "accept")
            offHook()
        }
        suspend fun offHook() {
            manager.relayControlFromAndroid(id, """{"type":"state","state":"OFFHOOK","codec":"opus"}""")
        }
        fun transmit(peer: Peer, seq: Int) {
            val packet = ByteBuffer.allocate(7).put(1).put(0).putInt(seq).put(42).array()
            manager.relayAudioFromWeb(id, peer, packet)
        }
        fun received() = phone.audio.map { ByteBuffer.wrap(it).getInt(2) }
        override fun close() = manager.close()
    }

    private fun testCall(block: suspend Call.() -> Unit) = runBlocking {
        Call().use {
            assertTrue(it.manager.attachAndroidPeer(it.id, it.phone))
            it.block()
        }
    }

    @Test
    fun simultaneousAnswersElectOneOwnerAndRejectLateControls() = testCall {
        val inviteA = invite("iphone")
        val inviteB = invite("ipad")
        assertNotEquals(inviteA, inviteB)
        val aKey = redeem(inviteA).wsToken
        val bKey = redeem(inviteB).wsToken
        assertNotEquals(aKey, bKey)
        val delayed = redeem(inviteA).wsToken
        val a = open(aKey)
        val b = open(bKey)
        assertFalse(a.closed.isCompleted)
        assertFalse(b.closed.isCompleted)
        assertEquals(1, phone.controls.count { it.type == "peer" && it.connected == true })
        send(a, "hangup")
        transmit(a, 5)
        manager.relayAudioFromAndroid(id, byteArrayOf(1))
        assertTrue(phone.audio.isEmpty() && a.audio.isEmpty() && b.audio.isEmpty())
        coroutineScope {
            val start = CompletableDeferred<Unit>()
            val tasks = listOf(a, b).map { peer -> async(Dispatchers.Default) {
                start.await()
                send(peer, "accept")
            } }
            start.complete(Unit)
            tasks.awaitAll()
        }
        offHook()
        val winner = listOf(a, b).single { it.controls.any { msg -> msg.state == "OFFHOOK" } }
        val loser = if (winner == a) b else a
        assertEquals("answered_elsewhere", loser.reason())
        assertEquals("ANSWERED_ELSEWHERE", redeem(inviteA).state)
        assertEquals("", redeem(inviteB).wsToken)
        assertFalse(manager.attachWebPeer(id, Peer(), delayed))
        for (type in listOf("accept", "reject", "hangup", "dtmf", "offer_transfer")) send(loser, type)
        manager.detachWebPeer(id, loser)
        assertEquals("ANSWERED_ELSEWHERE", redeem(inviteB).state)
        transmit(loser, 7)
        transmit(winner, 8)
        manager.relayAudioFromAndroid(id, byteArrayOf(2))
        assertEquals(listOf(8), received())
        assertTrue(loser.audio.isEmpty())
        assertEquals(1, winner.audio.size)
        assertEquals(listOf("peer", "accept"), phone.controls.map { it.type })
        send(winner, "dtmf")
        send(winner, "hangup")
        assertEquals(listOf("dtmf", "hangup"), phone.controls.takeLast(2).map { it.type })
    }

    @Test
    fun ignoreDoesNotRejectThePhoneOrDisconnectOtherPages() = testCall {
        val link = invite("a")
        val a = open(redeem(link).wsToken)
        val duplicateTab = open(redeem(link).wsToken)
        val b = open(redeem(invite("b")).wsToken)
        send(a, "ignore")
        assertEquals("ignored", duplicateTab.reason())
        assertEquals("ignored", a.reason())
        manager.detachWebPeer(id, a)
        send(a, "accept")
        answer(b)
        assertEquals(listOf("peer", "accept"), phone.controls.map { it.type })
        assertFalse(b.closed.isCompleted)
    }

    @Test
    fun confirmedRejectEndsRingingForAllDevicesAndBlocksALateAccept() = testCall {
        val link = invite("a")
        val a = open(redeem(link).wsToken)
        val b = open(redeem(invite("b")).wsToken)
        send(a, "reject")
        send(b, "accept")
        assertEquals("rejected", a.reason())
        assertEquals("rejected", b.reason())
        assertNull(manager.redeemWebToken(link))
        assertEquals(listOf("peer", "reject"), phone.controls.map { it.type })
    }

    @Test
    fun reconnectUsesOriginalBrowserKeyAndExpiresWithoutHangingUpThePhone() = testCall {
        val invite = invite("a")
        val key = redeem(invite).wsToken
        val a = open(key)
        answer(a)
        manager.detachWebPeer(id, a)
        assertFalse(manager.attachWebPeer(id, Peer(), "wrong-key"))
        assertEquals("", redeem(invite).wsToken)
        now += 14_000
        val resumed = open(key)
        assertEquals("ACTIVE", resumed.controls.first().state)
        manager.detachWebPeer(id, a)
        send(a, "hangup")
        transmit(a, 1)
        transmit(resumed, 2)
        assertEquals(listOf(2), received())
        assertEquals(1, phone.controls.count { it.type == "accept" })
        manager.detachWebPeer(id, resumed)
        now += 15_000
        assertFalse(manager.attachWebPeer(id, Peer(), key))
        manager.purgeExpired()
        assertEquals("web_disconnected", phone.reason())
        assertNull(manager.redeemWebToken(invite))
        assertTrue(phone.controls.none { it.type == "hangup" || it.type == "reject" })
    }

    @Test
    fun transferRequiresConsentAndPreservesStreamSequence() = testCall {
        val linkA = invite("a")
        val linkB = invite("b")
        val key = redeem(linkA).wsToken
        val a = open(key)
        answer(a)
        transmit(a, 42)
        send(a, "offer_transfer")
        assertEquals("ANSWERED_ELSEWHERE", redeem(linkA).state)
        val offer = redeem(linkB)
        assertEquals("TRANSFER", offer.state)
        val b = open(offer.wsToken)
        transmit(b, 0)
        send(b, "reject")
        send(b, "hangup")
        send(b, "dtmf")
        assertEquals(listOf("peer", "accept"), phone.controls.map { it.type })
        manager.relayAudioFromAndroid(id, byteArrayOf(10))
        assertEquals(1, a.audio.size)
        assertTrue(b.audio.isEmpty())
        send(b, "accept")
        assertEquals("transferred", a.reason())
        assertFalse(manager.attachWebPeer(id, Peer(), key))
        manager.detachWebPeer(id, a)
        send(a, "hangup")
        transmit(a, 43)
        transmit(b, 0)
        transmit(b, 2)
        manager.relayAudioFromAndroid(id, byteArrayOf(11))
        assertEquals(1, a.audio.size)
        assertEquals(1, b.audio.size)
        assertEquals(listOf(42, 43, 45), received())
        assertEquals(1, phone.controls.count { it.type == "accept" })
        assertTrue(phone.controls.none { it.type == "hangup" })
    }

    @Test
    fun handoffAndDisconnectInvalidatePendingDigitsAndAcks() = testCall {
        val a = open(redeem(invite("a")).wsToken)
        val linkB = invite("b")
        answer(a)
        val key = """{"type":"dtmf","digit":"5","dtmfId":1,"dtmfEpoch":9}"""
        manager.relayControlFromWeb(id, a, key)
        assertEquals(0L, phone.controls.last().dtmfEpoch)
        send(a, "offer_transfer")
        val ticket = redeem(linkB).wsToken
        val b = open(ticket)
        val ack = CallControlMessage(type = "dtmf_result", reason = "sent", dtmfId = 1, dtmfEpoch = 0)
        manager.relayControlFromAndroid(id, Json.encodeToString(ack))
        assertEquals(ack, a.controls.last())
        assertTrue(b.controls.none { it.type == "dtmf_result" })
        send(b, "accept")
        assertEquals("dtmf_reset", phone.controls.last().type)
        val reset = Json.parseToJsonElement("""{"type":"dtmf_reset","dtmfEpoch":1}""")
        assertEquals(reset, Json.parseToJsonElement(phone.lastControlText))
        manager.relayControlFromAndroid(id, Json.encodeToString(ack))
        assertTrue(b.controls.none { it.type == "dtmf_result" })
        manager.relayControlFromWeb(id, b, key)
        assertEquals(1L, phone.controls.last().dtmfEpoch)
        manager.detachWebPeer(id, b)
        assertEquals("dtmf_reset", phone.controls.last().type)
        assertEquals(2L, phone.controls.last().dtmfEpoch)
        val resumed = open(ticket)
        manager.relayControlFromAndroid(id, Json.encodeToString(ack.copy(dtmfEpoch = 1)))
        assertTrue(resumed.controls.none { it.type == "dtmf_result" })
        manager.relayControlFromWeb(id, resumed, """{"type":"dtmf","digit":"12","dtmfId":2}""")
        assertEquals("invalid", resumed.controls.last().reason)
    }

    @Test
    fun cancelledOrExpiredTransferKeepsOriginalOwner() = testCall {
        val a = open(redeem(invite("a")).wsToken)
        val linkB = invite("b")
        answer(a)
        for (cancel in listOf(true, false)) {
            send(a, "offer_transfer")
            val b = open(redeem(linkB).wsToken)
            if (cancel) send(a, "cancel_transfer") else {
                now += 30_000
                manager.purgeExpired()
            }
            assertEquals("transfer_cancelled", b.reason())
            send(b, "accept")
            assertEquals("ANSWERED_ELSEWHERE", redeem(linkB).state)
            assertFalse(a.closed.isCompleted)
        }
        transmit(a, 2)
        assertEquals(listOf(2), received())
    }
}

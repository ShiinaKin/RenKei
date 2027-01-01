package io.sakurasou.renkei.call.bridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioPacketTest {
    @Test
    fun `encodes and decodes Opus and PCM audio packets with big-endian sequence`() {
        val opusPayload = byteArrayOf(0x78, 0x01, 0x02, 0x03, 0x04)
        val encoded = CallAudioPacket.encode(WireAudioCodec.OPUS, sequence = 0x01020304, payload = opusPayload)
        assertEquals(CallAudioPacket.HEADER_BYTES + opusPayload.size, encoded.size)
        assertEquals(0x01.toByte(), encoded[0])

        val decoded = CallAudioPacket.decode(encoded)
        assertNotNull(decoded)
        assertEquals(WireAudioCodec.OPUS, decoded!!.codec)
        assertEquals(0x01020304, decoded.sequence)
        assertArrayEquals(opusPayload, decoded.payload)

        val pcmEncoded = CallAudioPacket.encode(WireAudioCodec.PCM16, sequence = 42, payload = byteArrayOf(10, 20))
        val pcmDecoded = CallAudioPacket.decode(pcmEncoded)
        assertEquals(WireAudioCodec.PCM16, pcmDecoded?.codec)
        assertEquals(42, pcmDecoded?.sequence)

        assertNull(CallAudioPacket.decode(byteArrayOf(0x01, 0x00, 0x00)))
        assertNull(CallAudioPacket.decode(byteArrayOf(0x7F, 0x00, 0x00, 0x00, 0x00, 0x01, 0x11)))
    }

    @Test
    fun `AudioSequenceFilter drops duplicates and stale out-of-order UDP datagrams`() {
        val filter = AudioSequenceFilter()
        assertTrue(filter.accept(10))
        assertFalse(filter.accept(10))
        assertFalse(filter.accept(9))
        assertTrue(filter.accept(12))
        assertFalse(filter.accept(11))
        assertTrue(filter.accept(13))
    }

    @Test
    fun `OpusHeadBuilder constructs valid 19-byte RFC 7845 OpusHead`() {
        val head = OpusHeadBuilder.buildOpusHead(channels = 1, preSkip = 0, inputSampleRate = 48_000)
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertEquals(1.toByte(), head[8])
        assertEquals(1.toByte(), head[9])
        val sampleRate = ByteBuffer.wrap(head, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(48_000, sampleRate)
    }

    @Test
    fun `upsamples 16k mono to 48k mono and expands mono to stereo cleanly`() {
        val pcm16k = byteArrayOf(0x00, 0x10, 0x00, 0x20)
        val mono48k = PcmAudioUtils.upsample16kMonoTo48kMono(pcm16k)
        assertEquals(pcm16k.size * 3, mono48k.size)

        val stereo48k = PcmAudioUtils.monoToStereoPcm16(mono48k)
        assertEquals(mono48k.size * 2, stereo48k.size)
        assertEquals(mono48k[0], stereo48k[0])
        assertEquals(mono48k[1], stereo48k[1])
        assertEquals(mono48k[0], stereo48k[2])
        assertEquals(mono48k[1], stereo48k[3])
    }
}

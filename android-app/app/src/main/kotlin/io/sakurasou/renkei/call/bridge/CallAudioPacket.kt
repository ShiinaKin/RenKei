package io.sakurasou.renkei.call.bridge

enum class WireAudioCodec(
    val tag: Byte,
    val wireName: String,
) {
    OPUS(tag = 0x01, wireName = "opus"),
    PCM16(tag = 0x02, wireName = "pcm"),
    ;

    companion object {
        fun fromTag(tag: Byte): WireAudioCodec? = entries.firstOrNull { it.tag == tag }

        fun fromWireName(name: String?): WireAudioCodec =
            if (name.equals(PCM16.wireName, ignoreCase = true)) PCM16 else OPUS
    }
}

data class DecodedAudioPacket(
    val codec: WireAudioCodec,
    val sequence: Int,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedAudioPacket) return false
        return codec == other.codec && sequence == other.sequence && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = codec.hashCode()
        result = 31 * result + sequence
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

/**
 * 6-byte wire framing shared by QUIC Datagrams and WebSocket binary frames:
 * `[0] codecTag (0x01=Opus, 0x02=PCM16), [1] flags (0), [2..5] uint32 big-endian seq, [6..] payload`.
 */
object CallAudioPacket {
    const val HEADER_BYTES = 6
    private const val SHIFT_24 = 24
    private const val SHIFT_16 = 16
    private const val SHIFT_8 = 8
    private const val BYTE_MASK = 0xFF
    private const val SEQ_OFFSET_2 = 2
    private const val SEQ_OFFSET_3 = 3
    private const val SEQ_OFFSET_4 = 4
    private const val SEQ_OFFSET_5 = 5

    fun encode(
        codec: WireAudioCodec,
        sequence: Int,
        payload: ByteArray,
    ): ByteArray {
        val out = ByteArray(HEADER_BYTES + payload.size)
        out[0] = codec.tag
        out[1] = 0
        out[SEQ_OFFSET_2] = ((sequence ushr SHIFT_24) and BYTE_MASK).toByte()
        out[SEQ_OFFSET_3] = ((sequence ushr SHIFT_16) and BYTE_MASK).toByte()
        out[SEQ_OFFSET_4] = ((sequence ushr SHIFT_8) and BYTE_MASK).toByte()
        out[SEQ_OFFSET_5] = (sequence and BYTE_MASK).toByte()
        payload.copyInto(out, destinationOffset = HEADER_BYTES)
        return out
    }

    fun decode(raw: ByteArray): DecodedAudioPacket? {
        val codec = if (raw.size > HEADER_BYTES) WireAudioCodec.fromTag(raw[0]) else null
        return codec?.let { resolvedCodec ->
            val seq =
                ((raw[SEQ_OFFSET_2].toInt() and BYTE_MASK) shl SHIFT_24) or
                    ((raw[SEQ_OFFSET_3].toInt() and BYTE_MASK) shl SHIFT_16) or
                    ((raw[SEQ_OFFSET_4].toInt() and BYTE_MASK) shl SHIFT_8) or
                    (raw[SEQ_OFFSET_5].toInt() and BYTE_MASK)
            DecodedAudioPacket(
                codec = resolvedCodec,
                sequence = seq,
                payload = raw.copyOfRange(HEADER_BYTES, raw.size),
            )
        }
    }
}

/**
 * Drops stale out-of-order or duplicate UDP datagrams while handling 32-bit sequence wraparound.
 */
class AudioSequenceFilter {
    private var hasReceived = false
    private var lastSeq = 0

    fun accept(sequence: Int): Boolean {
        val accepted =
            if (!hasReceived) {
                hasReceived = true
                lastSeq = sequence
                true
            } else {
                val delta = sequence - lastSeq
                if (delta <= 0 && delta > -RESET_WINDOW) {
                    false
                } else {
                    lastSeq = sequence
                    true
                }
            }
        return accepted
    }

    fun reset() {
        hasReceived = false
        lastSeq = 0
    }

    private companion object {
        const val RESET_WINDOW = 1_000
    }
}

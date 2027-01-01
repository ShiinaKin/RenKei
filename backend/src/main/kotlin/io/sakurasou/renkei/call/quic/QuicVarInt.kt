package io.sakurasou.renkei.call.quic

import io.netty.buffer.ByteBuf

/**
 * RFC 9000 Section 16 variable-length integer codec for QUIC / HTTP/3 / WebTransport framing.
 */
object QuicVarInt {
    private const val ONE_BYTE_MAX = 63L
    private const val TWO_BYTE_MAX = 16_383L
    private const val FOUR_BYTE_MAX = 1_073_741_823L
    private const val EIGHT_BYTE_MAX = 4_611_686_018_427_387_903L

    fun encodedLength(value: Long): Int {
        require(value in 0L..EIGHT_BYTE_MAX) { "QUIC varint out of range: $value" }
        return when {
            value <= ONE_BYTE_MAX -> 1
            value <= TWO_BYTE_MAX -> 2
            value <= FOUR_BYTE_MAX -> 4
            else -> 8
        }
    }

    fun writeVarInt(
        out: ByteBuf,
        value: Long,
    ) {
        when (encodedLength(value)) {
            1 -> out.writeByte(value.toInt())
            2 -> out.writeShort((value.toInt() and 0x3FFF) or 0x4000)
            4 -> out.writeInt((value.toInt() and 0x3FFFFFFF) or Int.MIN_VALUE)
            8 -> out.writeLong((value and 0x3FFF_FFFF_FFFF_FFFFL) or -4_611_686_018_427_387_904L)
        }
    }

    /**
     * Reads a QUIC varint from [buf], or returns -1 without advancing readerIndex if more bytes are needed.
     */
    fun readVarInt(buf: ByteBuf): Long {
        if (!buf.isReadable) return -1L
        val start = buf.readerIndex()
        val first = buf.getUnsignedByte(start).toInt()
        val length = 1 shl (first ushr 6)
        if (buf.readableBytes() < length) return -1L

        return when (length) {
            1 -> (buf.readUnsignedByte().toLong() and 0x3FL)
            2 -> (buf.readUnsignedShort().toLong() and 0x3FFFL)
            4 -> (buf.readUnsignedInt() and 0x3FFF_FFFFL)
            8 -> (buf.readLong() and 0x3FFF_FFFF_FFFF_FFFFL)
            else -> -1L
        }
    }
}

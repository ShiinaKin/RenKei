package io.sakurasou.renkei.call.bridge

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Builds standard RFC 7845 OpusHead and Android MediaCodec Opus CSD buffers (`csd-0`, `csd-1`, `csd-2`).
 */
object OpusHeadBuilder {
    const val OPUS_DECODE_SAMPLE_RATE = 48_000
    const val OPUS_ENCODE_SAMPLE_RATE = 16_000
    const val OPUS_BITRATE_BPS = 24_000
    const val OPUS_FRAME_DURATION_MICROS = 20_000L
    const val DEFAULT_SEEK_PREROLL_NANOS = 80_000_000L
    private const val OPUS_HEAD_BYTES = 19
    private const val LONG_BYTES = 8
    private const val OPUS_VERSION = 1

    fun buildOpusHead(
        channels: Int = 1,
        preSkip: Int = 0,
        inputSampleRate: Int = OPUS_DECODE_SAMPLE_RATE,
    ): ByteArray {
        val buf = ByteBuffer.allocate(OPUS_HEAD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(OPUS_VERSION.toByte())
        buf.put(channels.toByte())
        buf.putShort(preSkip.toShort())
        buf.putInt(inputSampleRate)
        buf.putShort(0)
        buf.put(0)
        return buf.array()
    }

    fun buildLongLittleEndian(value: Long): ByteArray =
        ByteBuffer.allocate(LONG_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
}

/**
 * Thin wrapper around Android's built-in `c2.android.opus.encoder` producing pure RFC 6716 Opus frames.
 */
class OpusFrameEncoder(
    sampleRate: Int = OpusHeadBuilder.OPUS_ENCODE_SAMPLE_RATE,
    bitrateBps: Int = OpusHeadBuilder.OPUS_BITRATE_BPS,
) {
    private val codec: MediaCodec =
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).initializeOrRelease {
            val format =
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
                }
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

    private val bufferInfo = MediaCodec.BufferInfo()
    private var nextPtsUs = 0L

    fun encode(pcm16kFrame: ByteArray): List<ByteArray> {
        val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex)
            if (inputBuffer != null) {
                inputBuffer.clear()
                val copyLen = minOf(pcm16kFrame.size, inputBuffer.remaining())
                inputBuffer.put(pcm16kFrame, 0, copyLen)
                codec.queueInputBuffer(inputIndex, 0, copyLen, nextPtsUs, 0)
                nextPtsUs += OpusHeadBuilder.OPUS_FRAME_DURATION_MICROS
            }
        }
        return drainOutputs()
    }

    private fun drainOutputs(): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0L)
            if (outputIndex < 0) break
            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            val outBuf = codec.getOutputBuffer(outputIndex)
            if (!isConfig && outBuf != null && bufferInfo.size > 0) {
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                val packet = ByteArray(bufferInfo.size)
                outBuf.get(packet)
                packets.add(packet)
            }
            codec.releaseOutputBuffer(outputIndex, false)
        }
        return packets
    }

    fun release() {
        runCatching {
            try {
                codec.stop()
            } finally {
                codec.release()
            }
        }.onFailure { Log.w(TAG, "Error releasing OpusFrameEncoder", it) }
    }

    private companion object {
        const val TAG = "OpusFrameEncoder"
        const val MAX_INPUT_BYTES = 4_096
        const val CODEC_TIMEOUT_US = 10_000L
    }
}

/**
 * Thin wrapper around Android's built-in `c2.android.opus.decoder` decoding RFC 6716 Opus frames
 * directly into 48 kHz mono Int16LE PCM.
 */
class OpusFrameDecoder {
    private val codec: MediaCodec =
        MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).initializeOrRelease {
            val format =
                MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_OPUS,
                    OpusHeadBuilder.OPUS_DECODE_SAMPLE_RATE,
                    1,
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(OpusHeadBuilder.buildOpusHead()))
                    setByteBuffer("csd-1", ByteBuffer.wrap(OpusHeadBuilder.buildLongLittleEndian(0L)))
                    val seekPreRollBytes =
                        OpusHeadBuilder.buildLongLittleEndian(OpusHeadBuilder.DEFAULT_SEEK_PREROLL_NANOS)
                    setByteBuffer("csd-2", ByteBuffer.wrap(seekPreRollBytes))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_OPUS_PACKET_BYTES)
                }
            configure(format, null, null, 0)
            start()
        }

    private val bufferInfo = MediaCodec.BufferInfo()
    private var nextPtsUs = 0L

    fun decode(rawOpusPacket: ByteArray): List<ByteArray> {
        val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex)
            if (inputBuffer != null) {
                inputBuffer.clear()
                val copyLen = minOf(rawOpusPacket.size, inputBuffer.remaining())
                inputBuffer.put(rawOpusPacket, 0, copyLen)
                codec.queueInputBuffer(inputIndex, 0, copyLen, nextPtsUs, 0)
                nextPtsUs += OpusHeadBuilder.OPUS_FRAME_DURATION_MICROS
            }
        }
        return drainOutputs()
    }

    private fun drainOutputs(): List<ByteArray> {
        val pcmChunks = mutableListOf<ByteArray>()
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0L)
            if (outputIndex < 0) break
            val outBuf = codec.getOutputBuffer(outputIndex)
            if (outBuf != null && bufferInfo.size > 0) {
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                val chunk = ByteArray(bufferInfo.size)
                outBuf.get(chunk)
                pcmChunks.add(chunk)
            }
            codec.releaseOutputBuffer(outputIndex, false)
        }
        return pcmChunks
    }

    fun release() {
        runCatching {
            try {
                codec.stop()
            } finally {
                codec.release()
            }
        }.onFailure { Log.w(TAG, "Error releasing OpusFrameDecoder", it) }
    }

    private companion object {
        const val TAG = "OpusFrameDecoder"
        const val MAX_OPUS_PACKET_BYTES = 1_500
        const val CODEC_TIMEOUT_US = 10_000L
    }
}

private inline fun MediaCodec.initializeOrRelease(initialize: MediaCodec.() -> Unit): MediaCodec =
    try {
        apply(initialize)
    } catch (error: Throwable) {
        runCatching { release() }.onFailure { error.addSuppressed(it) }
        throw error
    }

package io.sakurasou.renkei.call.bridge

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

object PcmAudioUtils {
    const val WIRE_SAMPLE_RATE = 16_000
    const val TELEPHONY_TX_SAMPLE_RATE = 48_000
    const val FRAME_DURATION_MILLIS = 20
    private const val BYTES_PER_SAMPLE = 2
    const val FRAME_SAMPLES_16K = WIRE_SAMPLE_RATE * FRAME_DURATION_MILLIS / 1_000
    const val FRAME_BYTES_16K = FRAME_SAMPLES_16K * BYTES_PER_SAMPLE

    private const val UPSAMPLE_FACTOR = 3
    private const val STEREO_CHANNELS = 2
    private const val DTMF_DEFAULT_DURATION_MILLIS = 140
    private const val DTMF_AMPLITUDE = 10_000.0
    private const val BYTE_MASK = 0xFF
    private const val BYTE_SHIFT = 8
    private const val RIGHT_LOW_OFFSET = 2
    private const val RIGHT_HIGH_OFFSET = 3

    private val dtmfFrequencies: Map<Char, Pair<Double, Double>> =
        mapOf(
            '1' to (697.0 to 1209.0),
            '2' to (697.0 to 1336.0),
            '3' to (697.0 to 1477.0),
            '4' to (770.0 to 1209.0),
            '5' to (770.0 to 1336.0),
            '6' to (770.0 to 1477.0),
            '7' to (852.0 to 1209.0),
            '8' to (852.0 to 1336.0),
            '9' to (852.0 to 1477.0),
            '*' to (941.0 to 1209.0),
            '0' to (941.0 to 1336.0),
            '#' to (941.0 to 1477.0),
        )

    /**
     * Converts 16 kHz mono Int16LE PCM to 48 kHz stereo Int16LE PCM using 3x linear interpolation
     * to match Android HAL incall_music_uplink profiles natively.
     */
    fun upsample16kMonoTo48kStereo(pcm16kMono: ByteArray): ByteArray {
        val sampleCount = pcm16kMono.size / BYTES_PER_SAMPLE
        if (sampleCount == 0) return ByteArray(0)

        val output = ByteArray(sampleCount * UPSAMPLE_FACTOR * STEREO_CHANNELS * BYTES_PER_SAMPLE)
        var outIndex = 0
        for (i in 0 until sampleCount) {
            val s0 = readSampleLE(pcm16kMono, i)
            val s1 = if (i + 1 < sampleCount) readSampleLE(pcm16kMono, i + 1) else s0
            for (step in 0 until UPSAMPLE_FACTOR) {
                val interpolated = (s0 * (UPSAMPLE_FACTOR - step) + s1 * step) / UPSAMPLE_FACTOR
                val clamped = interpolated.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                outIndex = writeStereoSampleLE(output, outIndex, clamped)
            }
        }
        return output
    }

    fun upsample16kMonoTo48kMono(pcm16kMono: ByteArray): ByteArray {
        val sampleCount = pcm16kMono.size / BYTES_PER_SAMPLE
        if (sampleCount == 0) return ByteArray(0)

        val output = ByteArray(sampleCount * UPSAMPLE_FACTOR * BYTES_PER_SAMPLE)
        var outIndex = 0
        for (i in 0 until sampleCount) {
            val s0 = readSampleLE(pcm16kMono, i)
            val s1 = if (i + 1 < sampleCount) readSampleLE(pcm16kMono, i + 1) else s0
            for (step in 0 until UPSAMPLE_FACTOR) {
                val interpolated = (s0 * (UPSAMPLE_FACTOR - step) + s1 * step) / UPSAMPLE_FACTOR
                val clamped = interpolated.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                output[outIndex++] = (clamped and BYTE_MASK).toByte()
                output[outIndex++] = ((clamped shr BYTE_SHIFT) and BYTE_MASK).toByte()
            }
        }
        return output
    }

    fun monoToStereoPcm16(pcmMono: ByteArray): ByteArray {
        val sampleCount = pcmMono.size / BYTES_PER_SAMPLE
        if (sampleCount == 0) return ByteArray(0)

        val output = ByteArray(sampleCount * STEREO_CHANNELS * BYTES_PER_SAMPLE)
        var outIndex = 0
        for (i in 0 until sampleCount) {
            val low = pcmMono[i * BYTES_PER_SAMPLE]
            val high = pcmMono[i * BYTES_PER_SAMPLE + 1]
            output[outIndex] = low
            output[outIndex + 1] = high
            output[outIndex + RIGHT_LOW_OFFSET] = low
            output[outIndex + RIGHT_HIGH_OFFSET] = high
            outIndex += STEREO_CHANNELS * BYTES_PER_SAMPLE
        }
        return output
    }

    fun generateDtmfPcm16k(
        digit: Char,
        durationMillis: Int = DTMF_DEFAULT_DURATION_MILLIS,
    ): ByteArray {
        val freqs = dtmfFrequencies[digit] ?: return ByteArray(0)
        val totalSamples = WIRE_SAMPLE_RATE * durationMillis / 1_000
        val output = ByteArray(totalSamples * BYTES_PER_SAMPLE)
        val twoPiOverRate = 2.0 * PI / WIRE_SAMPLE_RATE
        for (i in 0 until totalSamples) {
            val sampleValue =
                (sin(twoPiOverRate * freqs.first * i) + sin(twoPiOverRate * freqs.second * i)) *
                    DTMF_AMPLITUDE
            val sample = sampleValue.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            output[i * BYTES_PER_SAMPLE] = (sample.toInt() and BYTE_MASK).toByte()
            output[i * BYTES_PER_SAMPLE + 1] = ((sample.toInt() shr BYTE_SHIFT) and BYTE_MASK).toByte()
        }
        return output
    }

    fun generateSilencePcm16k(durationMillis: Int): ByteArray {
        if (durationMillis <= 0) return ByteArray(0)
        val totalSamples = WIRE_SAMPLE_RATE * durationMillis / 1_000
        return ByteArray(totalSamples * BYTES_PER_SAMPLE)
    }

    fun splitPcmFrames(
        pcm: ByteArray,
        frameBytes: Int = FRAME_BYTES_16K,
    ): List<ByteArray> {
        if (pcm.isEmpty() || frameBytes <= 0) return emptyList()
        val frames = ArrayList<ByteArray>((pcm.size + frameBytes - 1) / frameBytes)
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + frameBytes, pcm.size)
            frames.add(pcm.copyOfRange(offset, end))
            offset = end
        }
        return frames
    }

    private fun readSampleLE(
        data: ByteArray,
        sampleIndex: Int,
    ): Int {
        val byteIndex = sampleIndex * BYTES_PER_SAMPLE
        val low = data[byteIndex].toInt() and BYTE_MASK
        val high = data[byteIndex + 1].toInt()
        return (high shl BYTE_SHIFT) or low
    }

    private fun writeStereoSampleLE(
        output: ByteArray,
        startIndex: Int,
        sample: Short,
    ): Int {
        val low = (sample.toInt() and BYTE_MASK).toByte()
        val high = ((sample.toInt() shr BYTE_SHIFT) and BYTE_MASK).toByte()
        output[startIndex] = low
        output[startIndex + 1] = high
        output[startIndex + RIGHT_LOW_OFFSET] = low
        output[startIndex + RIGHT_HIGH_OFFSET] = high
        return startIndex + STEREO_CHANNELS * BYTES_PER_SAMPLE
    }
}

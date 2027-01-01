package io.sakurasou.renkei.call.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmAudioUtilsTest {
    @Test
    fun upsample16kMonoTo48kStereoProducesExpectedLengthAndStereoChannels() {
        val mono16k =
            byteArrayOf(
                0x00, 0x00,
                0x60, 0x09,
                0x20, 0x03,
            )

        val stereo48k = PcmAudioUtils.upsample16kMonoTo48kStereo(mono16k)

        // 3 mono samples * 3x upsample * 2 stereo channels * 2 bytes per sample = 36 bytes
        assertEquals(36, stereo48k.size)
        for (frame in 0 until 9) {
            val offset = frame * 4
            assertEquals(stereo48k[offset], stereo48k[offset + 2])
            assertEquals(stereo48k[offset + 1], stereo48k[offset + 3])
        }
    }

    @Test
    fun generateDtmfPcm16kProducesNonZeroAudioForSupportedDigits() {
        val digits = listOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '#')
        digits.forEach { digit ->
            val pcm = PcmAudioUtils.generateDtmfPcm16k(digit, durationMillis = 100)
            assertEquals(16_000 * 100 / 1_000 * 2, pcm.size)
            assertTrue("DTMF for $digit should contain non-zero samples", pcm.any { it.toInt() != 0 })
        }
        assertEquals(0, PcmAudioUtils.generateDtmfPcm16k('X').size)
        val silence = PcmAudioUtils.generateSilencePcm16k(60)
        assertEquals(16_000 * 60 / 1_000 * 2, silence.size)
        assertTrue(silence.all { it == 0.toByte() })
    }

    @Test
    fun splitPcmFramesChunksEvenly() {
        val input = ByteArray(1_500) { it.toByte() }
        val frames = PcmAudioUtils.splitPcmFrames(input, frameBytes = 640)

        assertEquals(3, frames.size)
        assertEquals(640, frames[0].size)
        assertEquals(640, frames[1].size)
        assertEquals(220, frames[2].size)
    }

    @Test
    fun resolveEffectiveModeFallsBackToSpeakerphoneWithoutPrivileges() {
        val unprivileged =
            CallAudioCapabilities(
                hasRecordAudio = true,
                hasCaptureAudioOutput = false,
                hasTelephonyTxDevice = true,
            )
        assertEquals(CallAudioMode.SPEAKERPHONE, unprivileged.resolveEffectiveMode(CallAudioMode.AUTO))
        assertEquals(CallAudioMode.TELEPHONY_DIRECT, unprivileged.resolveEffectiveMode(CallAudioMode.TELEPHONY_DIRECT))

        val privileged = unprivileged.copy(hasCaptureAudioOutput = true)
        assertEquals(CallAudioMode.TELEPHONY_DIRECT, privileged.resolveEffectiveMode(CallAudioMode.AUTO))
        assertEquals(CallAudioMode.SPEAKERPHONE, privileged.resolveEffectiveMode(CallAudioMode.SPEAKERPHONE))
    }
}

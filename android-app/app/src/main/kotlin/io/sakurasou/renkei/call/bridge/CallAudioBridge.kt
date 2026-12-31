package io.sakurasou.renkei.call.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.concurrent.thread

data class StartedAudioBridge(
    val effectiveMode: CallAudioMode,
    val rxSourceName: String,
)

class CallAudioBridge
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val capabilityInspector: CallAudioCapabilityInspector,
) {
    private val audioManager: AudioManager
        get() = context.getSystemService(AudioManager::class.java)

    private val running = AtomicBoolean(false)
    private val txQueue = ArrayBlockingQueue<ByteArray>(TX_QUEUE_CAPACITY)

    @Volatile
    private var activeMode: CallAudioMode = CallAudioMode.SPEAKERPHONE

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var changedSpeakerRouting: Boolean = false

    fun start(
        preferredMode: CallAudioMode,
        isCellularCall: Boolean,
        onRxPcm: (ByteArray) -> Unit,
    ): StartedAudioBridge {
        stop()
        val capabilities = capabilityInspector.inspect()
        val desiredMode =
            if (isCellularCall) {
                capabilities.resolveEffectiveMode(preferredMode)
            } else {
                CallAudioMode.SPEAKERPHONE
            }

        val txSetup =
            if (desiredMode == CallAudioMode.TELEPHONY_DIRECT && isCellularCall) {
                tryCreateTelephonyDirectTrack() ?: createSpeakerphoneTrack(isCellularCall = true)
            } else {
                createSpeakerphoneTrack(isCellularCall)
            }
        val rxSetup = createAudioRecord(capabilities, isCellularCall)
        audioTrack = txSetup.track
        audioRecord = rxSetup.record
        activeMode = txSetup.actualMode
        running.set(true)
        txQueue.clear()

        txSetup.track.play()
        rxSetup.record.startRecording()
        rxThread = startRxLoop(rxSetup.record, onRxPcm)
        txThread = startTxLoop(txSetup.track, txSetup.actualMode)

        return StartedAudioBridge(
            effectiveMode = txSetup.actualMode,
            rxSourceName = rxSetup.sourceName,
        )
    }

    fun enqueueTxPcm(pcm16kMono: ByteArray) {
        if (!running.get() || pcm16kMono.isEmpty()) return
        if (!txQueue.offer(pcm16kMono)) {
            txQueue.poll()
            txQueue.offer(pcm16kMono)
        }
    }

    fun injectDtmf(digit: Char) {
        val pcm = PcmAudioUtils.generateDtmfPcm16k(digit)
        PcmAudioUtils.splitPcmFrames(pcm).forEach(::enqueueTxPcm)
    }

    fun stop() {
        running.set(false)
        txQueue.clear()
        rxThread?.interrupt()
        txThread?.interrupt()
        rxThread = null
        txThread = null

        releaseAudioObjects()
        if (changedSpeakerRouting) {
            runCatching { audioManager.clearCommunicationDevice() }
                .onFailure { Log.w(TAG, "Unable to clear communication device", it) }
            changedSpeakerRouting = false
        }
    }

    private fun releaseAudioObjects() {
        echoCanceler?.release()
        echoCanceler = null
        noiseSuppressor?.release()
        noiseSuppressor = null

        audioRecord?.let { record ->
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
                record.release()
            }.onFailure { Log.w(TAG, "Error releasing AudioRecord", it) }
        }
        audioRecord = null

        audioTrack?.let { track ->
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
                track.release()
            }.onFailure { Log.w(TAG, "Error releasing AudioTrack", it) }
        }
        audioTrack = null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(
        capabilities: CallAudioCapabilities,
        isCellularCall: Boolean,
    ): RxTrackSetup {
        val candidates =
            if (isCellularCall && capabilities.hasCaptureAudioOutput) {
                listOf(
                    MediaRecorder.AudioSource.VOICE_DOWNLINK to "VOICE_DOWNLINK",
                    MediaRecorder.AudioSource.VOICE_CALL to "VOICE_CALL",
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
                )
            } else {
                listOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
                    MediaRecorder.AudioSource.MIC to "MIC",
                )
            }

        val minBuffer =
            AudioRecord.getMinBufferSize(
                PcmAudioUtils.WIRE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val bufferSize = maxOf(minBuffer, PcmAudioUtils.FRAME_BYTES_16K * RECORD_BUFFER_MULTIPLIER)

        val initialized =
            candidates.firstNotNullOfOrNull { (source, name) ->
                val candidate =
                    runCatching {
                        AudioRecord.Builder()
                            .setAudioSource(source)
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setSampleRate(PcmAudioUtils.WIRE_SAMPLE_RATE)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                    .build(),
                            ).setBufferSizeInBytes(bufferSize)
                            .build()
                    }.getOrNull()
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                    if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                        attachAcousticEffects(candidate.audioSessionId)
                    }
                    RxTrackSetup(candidate, name)
                } else {
                    candidate?.release()
                    null
                }
            }
        return checkNotNull(initialized) { "无法初始化 AudioRecord，请检查麦克风或通话音频权限" }
    }

    private fun attachAcousticEffects(audioSessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler =
                runCatching {
                    AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
                }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor =
                runCatching {
                    NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
                }.getOrNull()
        }
    }

    private fun tryCreateTelephonyDirectTrack(): TxTrackSetup? {
        val telephonyDevice = capabilityInspector.findTelephonyOutputDevice() ?: return null
        val minBuffer =
            AudioTrack.getMinBufferSize(
                PcmAudioUtils.TELEPHONY_TX_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val bufferSize = maxOf(minBuffer, TELEPHONY_MIN_BUFFER_BYTES)
        val track =
            runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    ).setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(PcmAudioUtils.TELEPHONY_TX_SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    ).setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferSize)
                    .build()
            }.getOrNull()

        val routed =
            track != null &&
                track.state == AudioTrack.STATE_INITIALIZED &&
                track.setPreferredDevice(telephonyDevice)
        return if (routed) {
            TxTrackSetup(track = track, actualMode = CallAudioMode.TELEPHONY_DIRECT)
        } else {
            track?.release()
            null
        }
    }

    private fun createSpeakerphoneTrack(isCellularCall: Boolean): TxTrackSetup {
        if (isCellularCall) {
            capabilityInspector.findSpeakerOutputDevice()?.let { speaker ->
                val applied =
                    runCatching { audioManager.setCommunicationDevice(speaker) }
                        .onFailure { Log.w(TAG, "Unable to enable speakerphone routing", it) }
                        .getOrDefault(false)
                changedSpeakerRouting = applied
            }
        }
        val minBuffer =
            AudioTrack.getMinBufferSize(
                PcmAudioUtils.WIRE_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val bufferSize = maxOf(minBuffer, PcmAudioUtils.FRAME_BYTES_16K * PLAYBACK_BUFFER_MULTIPLIER)
        val track =
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                ).setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(PcmAudioUtils.WIRE_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                ).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferSize)
                .build()
        check(track.state == AudioTrack.STATE_INITIALIZED) { "无法初始化 AudioTrack 播放通道" }
        return TxTrackSetup(track = track, actualMode = CallAudioMode.SPEAKERPHONE)
    }

    private fun startRxLoop(
        record: AudioRecord,
        onRxPcm: (ByteArray) -> Unit,
    ): Thread =
        thread(start = true, name = "RenKei-CallRx") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(PcmAudioUtils.FRAME_BYTES_16K)
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val bytesRead = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (bytesRead > 0) {
                    onRxPcm(if (bytesRead == buffer.size) buffer.copyOf() else buffer.copyOf(bytesRead))
                } else if (bytesRead < 0) {
                    Log.w(TAG, "AudioRecord read error: $bytesRead")
                    break
                }
            }
        }

    private fun startTxLoop(
        track: AudioTrack,
        mode: CallAudioMode,
    ): Thread =
        thread(start = true, name = "RenKei-CallTx") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var active = true
            while (active && running.get() && !Thread.currentThread().isInterrupted) {
                val frame =
                    try {
                        txQueue.poll(TX_POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        active = false
                        null
                    }
                if (frame != null) {
                    val outputBytes =
                        if (mode == CallAudioMode.TELEPHONY_DIRECT) {
                            PcmAudioUtils.upsample16kMonoTo48kStereo(frame)
                        } else {
                            frame
                        }
                    track.write(outputBytes, 0, outputBytes.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        }

    private companion object {
        const val TAG = "CallAudioBridge"
        const val TX_QUEUE_CAPACITY = 10
        const val TX_POLL_TIMEOUT_MILLIS = 100L
        const val RECORD_BUFFER_MULTIPLIER = 4
        const val PLAYBACK_BUFFER_MULTIPLIER = 4
        const val TELEPHONY_MIN_BUFFER_BYTES = 15_360
    }
}

private data class RxTrackSetup(
    val record: AudioRecord,
    val sourceName: String,
)

private data class TxTrackSetup(
    val track: AudioTrack,
    val actualMode: CallAudioMode,
)

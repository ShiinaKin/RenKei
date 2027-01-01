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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.concurrent.thread

data class StartedAudioBridge(
    val effectiveMode: CallAudioMode,
    val rxSourceName: String,
    val activeCodec: WireAudioCodec,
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
    private val txQueue = ArrayBlockingQueue<TxAudioItem>(TX_QUEUE_CAPACITY)
    private val rxSequence = AtomicInteger(0)
    private val txSequenceFilter = AudioSequenceFilter()
    private val dtmfSuppressUntilNano = AtomicLong(0L)

    @Volatile
    private var activeMode: CallAudioMode = CallAudioMode.SPEAKERPHONE

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var opusEncoder: OpusFrameEncoder? = null
    private var opusDecoder: OpusFrameDecoder? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var rxThread: Thread? = null
    private var txThread: Thread? = null
    private var changedSpeakerRouting: Boolean = false

    fun start(
        preferredMode: CallAudioMode,
        isCellularCall: Boolean,
        preferredCodec: WireAudioCodec = WireAudioCodec.OPUS,
        onRxPacket: (ByteArray) -> Unit,
    ): StartedAudioBridge {
        stop()
        return runCatching {
            initialize(preferredMode, isCellularCall, preferredCodec, onRxPacket)
        }.onFailure {
            stop()
        }.getOrThrow()
    }

    private fun initialize(
        preferredMode: CallAudioMode,
        isCellularCall: Boolean,
        preferredCodec: WireAudioCodec,
        onRxPacket: (ByteArray) -> Unit,
    ): StartedAudioBridge {
        val capabilities = capabilityInspector.inspect()
        val desiredMode =
            if (isCellularCall) {
                capabilities.resolveEffectiveMode(preferredMode)
            } else {
                CallAudioMode.SPEAKERPHONE
            }

        val deviceFactory = CallAudioDeviceFactory(capabilityInspector, audioManager)
        val txSetup =
            if (desiredMode == CallAudioMode.TELEPHONY_DIRECT && isCellularCall) {
                deviceFactory.tryCreateTelephonyDirectTrack()
                    ?: deviceFactory.createSpeakerphoneTrack(isCellularCall = true)
            } else {
                deviceFactory.createSpeakerphoneTrack(isCellularCall)
            }
        audioTrack = txSetup.track
        changedSpeakerRouting = txSetup.changedSpeakerRouting
        val rxSetup = deviceFactory.createAudioRecord(capabilities, isCellularCall)
        audioRecord = rxSetup.record
        echoCanceler = rxSetup.echoCanceler
        noiseSuppressor = rxSetup.noiseSuppressor
        val actualCodec = initializeOpusCodecs(preferredCodec)
        activeMode = txSetup.actualMode
        rxSequence.set(0)
        txSequenceFilter.reset()
        dtmfSuppressUntilNano.set(0L)
        running.set(true)
        txQueue.clear()

        txSetup.track.play()
        rxSetup.record.startRecording()
        check(rxSetup.record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "音频采集未启动" }
        rxThread = startRxLoop(rxSetup.record, actualCodec, onRxPacket)
        txThread = startTxLoop(txSetup.track, txSetup.actualMode)

        return StartedAudioBridge(
            effectiveMode = txSetup.actualMode,
            rxSourceName = rxSetup.sourceName,
            activeCodec = actualCodec,
        )
    }

    fun enqueueTxPacket(rawPacket: ByteArray) {
        if (!running.get() || rawPacket.isEmpty()) return
        if (System.nanoTime() < dtmfSuppressUntilNano.get()) return
        val decoded = CallAudioPacket.decode(rawPacket)
        if (decoded != null && txSequenceFilter.accept(decoded.sequence)) {
            enqueueTxItem(TxAudioItem.Encoded(decoded))
        }
    }

    fun injectDtmf(digit: Char): Boolean {
        val tonePcm = PcmAudioUtils.generateDtmfPcm16k(digit)
        if (!running.get() || tonePcm.isEmpty()) return false
        val silenceTail = PcmAudioUtils.generateSilencePcm16k(DTMF_SILENCE_TAIL_MILLIS)
        dtmfSuppressUntilNano.set(
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DTMF_MIC_SUPPRESS_MILLIS),
        )
        txQueue.clear()
        PcmAudioUtils.splitPcmFrames(tonePcm + silenceTail).forEach { frame ->
            enqueueTxItem(TxAudioItem.RawPcm16k(frame))
        }
        return true
    }

    fun clearDtmf() {
        dtmfSuppressUntilNano.set(0L)
        txQueue.removeIf { it is TxAudioItem.RawPcm16k }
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

    private fun enqueueTxItem(item: TxAudioItem) {
        if (!txQueue.offer(item)) {
            txQueue.poll()
            txQueue.offer(item)
        }
    }

    private fun initializeOpusCodecs(preferredCodec: WireAudioCodec): WireAudioCodec {
        if (preferredCodec != WireAudioCodec.OPUS) return WireAudioCodec.PCM16
        return runCatching {
            opusEncoder = OpusFrameEncoder()
            opusDecoder = OpusFrameDecoder()
            WireAudioCodec.OPUS
        }.onFailure { error ->
            Log.w(TAG, "MediaCodec Opus init failed, falling back to PCM16", error)
            opusEncoder?.release()
            opusDecoder?.release()
            opusEncoder = null
            opusDecoder = null
        }.getOrDefault(WireAudioCodec.PCM16)
    }

    private fun releaseAudioObjects() {
        opusEncoder?.release()
        opusEncoder = null
        opusDecoder?.release()
        opusDecoder = null
        runCatching { echoCanceler?.release() }.onFailure { Log.w(TAG, "Error releasing audio effect", it) }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }.onFailure { Log.w(TAG, "Error releasing audio effect", it) }
        noiseSuppressor = null

        audioRecord?.let { record ->
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            }.onFailure { Log.w(TAG, "Audio stop failed", it) }
            runCatching { record.release() }.onFailure { Log.w(TAG, "Error releasing AudioRecord", it) }
        }
        audioRecord = null

        audioTrack?.let { track ->
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            }.onFailure { Log.w(TAG, "Audio stop failed", it) }
            runCatching { track.release() }.onFailure { Log.w(TAG, "Error releasing AudioTrack", it) }
        }
        audioTrack = null
    }

    private fun startRxLoop(
        record: AudioRecord,
        codec: WireAudioCodec,
        onRxPacket: (ByteArray) -> Unit,
    ): Thread =
        thread(start = true, name = "RenKei-CallRx") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(PcmAudioUtils.FRAME_BYTES_16K)
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val bytesRead = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (bytesRead > 0) {
                    val frame = if (bytesRead == buffer.size) buffer.copyOf() else buffer.copyOf(bytesRead)
                    emitRxPackets(frame, codec, opusEncoder, rxSequence, onRxPacket)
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
                val item =
                    try {
                        txQueue.poll(TX_POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        active = false
                        null
                    }
                if (item != null) {
                    writeTxItem(track, mode, item, opusDecoder)
                }
            }
        }

    private companion object {
        const val TAG = "CallAudioBridge"
        const val TX_QUEUE_CAPACITY = 16
        const val TX_POLL_TIMEOUT_MILLIS = 100L
        const val DTMF_SILENCE_TAIL_MILLIS = 60
        const val DTMF_MIC_SUPPRESS_MILLIS = 220L
    }
}

private class CallAudioDeviceFactory(
    private val capabilityInspector: CallAudioCapabilityInspector,
    private val audioManager: AudioManager,
) {
    @SuppressLint("MissingPermission")
    fun createAudioRecord(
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
                    val effects =
                        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                            attachAcousticEffects(candidate.audioSessionId)
                        } else {
                            null to null
                        }
                    RxTrackSetup(
                        record = candidate,
                        sourceName = name,
                        echoCanceler = effects.first,
                        noiseSuppressor = effects.second,
                    )
                } else {
                    candidate?.release()
                    null
                }
            }
        return checkNotNull(initialized) { "无法初始化 AudioRecord，请检查麦克风或通话音频权限" }
    }

    private fun attachAcousticEffects(audioSessionId: Int): Pair<AcousticEchoCanceler?, NoiseSuppressor?> {
        val echo =
            if (AcousticEchoCanceler.isAvailable()) {
                runCatching {
                    AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            } else {
                null
            }
        val noise =
            if (NoiseSuppressor.isAvailable()) {
                runCatching {
                    NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            } else {
                null
            }
        return echo to noise
    }

    fun tryCreateTelephonyDirectTrack(): TxTrackSetup? {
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
                runCatching { track.setPreferredDevice(telephonyDevice) }.getOrDefault(false)
        return if (routed) {
            TxTrackSetup(track = track, actualMode = CallAudioMode.TELEPHONY_DIRECT)
        } else {
            track?.release()
            null
        }
    }

    fun createSpeakerphoneTrack(isCellularCall: Boolean): TxTrackSetup {
        val minBuffer =
            AudioTrack.getMinBufferSize(
                PcmAudioUtils.TELEPHONY_TX_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
        val bufferSize = maxOf(minBuffer, PLAYBACK_48K_MIN_BUFFER_BYTES)
        val track =
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                ).setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(PcmAudioUtils.TELEPHONY_TX_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                ).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferSize)
                .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            error("无法初始化 AudioTrack 播放通道")
        }
        var changedSpeakerRouting = false
        if (isCellularCall) {
            runCatching { capabilityInspector.findSpeakerOutputDevice() }.getOrNull()?.let { speaker ->
                changedSpeakerRouting =
                    runCatching { audioManager.setCommunicationDevice(speaker) }
                        .onFailure { Log.w(BRIDGE_HELPER_TAG, "Unable to enable speakerphone routing", it) }
                        .getOrDefault(false)
            }
        }
        return TxTrackSetup(
            track = track,
            actualMode = CallAudioMode.SPEAKERPHONE,
            changedSpeakerRouting = changedSpeakerRouting,
        )
    }

    private companion object {
        const val RECORD_BUFFER_MULTIPLIER = 4
        const val PLAYBACK_48K_MIN_BUFFER_BYTES = 7_680
        const val TELEPHONY_MIN_BUFFER_BYTES = 15_360
    }
}

private fun emitRxPackets(
    pcm16kFrame: ByteArray,
    codec: WireAudioCodec,
    opusEncoder: OpusFrameEncoder?,
    rxSequence: AtomicInteger,
    onRxPacket: (ByteArray) -> Unit,
) {
    if (codec == WireAudioCodec.OPUS && opusEncoder != null) {
        val opusFrames =
            runCatching { opusEncoder.encode(pcm16kFrame) }
                .onFailure { Log.w(BRIDGE_HELPER_TAG, "Opus encode frame failed", it) }
                .getOrDefault(emptyList())
        opusFrames.forEach { opusPayload ->
            onRxPacket(CallAudioPacket.encode(WireAudioCodec.OPUS, rxSequence.getAndIncrement(), opusPayload))
        }
    } else {
        onRxPacket(CallAudioPacket.encode(WireAudioCodec.PCM16, rxSequence.getAndIncrement(), pcm16kFrame))
    }
}

private fun writeTxItem(
    track: AudioTrack,
    mode: CallAudioMode,
    item: TxAudioItem,
    opusDecoder: OpusFrameDecoder?,
) {
    val pcm48kMonoChunks: List<ByteArray> =
        when (item) {
            is TxAudioItem.RawPcm16k -> listOf(PcmAudioUtils.upsample16kMonoTo48kMono(item.pcm16k))
            is TxAudioItem.Encoded -> decodeIncomingPacket(item.packet, opusDecoder)
        }
    pcm48kMonoChunks.forEach { mono48k ->
        val outputBytes =
            if (mode == CallAudioMode.TELEPHONY_DIRECT) {
                PcmAudioUtils.monoToStereoPcm16(mono48k)
            } else {
                mono48k
            }
        track.write(outputBytes, 0, outputBytes.size, AudioTrack.WRITE_BLOCKING)
    }
}

private fun decodeIncomingPacket(
    packet: DecodedAudioPacket,
    opusDecoder: OpusFrameDecoder?,
): List<ByteArray> =
    when (packet.codec) {
        WireAudioCodec.OPUS -> {
            if (opusDecoder == null) {
                emptyList()
            } else {
                runCatching { opusDecoder.decode(packet.payload) }
                    .onFailure { Log.w(BRIDGE_HELPER_TAG, "Opus decode packet failed", it) }
                    .getOrDefault(emptyList())
            }
        }

        WireAudioCodec.PCM16 -> listOf(PcmAudioUtils.upsample16kMonoTo48kMono(packet.payload))
    }

private const val BRIDGE_HELPER_TAG = "CallAudioBridge"

private sealed interface TxAudioItem {
    data class Encoded(
        val packet: DecodedAudioPacket,
    ) : TxAudioItem

    data class RawPcm16k(
        val pcm16k: ByteArray,
    ) : TxAudioItem
}

private data class RxTrackSetup(
    val record: AudioRecord,
    val sourceName: String,
    val echoCanceler: AcousticEchoCanceler?,
    val noiseSuppressor: NoiseSuppressor?,
)

private data class TxTrackSetup(
    val track: AudioTrack,
    val actualMode: CallAudioMode,
    val changedSpeakerRouting: Boolean = false,
)

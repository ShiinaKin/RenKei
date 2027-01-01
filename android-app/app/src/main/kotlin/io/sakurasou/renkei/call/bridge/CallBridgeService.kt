package io.sakurasou.renkei.call.bridge

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.telephony.TelephonyManager
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import io.sakurasou.renkei.common.ContactNameResolver
import io.sakurasou.renkei.common.formatContactDisplay
import io.sakurasou.renkei.consumer.EventDatabaseListener
import io.sakurasou.renkei.module.dao.IncomingCallEventDAO
import io.sakurasou.renkei.module.entity.BaseEvent
import io.sakurasou.renkei.data.SettingsRepository
import io.sakurasou.renkei.module.IoDispatcher
import io.sakurasou.renkei.settings.AppSettings
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@AndroidEntryPoint
class CallBridgeService : Service() {
    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var signalingClient: CallSignalingClient

    @Inject
    lateinit var callControlExecutor: CallControlExecutor

    @Inject
    lateinit var audioBridge: CallAudioBridge

    @Inject
    lateinit var capabilityInspector: CallAudioCapabilityInspector

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject
    lateinit var callEvents: IncomingCallEventDAO

    @Inject
    lateinit var eventListener: EventDatabaseListener

    @Inject
    lateinit var contactNameResolver: ContactNameResolver

    // Exactly one session per Service lifetime. Never reuse listeners after shutdown.
    private val gate = CallAudioGate()
    private lateinit var bridgeCall: BridgeCall
    private lateinit var serviceScope: CoroutineScope
    private lateinit var callStateMonitor: CallStateMonitor
    private val audioStarted = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private lateinit var dtmfQueue: DtmfQueue

    @Volatile
    private var transport: CallTransport? = null

    @Volatile
    private var currentSessionId: String? = null

    @Volatile
    private var currentSettings: AppSettings? = null

    @Volatile
    private var preferredCodec: WireAudioCodec = WireAudioCodec.OPUS

    @Volatile
    private var isTestSession: Boolean = false

    @Volatile
    private var sawCellularActivity: Boolean = false

    @Volatile
    private var phoneStateMonitorActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        callStateMonitor = CallStateMonitor(this)
        dtmfQueue = DtmfQueue(
            scope = serviceScope,
            play = { digit ->
                if (stopping.get() || !audioStarted.get() || !gate.canStart(isTestSession)) {
                    false
                } else {
                    val result = if (isTestSession) {
                        ToneResult.USE_AUDIO
                    } else {
                        callControlExecutor.sendDtmf(bridgeCall, digit)
                    }
                    finishDtmf(result, { audioBridge.injectDtmf(digit) }, audioBridge::clearDtmf)
                }
            },
            reply = { transport.sendControlSafely(it) },
            clearAudio = audioBridge::clearDtmf,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP ->
                if (gate.started) {
                    serviceScope.launch { shutdownSession(endCellularCall = !isTestSession, reason = "local_stopped") }
                } else {
                    stopSelf()
                }
            ACTION_START_INCOMING, ACTION_START_TEST -> {
                val caller = intent.getStringExtra(EXTRA_CALLER_NUMBER).orEmpty().ifBlank { "未知号码" }
                val callerName = intent.getStringExtra(EXTRA_CALLER_NAME)?.trim()?.takeIf(String::isNotBlank)
                val eventId = intent.getLongExtra(EXTRA_EVENT_ID, 0)
                if (!gate.begin()) {
                    if (stopping.get()) {
                        val notification =
                            CallBridgeNotificationFactory.createNotification(
                                this,
                                formatContactDisplay(caller, callerName),
                                ACTION_STOP,
                            )
                        runCatching {
                            startForeground(
                                CallBridgeNotificationFactory.NOTIFICATION_ID,
                                notification,
                                CallBridgeNotificationFactory.foregroundServiceType(this),
                            )
                        }.onFailure { Log.w(TAG, "Unable to promote rejected bridge start", it) }
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    serviceScope.launch { finishBridgeEvent(callEvents, eventListener, eventId, false) }
                    return START_NOT_STICKY
                }
                bridgeCall = BridgeCall(intent.getLongExtra(EXTRA_CALL_CREATED_AT, 0L), caller)
                runCatching {
                    startBridgeSession(
                        BridgeStartRequest(
                            callerNumber = caller,
                            callerName = callerName,
                            testMode = intent.action == ACTION_START_TEST,
                            eventId = eventId,
                            deliveryId = intent.getStringExtra(EXTRA_DELIVERY_ID),
                        ),
                    )
                }.onFailure { error ->
                    if (error is Error) throw error
                    Log.e(TAG, "Unable to start foreground bridge", error)
                    serviceScope.launch {
                        try {
                            finishBridgeEvent(callEvents, eventListener, eventId, false)
                        } finally {
                            stopSelf()
                        }
                    }
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopping.set(true)
        dtmfQueue.close()
        gate.close()
        callStateMonitor.stop()
        synchronized(this) { audioBridge.stop() }
        transport?.close("destroyed")
        transport = null
        serviceScope.cancel()
        if (_snapshot.value.phase != CallBridgePhase.ERROR) {
            _snapshot.value = CallBridgeSnapshot()
        }
        super.onDestroy()
    }

    private fun startBridgeSession(request: BridgeStartRequest) {
        audioStarted.set(false)
        isTestSession = request.testMode
        sawCellularActivity = false
        preferredCodec = WireAudioCodec.OPUS
        val initialDisplay = formatContactDisplay(request.callerNumber, request.callerName)
        val notification = CallBridgeNotificationFactory.createNotification(this, initialDisplay, ACTION_STOP)
        startForeground(
            CallBridgeNotificationFactory.NOTIFICATION_ID,
            notification,
            CallBridgeNotificationFactory.foregroundServiceType(this),
        )
        _snapshot.value = startingSnapshot(request.callerNumber, request.callerName, request.testMode)
        phoneStateMonitorActive = !request.testMode && callStateMonitor.start(::onCellularStateChanged)
        serviceScope.launch {
            runCatching {
                val settings = settingsRepository.settings.first().also { currentSettings = it }
                val resolvedCallerName =
                    resolveSessionCallerName(request, contactNameResolver).also { name ->
                        if (name != request.callerName) {
                            _snapshot.update { it.copy(callerName = name) }
                            if (!stopping.get()) {
                                val label = formatContactDisplay(request.callerNumber, name)
                                updateBridgeNotificationCaller(label, ACTION_STOP)
                            }
                        }
                    }
                val mode = resolveSessionAudioMode(request.testMode, capabilityInspector, settings.callAudioMode)
                val created =
                    signalingClient.createSession(
                        settings, request.callerNumber, mode, request.deliveryId, resolvedCallerName,
                    )
                val accepted = created.notifiedSubscribers > 0 || created.queuedSubscribers > 0
                finishBridgeEvent(callEvents, eventListener, request.eventId, accepted)
                if (stopping.get()) {
                    signalingClient.notifySessionEnded(settings, created.sessionId, "cancelled")
                    return@launch
                }
                currentSessionId = created.sessionId
                preferredCodec = WireAudioCodec.fromWireName(created.codec)
                _snapshot.update { it.toRinging(created, mode) }
                val opened =
                    signalingClient.openTransport(
                        settings, created.sessionId, created.quicUrl, createTransportListener(settings),
                    )
                if (stopping.get()) opened.close("cancelled") else transport = opened
            }.onFailure { error ->
                if (error is CancellationException) throw error
                runCatching { finishBridgeEvent(callEvents, eventListener, request.eventId, false) }
                    .onFailure { Log.w(TAG, "Unable to queue fallback call alert", it) }
                if (stopping.get()) return@launch
                Log.e(TAG, "Unable to start call bridge session", error)
                _snapshot.value =
                    failedSnapshot(request.callerNumber, _snapshot.value.callerName, request.testMode, error.message)
                shutdownSession(false, "startup_failed")
            }
        }
    }

    private fun onCellularStateChanged(state: Int) {
        if (stopping.get()) return
        gate.offHook = state == TelephonyManager.CALL_STATE_OFFHOOK
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                sawCellularActivity = true
                if (audioStarted.get()) serviceScope.launch { shutdownSession(false, "other_call") }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                sawCellularActivity = true
                if (!gate.acceptRequested) {
                    gate.close()
                    serviceScope.launch { shutdownSession(false, "answered_locally") }
                } else {
                    serviceScope.launch { startAudioBridgeIfNeeded() }
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (sawCellularActivity) {
                    gate.close()
                    serviceScope.launch { shutdownSession(endCellularCall = false, reason = "cellular_idle") }
                }
            }
        }
    }

    private fun createTransportListener(settings: AppSettings): CallTransportListener =
        object : CallTransportListener {
            override fun onOpen(transport: CallTransport) {
                if (stopping.get()) return transport.close("cancelled")
                this@CallBridgeService.transport = transport
                val mode = _snapshot.value.activeAudioMode ?: settings.callAudioMode
                _snapshot.update { it.copy(transportName = transport.transportName) }
                transport.sendControl(
                    CallControlMessage(
                        type = "state",
                        state = "RINGING",
                        audioMode = mode.name,
                        codec = preferredCodec.wireName,
                        transport = transport.transportName,
                        detail = if (isTestSession) "测试会话就绪，点击接听测试双向语音" else "手机响铃中",
                    ),
                )
            }

            override fun onControlMessage(message: CallControlMessage) {
                if (!stopping.get()) handleIncomingControl(message)
            }

            override fun onAudioPacket(packet: ByteArray) {
                if (!audioStarted.get() || stopping.get() || !gate.canStart(isTestSession)) return
                audioBridge.enqueueTxPacket(packet)
                _snapshot.update { current -> current.copy(txFrames = current.txFrames + 1) }
            }

            override fun onClosing(reason: String) {
                serviceScope.launch {
                    shutdownSession(endCellularCall = false, reason = reason)
                }
            }

            override fun onFailure(error: Throwable) {
                Log.e(TAG, "Call transport failed", error)
                if (!stopping.get()) {
                    _snapshot.update { current ->
                        current.copy(
                            phase = CallBridgePhase.ERROR,
                            statusMessage = "语音连接中断：${error.message ?: "网络异常"}",
                        )
                    }
                    serviceScope.launch { shutdownSession(endCellularCall = false, reason = "transport_failed") }
                }
            }
        }

    private fun handleIncomingControl(message: CallControlMessage) {
        when (message.type) {
            "peer" -> {
                val connected = message.connected == true
                gate.connected = connected
                if (!connected && gate.acceptRequested) {
                    gate.close()
                    serviceScope.launch { shutdownSession(false, "web_disconnected") }
                }
                _snapshot.update { current ->
                    current.copy(
                        webPeerConnected = connected,
                        statusMessage = if (connected) "网页端已连入会话" else current.statusMessage,
                    )
                }
                if (connected) serviceScope.launch { startAudioBridgeIfNeeded() }
            }
            "accept" -> serviceScope.launch { handleAcceptControl(message) }
            "reject", "hangup" ->
                serviceScope.launch {
                    shutdownSession(endCellularCall = !isTestSession, reason = "remote_${message.type}")
                }
            "dtmf" -> dtmfQueue.submit(message)
            "dtmf_reset" -> message.dtmfEpoch?.let(dtmfQueue::reset)
            "ended" ->
                serviceScope.launch {
                    shutdownSession(endCellularCall = false, reason = message.reason ?: "remote_ended")
                }
        }
    }

    private suspend fun handleAcceptControl(message: CallControlMessage) {
        if (!gate.requestAccept() || stopping.get()) return
        message.codec?.let { preferredCodec = WireAudioCodec.fromWireName(it) }
        val failure =
            when {
                isTestSession -> null
                !phoneStateMonitorActive ->
                    "missing_phone_state_permission" to "无法监听通话状态，请先授予「电话状态」权限后重试"
                !callControlExecutor.tryAcceptRingingCall(bridgeCall, sawCellularActivity, gate.offHook) ->
                    "accept_failed" to "无法接听目标来电，请在手机上确认来电状态和接听权限"
                else -> null
            }
        if (failure != null) {
            transport.sendControlSafely(CallControlMessage(type = "error", message = failure.second))
            shutdownSession(false, failure.first)
            return
        }
        gate.accepted = true
        startAudioBridgeIfNeeded()
        delay(ACCEPT_CONFIRM_TIMEOUT_MILLIS)
        if (!audioStarted.get()) shutdownSession(false, "accept_timeout")
    }

    @Synchronized
    private fun startAudioBridgeIfNeeded() {
        if (stopping.get() || !gate.canStart(isTestSession)) return
        if (!audioStarted.compareAndSet(false, true)) return
        val preferredMode = currentSettings?.callAudioMode ?: CallAudioMode.AUTO
        runCatching {
            val started =
                audioBridge.start(
                    preferredMode = preferredMode,
                    isCellularCall = !isTestSession,
                    preferredCodec = preferredCodec,
                ) { audioPacket ->
                    if (stopping.get() || !gate.canStart(isTestSession)) return@start
                    val activeTransport = transport ?: return@start
                    if (activeTransport.sendAudio(audioPacket)) {
                        _snapshot.update { current -> current.copy(rxFrames = current.rxFrames + 1) }
                    }
                }
            _snapshot.update { current ->
                current.copy(
                    phase = CallBridgePhase.ACTIVE,
                    activeAudioMode = started.effectiveMode,
                    activeCodec = started.activeCodec.wireName,
                    statusMessage = "通话桥接中（RX: ${started.rxSourceName}）",
                )
            }
            transport.sendControlSafely(
                CallControlMessage(
                    type = "state",
                    state = "OFFHOOK",
                    audioMode = started.effectiveMode.name,
                    codec = started.activeCodec.wireName,
                    transport = transport?.transportName,
                    detail = "RX: ${started.rxSourceName}",
                ),
            )
        }.onFailure { error ->
            audioStarted.set(false)
            Log.e(TAG, "Unable to start CallAudioBridge", error)
            val msg = error.message ?: "音频桥接启动失败"
            transport.sendControlSafely(CallControlMessage(type = "error", message = msg))
            _snapshot.update { current -> current.copy(phase = CallBridgePhase.ERROR, statusMessage = msg) }
            serviceScope.launch { shutdownSession(false, "audio_failed") }
        }
    }

    private suspend fun shutdownSession(
        endCellularCall: Boolean,
        reason: String,
    ) {
        if (!stopping.compareAndSet(false, true)) return
        dtmfQueue.close()
        gate.close()
        callStateMonitor.stop()
        synchronized(this) { audioBridge.stop() }
        val finalReason = if (endCellularCall) {
            val reject = reason == "remote_reject" || (reason == "local_stopped" && !gate.acceptRequested)
            val ended = runCatching { callControlExecutor.endCall(bridgeCall, reject) }
                .onFailure { Log.w(TAG, "Failed to end cellular call", it) }.getOrDefault(false)
            if (ended) reason else "end_failed"
        } else {
            reason
        }
        transport.sendControlSafely(CallControlMessage(type = "ended", reason = finalReason))
        transport?.close(finalReason)
        transport = null

        val sessionId = currentSessionId
        val settings = currentSettings
        currentSessionId = null
        if (sessionId != null && settings != null) {
            runCatching {
                withTimeoutOrNull(SHUTDOWN_NOTIFY_TIMEOUT_MILLIS) {
                    signalingClient.notifySessionEnded(settings, sessionId, finalReason)
                }
            }.onFailure { Log.w(TAG, "Unable to notify backend session ended", it) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "CallBridgeService"
        private const val ACCEPT_CONFIRM_TIMEOUT_MILLIS = 15_000L
        private const val SHUTDOWN_NOTIFY_TIMEOUT_MILLIS = 3_000L
        private const val ACTION_START_INCOMING = "io.sakurasou.renkei.START_CALL_BRIDGE"
        private const val ACTION_START_TEST = "io.sakurasou.renkei.START_TEST_CALL_BRIDGE"
        private const val ACTION_STOP = "io.sakurasou.renkei.STOP_CALL_BRIDGE"
        private const val EXTRA_CALL_CREATED_AT = "call_created_at"
        private const val EXTRA_DELIVERY_ID = "delivery_id"
        private const val EXTRA_EVENT_ID = "incoming_event_id"
        private const val EXTRA_CALLER_NUMBER = "caller_number"
        private const val EXTRA_CALLER_NAME = "caller_name"

        private val _snapshot = MutableStateFlow(CallBridgeSnapshot())
        val snapshot: StateFlow<CallBridgeSnapshot> = _snapshot.asStateFlow()

        fun startForIncomingCall(
            context: Context,
            callerNumber: String,
            eventId: Long,
            deliveryId: String,
            telecomCreatedAt: Long,
            callerName: String? = null,
        ): Boolean {
            val intent =
                Intent(context, CallBridgeService::class.java)
                    .setAction(ACTION_START_INCOMING)
                    .putExtra(EXTRA_CALLER_NUMBER, callerNumber)
                    .putExtra(EXTRA_CALLER_NAME, callerName)
                    .putExtra(EXTRA_EVENT_ID, eventId)
                    .putExtra(EXTRA_DELIVERY_ID, deliveryId)
                    .putExtra(EXTRA_CALL_CREATED_AT, telecomCreatedAt)
            return runCatching { context.startForegroundService(intent) }
                .onFailure { Log.e(TAG, "Unable to start CallBridgeService for incoming call", it) }.isSuccess
        }

        fun startTestSession(context: Context) {
            val intent =
                Intent(context, CallBridgeService::class.java)
                    .setAction(ACTION_START_TEST)
                    .putExtra(EXTRA_CALLER_NUMBER, "RenKei 语音自测")
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.e(TAG, "Unable to start CallBridgeService test session", it) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CallBridgeService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "Unable to stop CallBridgeService", it) }
        }
    }
}

private suspend fun finishBridgeEvent(
    callEvents: IncomingCallEventDAO,
    eventListener: EventDatabaseListener,
    id: Long,
    delivered: Boolean,
) {
    if (id == 0L) return
    val status = if (delivered) BaseEvent.Status.SENT else BaseEvent.Status.WAITING
    if (callEvents.finishBridge(id, status) > 0 && !delivered) {
        eventListener.notifyNewEvent()
    }
}

private suspend fun CallControlExecutor.tryAcceptRingingCall(
    target: BridgeCall,
    sawCellularActivity: Boolean,
    offHook: Boolean,
): Boolean = sawCellularActivity && !offHook && runCatching { acceptCall(target) }.getOrDefault(false)

internal suspend fun finishDtmf(
    result: ToneResult,
    inject: () -> Boolean,
    clear: () -> Unit,
): Boolean = when {
    result != ToneResult.USE_AUDIO -> result == ToneResult.SENT
    !inject() -> false
    else -> {
        try {
            delay(FALLBACK_DTMF_SPACING_MILLIS)
        } catch (cancelled: CancellationException) {
            clear()
            throw cancelled
        }
        true
    }
}

private const val FALLBACK_DTMF_SPACING_MILLIS = 200L

private fun CallTransport?.sendControlSafely(message: CallControlMessage) {
    val sent = this?.sendControl(message) ?: false
    if (!sent) {
        Log.d("CallBridgeService", "Control message not queued: ${message.type}")
    }
}

private data class BridgeStartRequest(
    val callerNumber: String,
    val callerName: String?,
    val testMode: Boolean,
    val eventId: Long,
    val deliveryId: String?,
)

private fun resolveSessionCallerName(
    request: BridgeStartRequest,
    contactNameResolver: ContactNameResolver,
): String? =
    if (request.testMode) {
        null
    } else {
        request.callerName ?: contactNameResolver.resolveDisplayName(request.callerNumber)
    }

private fun resolveSessionAudioMode(
    testMode: Boolean,
    capabilityInspector: CallAudioCapabilityInspector,
    preferredMode: CallAudioMode,
): CallAudioMode =
    if (testMode) {
        CallAudioMode.SPEAKERPHONE
    } else {
        capabilityInspector.inspect().resolveEffectiveMode(preferredMode)
    }

private fun Context.updateBridgeNotificationCaller(
    callerLabel: String,
    stopAction: String,
) {
    runCatching {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(
            CallBridgeNotificationFactory.NOTIFICATION_ID,
            CallBridgeNotificationFactory.createNotification(this, callerLabel, stopAction),
        )
    }.onFailure { Log.d("CallBridgeService", "Unable to refresh bridge notification caller label", it) }
}

private fun startingSnapshot(
    callerNumber: String,
    callerName: String?,
    testMode: Boolean,
): CallBridgeSnapshot =
    CallBridgeSnapshot(
        phase = CallBridgePhase.STARTING,
        callerNumber = callerNumber,
        callerName = callerName,
        statusMessage = "正在创建语音转发会话并发送 Bark 来电提醒…",
        isTestSession = testMode,
    )

private fun failedSnapshot(
    callerNumber: String,
    callerName: String?,
    testMode: Boolean,
    errorMessage: String?,
): CallBridgeSnapshot =
    CallBridgeSnapshot(
        phase = CallBridgePhase.ERROR,
        callerNumber = callerNumber,
        callerName = callerName,
        statusMessage = errorMessage ?: "创建语音转发会话失败",
        isTestSession = testMode,
    )

private fun CallBridgeSnapshot.toRinging(
    created: CreateCallSessionResponse,
    mode: CallAudioMode,
): CallBridgeSnapshot =
    copy(
        phase = CallBridgePhase.RINGING,
        sessionId = created.sessionId,
        activeAudioMode = mode,
        activeCodec = created.codec,
        statusMessage =
            if (created.queuedSubscribers > 0) {
                "Bark 已接受来电提醒 " + created.notifiedSubscribers + " 台，另有 " + created.queuedSubscribers + " 台等待补发普通提醒。"
            } else if (created.notifiedSubscribers > 0) {
                "已推送 Bark 来电提醒，等待网页端接听…"
            } else {
                "会话已创建（未找到已订阅的 Bark 目标），等待网页端连接…"
            },
    )

package io.sakurasou.renkei.call.bridge

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.telephony.TelephonyManager
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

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

    private lateinit var serviceScope: CoroutineScope
    private lateinit var callStateMonitor: CallStateMonitor
    private val audioStarted = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var currentSessionId: String? = null

    @Volatile
    private var currentSettings: AppSettings? = null

    @Volatile
    private var isTestSession: Boolean = false

    @Volatile
    private var sawCellularActivity: Boolean = false

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        callStateMonitor = CallStateMonitor(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_STOP ->
                serviceScope.launch { shutdownSession(endCellularCall = !isTestSession, reason = "local_stopped") }
            ACTION_START_INCOMING, ACTION_START_TEST -> {
                val caller = intent.getStringExtra(EXTRA_CALLER_NUMBER).orEmpty().ifBlank { "未知号码" }
                startBridgeSession(caller, testMode = intent.action == ACTION_START_TEST)
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        callStateMonitor.stop()
        audioBridge.stop()
        webSocket?.close(WS_NORMAL_CLOSURE, "destroyed")
        webSocket = null
        serviceScope.cancel()
        if (_snapshot.value.phase != CallBridgePhase.ERROR) {
            _snapshot.value = CallBridgeSnapshot()
        }
        super.onDestroy()
    }

    private fun startBridgeSession(
        callerNumber: String,
        testMode: Boolean,
    ) {
        stopping.set(false)
        audioStarted.set(false)
        isTestSession = testMode
        sawCellularActivity = false
        val notification = CallBridgeNotificationFactory.createNotification(this, callerNumber, ACTION_STOP)
        startForeground(
            CallBridgeNotificationFactory.NOTIFICATION_ID,
            notification,
            CallBridgeNotificationFactory.foregroundServiceType(this),
        )
        _snapshot.value =
            CallBridgeSnapshot(
                phase = CallBridgePhase.STARTING,
                callerNumber = callerNumber,
                statusMessage = "正在创建语音转发会话并发送 Bark 来电提醒…",
                isTestSession = testMode,
            )
        if (!testMode) callStateMonitor.start(::onCellularStateChanged)
        serviceScope.launch {
            runCatching {
                val settings = settingsRepository.settings.first().also { currentSettings = it }
                val mode =
                    if (testMode) {
                        CallAudioMode.SPEAKERPHONE
                    } else {
                        capabilityInspector.inspect().resolveEffectiveMode(settings.callAudioMode)
                    }
                val created = signalingClient.createSession(settings, callerNumber, mode)
                currentSessionId = created.sessionId
                _snapshot.update { it.toRinging(created, mode) }
                webSocket = signalingClient.openWebSocket(settings, created.sessionId, createSocketListener(settings))
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.e(TAG, "Unable to start call bridge session", error)
                _snapshot.value =
                    CallBridgeSnapshot(
                        phase = CallBridgePhase.ERROR,
                        callerNumber = callerNumber,
                        statusMessage = error.message ?: "创建语音转发会话失败",
                        isTestSession = testMode,
                    )
                stopSelf()
            }
        }
    }

    private fun onCellularStateChanged(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> sawCellularActivity = true
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                sawCellularActivity = true
                if (_snapshot.value.webPeerConnected) {
                    startAudioBridgeIfNeeded()
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (sawCellularActivity) {
                    serviceScope.launch { shutdownSession(endCellularCall = false, reason = "cellular_idle") }
                }
            }
        }
    }

    private fun createSocketListener(settings: AppSettings): WebSocketListener =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: Response,
            ) {
                val mode = _snapshot.value.activeAudioMode ?: settings.callAudioMode
                sendControl(
                    CallControlMessage(
                        type = "state",
                        state = "RINGING",
                        audioMode = mode.name,
                        detail = if (isTestSession) "测试会话就绪，点击接听测试双向语音" else "手机响铃中",
                    ),
                )
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                signalingClient.decodeControl(text)?.let(::handleIncomingControl)
            }

            override fun onMessage(
                webSocket: WebSocket,
                bytes: ByteString,
            ) {
                audioBridge.enqueueTxPcm(bytes.toByteArray())
                _snapshot.update { current -> current.copy(txFrames = current.txFrames + 1) }
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                val closeReason = reason.ifBlank { "ws_closed" }
                serviceScope.launch {
                    shutdownSession(endCellularCall = false, reason = closeReason)
                }
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                Log.e(TAG, "Call WebSocket failed", t)
                if (!stopping.get()) {
                    _snapshot.update { current ->
                        current.copy(
                            phase = CallBridgePhase.ERROR,
                            statusMessage = "语音连接中断：${t.message ?: "网络异常"}",
                        )
                    }
                    serviceScope.launch { shutdownSession(endCellularCall = false, reason = "ws_failed") }
                }
            }
        }

    private fun handleIncomingControl(message: CallControlMessage) {
        when (message.type) {
            "peer" -> {
                val connected = message.connected == true
                _snapshot.update { current ->
                    current.copy(
                        webPeerConnected = connected,
                        statusMessage = if (connected) "网页端已连入会话" else current.statusMessage,
                    )
                }
            }
            "accept" ->
                serviceScope.launch {
                    if (!isTestSession && !callControlExecutor.acceptCall()) {
                        sendControl(
                            CallControlMessage(
                                type = "error",
                                message = "接听电话失败，请授予接听电话权限或 Root 权限",
                            ),
                        )
                    }
                    startAudioBridgeIfNeeded()
                }
            "reject", "hangup" ->
                serviceScope.launch {
                    shutdownSession(endCellularCall = !isTestSession, reason = "remote_${message.type}")
                }
            "dtmf" -> message.digit?.firstOrNull()?.let(audioBridge::injectDtmf)
            "ended" ->
                serviceScope.launch {
                    shutdownSession(endCellularCall = false, reason = message.reason ?: "remote_ended")
                }
        }
    }

    private fun startAudioBridgeIfNeeded() {
        if (!audioStarted.compareAndSet(false, true)) return
        val preferredMode = currentSettings?.callAudioMode ?: CallAudioMode.AUTO
        runCatching {
            val started =
                audioBridge.start(
                    preferredMode = preferredMode,
                    isCellularCall = !isTestSession,
                ) { pcmFrame ->
                    val socket = webSocket ?: return@start
                    if (socket.queueSize() < MAX_WS_QUEUE_BYTES && socket.send(pcmFrame.toByteString())) {
                        _snapshot.update { current -> current.copy(rxFrames = current.rxFrames + 1) }
                    }
                }
            _snapshot.update { current ->
                current.copy(
                    phase = CallBridgePhase.ACTIVE,
                    activeAudioMode = started.effectiveMode,
                    statusMessage = "通话桥接中（RX: ${started.rxSourceName}）",
                )
            }
            sendControl(
                CallControlMessage(
                    type = "state",
                    state = "OFFHOOK",
                    audioMode = started.effectiveMode.name,
                    detail = "RX: ${started.rxSourceName}",
                ),
            )
        }.onFailure { error ->
            audioStarted.set(false)
            Log.e(TAG, "Unable to start CallAudioBridge", error)
            val msg = error.message ?: "音频桥接启动失败"
            sendControl(CallControlMessage(type = "error", message = msg))
            _snapshot.update { current -> current.copy(phase = CallBridgePhase.ERROR, statusMessage = msg) }
        }
    }

    private suspend fun shutdownSession(
        endCellularCall: Boolean,
        reason: String,
    ) {
        if (!stopping.compareAndSet(false, true)) return
        callStateMonitor.stop()
        audioBridge.stop()
        if (endCellularCall) {
            runCatching { callControlExecutor.endCall() }
                .onFailure { Log.w(TAG, "Failed to end cellular call", it) }
        }
        sendControl(CallControlMessage(type = "ended", reason = reason))
        webSocket?.close(WS_NORMAL_CLOSURE, reason.take(MAX_CLOSE_REASON_LENGTH))
        webSocket = null

        val sessionId = currentSessionId
        val settings = currentSettings
        currentSessionId = null
        if (sessionId != null && settings != null) {
            runCatching { signalingClient.notifySessionEnded(settings, sessionId, reason) }
                .onFailure { Log.w(TAG, "Unable to notify backend session ended", it) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun sendControl(message: CallControlMessage) {
        val sent = webSocket?.send(signalingClient.encodeControl(message)) ?: false
        if (!sent) {
            Log.d(TAG, "Control message not queued: ${message.type}")
        }
    }

    companion object {
        private const val TAG = "CallBridgeService"
        private const val ACTION_START_INCOMING = "io.sakurasou.renkei.START_CALL_BRIDGE"
        private const val ACTION_START_TEST = "io.sakurasou.renkei.START_TEST_CALL_BRIDGE"
        private const val ACTION_STOP = "io.sakurasou.renkei.STOP_CALL_BRIDGE"
        private const val EXTRA_CALLER_NUMBER = "caller_number"
        private const val WS_NORMAL_CLOSURE = 1000
        private const val MAX_WS_QUEUE_BYTES = 16_384L
        private const val MAX_CLOSE_REASON_LENGTH = 64

        private val _snapshot = MutableStateFlow(CallBridgeSnapshot())
        val snapshot: StateFlow<CallBridgeSnapshot> = _snapshot.asStateFlow()

        fun startForIncomingCall(
            context: Context,
            callerNumber: String,
        ) {
            val intent =
                Intent(context, CallBridgeService::class.java)
                    .setAction(ACTION_START_INCOMING)
                    .putExtra(EXTRA_CALLER_NUMBER, callerNumber)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.e(TAG, "Unable to start CallBridgeService for incoming call", it) }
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

private fun CallBridgeSnapshot.toRinging(
    created: CreateCallSessionResponse,
    mode: CallAudioMode,
): CallBridgeSnapshot =
    copy(
        phase = CallBridgePhase.RINGING,
        sessionId = created.sessionId,
        activeAudioMode = mode,
        statusMessage =
            if (created.notifiedSubscribers > 0) {
                "已推送 Bark 来电提醒，等待网页端接听…"
            } else {
                "会话已创建（未找到已订阅的 Bark 目标），等待网页端连接…"
            },
    )

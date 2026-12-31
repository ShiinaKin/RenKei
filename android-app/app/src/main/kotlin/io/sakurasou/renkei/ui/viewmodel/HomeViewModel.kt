package io.sakurasou.renkei.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.sakurasou.renkei.call.IncomingCallReceipt
import io.sakurasou.renkei.consumer.DaemonService
import io.sakurasou.renkei.consumer.EventConsumer
import io.sakurasou.renkei.data.IncomingCallRepository
import io.sakurasou.renkei.data.SmsRepository
import io.sakurasou.renkei.root.KeepAliveDiagnostics
import io.sakurasou.renkei.root.KsuKeepAliveManager
import io.sakurasou.renkei.sms.SmsReceipt
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class RootKeepAliveUiState(
    val enabled: Boolean = false,
    val isBusy: Boolean = false,
    val diagnostics: KeepAliveDiagnostics = KeepAliveDiagnostics(),
    val message: String? = null,
    val isError: Boolean = false,
)

data class HomeUiState(
    val latestSms: SmsReceipt? = null,
    val latestIncomingCall: IncomingCallReceipt? = null,
    val isSendingSimulatedNotification: Boolean = false,
    val simulatedNotificationMessage: String? = null,
    val isSimulatedNotificationError: Boolean = false,
    val rootKeepAlive: RootKeepAliveUiState = RootKeepAliveUiState(),
)

@HiltViewModel
class HomeViewModel
@Inject
constructor(
    @ApplicationContext private val context: Context,
    smsRepository: SmsRepository,
    incomingCallRepository: IncomingCallRepository,
    private val eventConsumer: EventConsumer,
    private val ksuKeepAliveManager: KsuKeepAliveManager,
) : ViewModel() {
    private val simulatedNotificationState = MutableStateFlow(SimulatedNotificationState())
    private val keepAliveFeedbackState = MutableStateFlow(KeepAliveFeedbackState())

    private val rootKeepAliveUiState =
        combine(
            ksuKeepAliveManager.isEnabled,
            ksuKeepAliveManager.isBusy,
            ksuKeepAliveManager.diagnostics,
            keepAliveFeedbackState,
        ) { enabled, isBusy, diagnostics, feedback ->
            RootKeepAliveUiState(
                enabled = enabled,
                isBusy = isBusy,
                diagnostics = diagnostics,
                message = feedback.message,
                isError = feedback.isError,
            )
        }

    val uiState: StateFlow<HomeUiState> =
        combine(
            smsRepository.observeLatest(),
            incomingCallRepository.observeLatest(),
            simulatedNotificationState,
            rootKeepAliveUiState,
        ) { latestSms, latestIncomingCall, simulatedNotification, rootKeepAlive ->
            HomeUiState(
                latestSms = latestSms,
                latestIncomingCall = latestIncomingCall,
                isSendingSimulatedNotification = simulatedNotification.isSending,
                simulatedNotificationMessage = simulatedNotification.message,
                isSimulatedNotificationError = simulatedNotification.isError,
                rootKeepAlive = rootKeepAlive,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = HomeUiState(),
        )

    init {
        refreshKeepAliveDiagnostics()
    }

    fun setServiceEnabled(enabled: Boolean) {
        DaemonService.setEnabled(context, enabled)
        if (!enabled) {
            viewModelScope.launch {
                val keepAliveActive = runCatching { ksuKeepAliveManager.isEnabled.first() }.getOrDefault(false)
                if (keepAliveActive) {
                    val result = ksuKeepAliveManager.disable()
                    keepAliveFeedbackState.value =
                        KeepAliveFeedbackState(
                            message =
                                if (result.success) {
                                    "已停止转发守护，并同步关闭 KSU Root 保活"
                                } else {
                                    result.message
                                },
                            isError = !result.success,
                        )
                }
            }
        }
    }

    fun setRootKeepAliveEnabled(enabled: Boolean) {
        viewModelScope.launch {
            keepAliveFeedbackState.value = KeepAliveFeedbackState()
            val result =
                if (enabled) {
                    ksuKeepAliveManager.enable()
                } else {
                    ksuKeepAliveManager.disable()
                }
            keepAliveFeedbackState.value =
                KeepAliveFeedbackState(
                    message = result.message,
                    isError = !result.success,
                )
        }
    }

    fun reapplyRootKeepAlive() {
        viewModelScope.launch {
            keepAliveFeedbackState.value = KeepAliveFeedbackState()
            val result = ksuKeepAliveManager.reapply()
            keepAliveFeedbackState.value =
                KeepAliveFeedbackState(
                    message = result.message,
                    isError = !result.success,
                )
        }
    }

    fun refreshKeepAliveDiagnostics() {
        viewModelScope.launch {
            ksuKeepAliveManager.refreshDiagnostics()
        }
    }

    fun sendSimulatedNotification() {
        if (simulatedNotificationState.value.isSending) return
        viewModelScope.launch {
            simulatedNotificationState.update {
                SimulatedNotificationState(isSending = true)
            }
            runCatching { eventConsumer.sendSimulatedNotification() }
                .onSuccess {
                    simulatedNotificationState.update {
                        SimulatedNotificationState(message = "模拟通知已发送，请检查 Bark")
                    }
                }.onFailure { error ->
                    simulatedNotificationState.update {
                        SimulatedNotificationState(
                            message = error.message ?: "模拟通知发送失败",
                            isError = true,
                        )
                    }
                }
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

private data class SimulatedNotificationState(
    val isSending: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
)

private data class KeepAliveFeedbackState(
    val message: String? = null,
    val isError: Boolean = false,
)

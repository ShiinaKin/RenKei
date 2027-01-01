@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.call.bridge.CallAudioCapabilities
import io.sakurasou.renkei.call.bridge.CallAudioMode
import io.sakurasou.renkei.call.bridge.CallBridgePhase
import io.sakurasou.renkei.call.bridge.CallBridgeSnapshot
import io.sakurasou.renkei.common.formatContactDisplay
import io.sakurasou.renkei.ui.viewmodel.VoiceForwardingUiState
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val AUDIO_MODE_OPTIONS = listOf("自动（优先直注）", "纯软件直注", "免提声学回环")
private val AUDIO_MODES = listOf(CallAudioMode.AUTO, CallAudioMode.TELEPHONY_DIRECT, CallAudioMode.SPEAKERPHONE)

@Composable
fun VoiceForwardingCard(
    state: VoiceForwardingUiState,
    onToggle: (Boolean) -> Unit,
    onSelectMode: (CallAudioMode) -> Unit,
    onStartTestCall: () -> Unit,
    onStopCall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedIndex = AUDIO_MODES.indexOf(state.audioMode).coerceAtLeast(0)
    Card(modifier = modifier.fillMaxWidth()) {
        SwitchPreference(
            title = "来电语音转发 (QUIC / WSS)",
            summary = state.headerSummary(),
            checked = state.enabled,
            onCheckedChange = onToggle,
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        OverlayDropdownPreference(
            title = "音频路由模式",
            summary = "具备 KSU 特权模块时可无外放纯软件直注通话上行",
            items = AUDIO_MODE_OPTIONS,
            selectedIndex = selectedIndex,
            onSelectedIndexChange = { index ->
                AUDIO_MODES.getOrNull(index)?.let(onSelectMode)
            },
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        BasicComponent(
            title = "硬件通路状态",
            summary = state.capabilities.summaryLine(state.audioMode),
        )
        if (state.bridgeSnapshot.phase != CallBridgePhase.IDLE) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            ActiveCallBridgeSummary(
                snapshot = state.bridgeSnapshot,
                onStopCall = onStopCall,
            )
        }
        if (!state.bridgeSnapshot.isRunning) {
            TextButton(
                text = "发起语音转发测试（推送 Bark 来电页）",
                onClick = onStartTestCall,
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            )
        }
    }
}

@Composable
private fun ActiveCallBridgeSummary(
    snapshot: CallBridgeSnapshot,
    onStopCall: () -> Unit,
) {
    val isError = snapshot.phase == CallBridgePhase.ERROR
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "${snapshot.phaseLabel()} · ${formatContactDisplay(snapshot.callerNumber, snapshot.callerName)}",
            style = MiuixTheme.textStyles.body1,
            fontWeight = FontWeight.Medium,
            color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
        )
        snapshot.statusMessage?.let { detail ->
            Text(
                text = detail,
                style = MiuixTheme.textStyles.footnote1,
                color = if (isError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (snapshot.phase == CallBridgePhase.ACTIVE) {
            val transportLabel = if (snapshot.transportName == "quic") "QUIC" else "WSS"
            val codecLabel = if (snapshot.activeCodec == "pcm") "PCM 16k" else "Opus"
            Text(
                text = "$transportLabel · $codecLabel · RX: ${snapshot.rxFrames} · TX: ${snapshot.txFrames}",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (snapshot.isRunning) {
            TextButton(
                text = if (snapshot.isTestSession) "结束测试会话" else "挂断并结束转发",
                onClick = onStopCall,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

private fun VoiceForwardingUiState.headerSummary(): String =
    when {
        bridgeSnapshot.phase == CallBridgePhase.ACTIVE -> "通话桥接进行中 · Opus 双向低延迟透传"
        bridgeSnapshot.phase == CallBridgePhase.RINGING -> "来电响铃中，等待 Safari 网页端接听"
        enabled -> "已开启，优先通过 QUIC/Opus 转发（不可用时自动回退 WSS）"
        else -> "未开启（来电仍按普通文字通知转发）"
    }

private fun CallAudioCapabilities.summaryLine(preferred: CallAudioMode): String {
    val effective = resolveEffectiveMode(preferred)
    val modeName = if (effective == CallAudioMode.TELEPHONY_DIRECT) "纯软件直注" else "免提声学回环"
    val rxStatus = if (hasCaptureAudioOutput) "RX 直采就绪" else "RX 麦克风模式"
    val txStatus = if (hasTelephonyTxDevice) "HAL 支持 Telephony Tx" else "未检测到 Telephony Tx"
    val dtmfStatus = if (hasControlInCallExperience) "原生带外 DTMF" else "带内音频 DTMF"
    return "预计生效：$modeName · $rxStatus · $txStatus · $dtmfStatus"
}

private fun CallBridgeSnapshot.phaseLabel(): String =
    when (phase) {
        CallBridgePhase.IDLE -> "空闲"
        CallBridgePhase.STARTING -> "创建会话中"
        CallBridgePhase.RINGING -> "响铃等待接听"
        CallBridgePhase.ACTIVE -> "双向语音中"
        CallBridgePhase.ERROR -> "语音会话异常"
    }

@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.R
import io.sakurasou.renkei.call.IncomingCallReceipt
import io.sakurasou.renkei.call.bridge.CallAudioMode
import io.sakurasou.renkei.common.formatContactDisplay
import io.sakurasou.renkei.consumer.DaemonService
import io.sakurasou.renkei.root.KeepAliveDiagnostics
import io.sakurasou.renkei.root.RootAccessInfo
import io.sakurasou.renkei.root.RootAccessState
import io.sakurasou.renkei.root.RootProvider
import io.sakurasou.renkei.sms.SmsReceipt
import io.sakurasou.renkei.ui.component.RootKeepAliveSection
import io.sakurasou.renkei.ui.component.VoiceForwardingCard
import io.sakurasou.renkei.ui.theme.RenKeiTheme
import io.sakurasou.renkei.ui.viewmodel.HomeUiState
import io.sakurasou.renkei.ui.viewmodel.RootKeepAliveUiState
import java.text.DateFormat
import java.util.Date
import java.util.Properties
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private const val MILLIS_PER_SECOND = 1_000L

sealed interface HomeAction {
    data class SetServiceEnabled(
        val enabled: Boolean,
    ) : HomeAction

    data class SetRootKeepAliveEnabled(
        val enabled: Boolean,
    ) : HomeAction

    data object ReapplyRootKeepAlive : HomeAction

    data object RefreshKeepAliveDiagnostics : HomeAction

    data class SetVoiceForwardingEnabled(
        val enabled: Boolean,
    ) : HomeAction

    data class SelectCallAudioMode(
        val mode: CallAudioMode,
    ) : HomeAction

    data object StartTestCallSession : HomeAction

    data object StopCallBridge : HomeAction

    data object SendSimulatedNotification : HomeAction
}

@Composable
fun HomeScreen(
    uiState: HomeUiState,
    modifier: Modifier = Modifier,
    serviceState: DaemonService.State = DaemonService.State.STOPPED,
    bottomBarPadding: Dp = 0.dp,
    onAction: (HomeAction) -> Unit = {},
) {
    val scrollBehavior = MiuixScrollBehavior()
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = "RenKei",
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding =
                PaddingValues(
                    top = innerPadding.calculateTopPadding() + 4.dp,
                    bottom = bottomBarPadding + 24.dp,
                ),
        ) {
            item {
                SmallTitle("后台守护")
                ForwardingCard(
                    serviceState = serviceState,
                    rootKeepAlive = uiState.rootKeepAlive,
                    onAction = onAction,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            item {
                SmallTitle("实时语音转发")
                VoiceForwardingCard(
                    state = uiState.voiceForwarding,
                    onToggle = { onAction(HomeAction.SetVoiceForwardingEnabled(it)) },
                    onSelectMode = { onAction(HomeAction.SelectCallAudioMode(it)) },
                    onStartTestCall = { onAction(HomeAction.StartTestCallSession) },
                    onStopCall = { onAction(HomeAction.StopCallBridge) },
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            item {
                SmallTitle("转发状态与测试")
                MonitorAndTestCard(
                    uiState = uiState,
                    onSendSimulation = { onAction(HomeAction.SendSimulatedNotification) },
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            item {
                Spacer(Modifier.height(20.dp))
                RightAndAbout()
            }
        }
    }
}

@Composable
private fun ForwardingCard(
    serviceState: DaemonService.State,
    rootKeepAlive: RootKeepAliveUiState,
    onAction: (HomeAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val running = serviceState == DaemonService.State.RUNNING
    Card(modifier = modifier.fillMaxWidth()) {
        SwitchPreference(
            title = "转发守护",
            summary =
                when (serviceState) {
                    DaemonService.State.RUNNING -> "守护中，每 30 秒检查待发队列。关闭守护不会关闭转发。"
                    DaemonService.State.STOPPED -> "开启后显示常驻通知，定时重试向服务器转发短信和来电提醒。"
                    DaemonService.State.NOTIFICATIONS_DISABLED ->
                        "请在系统设置中允许 RenKei 通知并开启「转发守护」通知类别，然后重试。"
                    DaemonService.State.START_FAILED -> "无法启动守护，请检查系统后台运行限制后重试。"
                },
            checked = running,
            onCheckedChange = { onAction(HomeAction.SetServiceEnabled(it)) },
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        RootKeepAliveSection(
            state = rootKeepAlive,
            onToggle = { onAction(HomeAction.SetRootKeepAliveEnabled(it)) },
            onReapply = { onAction(HomeAction.ReapplyRootKeepAlive) },
            onRefresh = { onAction(HomeAction.RefreshKeepAliveDiagnostics) },
        )
    }
}

@Composable
private fun MonitorAndTestCard(
    uiState: HomeUiState,
    onSendSimulation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        BasicComponent(
            title = "短信接收测试",
            summary = uiState.latestSms.description(),
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        BasicComponent(
            title = "来电监听测试",
            summary = uiState.latestIncomingCall.description(),
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        BasicComponent(
            title = "Bark 推送测试",
            summary = "通过当前服务器配置发送一条端到端加密模拟消息。",
            bottomAction = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        text = if (uiState.isSendingSimulatedNotification) "正在发送…" else "发送模拟通知",
                        onClick = onSendSimulation,
                        enabled = !uiState.isSendingSimulatedNotification,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                    uiState.simulatedNotificationMessage?.let { message ->
                        Text(
                            text = message,
                            color =
                                if (uiState.isSimulatedNotificationError) {
                                    MiuixTheme.colorScheme.error
                                } else {
                                    MiuixTheme.colorScheme.primary
                                },
                            style = MiuixTheme.textStyles.footnote1,
                        )
                    }
                }
            },
        )
    }
}

@Composable
@Suppress("LongMethod")
private fun RightAndAbout() {
    val context = LocalContext.current
    val buildRecord =
        remember(context) {
            context.resources.openRawResource(R.raw.build_record).bufferedReader().use { reader ->
                val properties = Properties().apply { load(reader) }
                BuildRecord(
                    version = properties.getProperty("version", "unknown"),
                    commitId = properties.getProperty("commitId", "unknown"),
                    buildTime = properties.getProperty("buildTime", "unknown"),
                )
            }
        }
    val linkStyle =
        TextLinkStyles(
            style =
                SpanStyle(
                    color = MiuixTheme.colorScheme.primary,
                    textDecoration = TextDecoration.None,
                ),
        )

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            text =
                buildAnnotatedString {
                    append("RenKei ${buildRecord.version} | ")
                    withLink(LinkAnnotation.Url("https://github.com/ShiinaKin/RenKei", linkStyle)) {
                        append("GitHub")
                    }
                    append(" | Shiina Kin")
                },
        )
        Text(
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            text =
                buildAnnotatedString {
                    withLink(
                        LinkAnnotation.Url(
                            "https://github.com/ShiinaKin/RenKei/commit/${buildRecord.commitId}",
                            linkStyle,
                        ),
                    ) {
                        append(buildRecord.commitId)
                    }
                    append(" | ${buildRecord.buildTime}")
                },
        )
    }
}

private data class BuildRecord(
    val version: String,
    val commitId: String,
    val buildTime: String,
)

private fun SmsReceipt?.description(): String =
    if (this == null) {
        "尚未收到测试短信。授权后，请发送一条测试短信到本机。"
    } else {
        val time = DateFormat.getDateTimeInstance().format(Date(receivedAtEpochMillis))
        "$time\n$content"
    }

private fun IncomingCallReceipt?.description(): String =
    if (this == null) {
        "尚未检测到测试来电。启用来电识别角色后，请从另一部手机拨打本机。"
    } else {
        val time = DateFormat.getDateTimeInstance().format(Date(receivedAtEpochMillis))
        "$time\n${formatContactDisplay(callerNumber, callerName)}"
    }

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    RenKeiTheme {
        HomeScreen(
            serviceState = DaemonService.State.RUNNING,
            uiState =
                HomeUiState(
                    latestSms = SmsReceipt(System.currentTimeMillis(), "测试短信内容"),
                    latestIncomingCall = IncomingCallReceipt(System.currentTimeMillis(), "+86 138 0000 0000"),
                    rootKeepAlive =
                        RootKeepAliveUiState(
                            enabled = true,
                            diagnostics =
                                KeepAliveDiagnostics(
                                    rootAccess =
                                        RootAccessInfo(
                                            state = RootAccessState.GRANTED,
                                            provider = RootProvider.KERNEL_SU,
                                            version = "1.0.5",
                                        ),
                                    scriptInstalled = true,
                                    scriptVersion = 1,
                                    watchdogRunning = true,
                                    watchdogPid = 4210,
                                    dozeWhitelisted = true,
                                    standbyBucket = "10",
                                    oomScoreAdj = -900,
                                    daemonServiceRunning = true,
                                    lastHeartbeatEpochSeconds = System.currentTimeMillis() / MILLIS_PER_SECOND,
                                ),
                        ),
                ),
        )
    }
}

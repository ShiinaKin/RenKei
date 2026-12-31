@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.screen

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.R
import io.sakurasou.renkei.call.IncomingCallReceipt
import io.sakurasou.renkei.consumer.DaemonService
import io.sakurasou.renkei.root.KeepAliveDiagnostics
import io.sakurasou.renkei.root.RootAccessInfo
import io.sakurasou.renkei.root.RootAccessState
import io.sakurasou.renkei.root.RootProvider
import io.sakurasou.renkei.sms.SmsReceipt
import io.sakurasou.renkei.ui.component.RootKeepAliveSection
import io.sakurasou.renkei.ui.viewmodel.HomeUiState
import io.sakurasou.renkei.ui.viewmodel.RootKeepAliveUiState
import java.text.DateFormat
import java.util.Date
import java.util.Properties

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

    data object SendSimulatedNotification : HomeAction
}

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun HomeScreen(
    uiState: HomeUiState,
    serviceState: DaemonService.State = DaemonService.State.STOPPED,
    onAction: (HomeAction) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Scaffold(modifier = modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
                    .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ForwardingCard(
                serviceState = serviceState,
                rootKeepAlive = uiState.rootKeepAlive,
                onAction = onAction,
            )
            SmsMoniterStatusCard(uiState.latestSms)
            IncomingCallMoniterStatusCard(uiState.latestIncomingCall)
            SimulatedNotificationCard(
                isSending = uiState.isSendingSimulatedNotification,
                message = uiState.simulatedNotificationMessage,
                isError = uiState.isSimulatedNotificationError,
                onSend = { onAction(HomeAction.SendSimulatedNotification) },
            )
            HorizontalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outline,
            )
            RightAndAbout()
        }
    }
}

@Composable
private fun ForwardingCard(
    serviceState: DaemonService.State,
    rootKeepAlive: RootKeepAliveUiState,
    onAction: (HomeAction) -> Unit,
) {
    val running = serviceState == DaemonService.State.RUNNING
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("转发守护", style = MaterialTheme.typography.titleMedium)
                Switch(
                    checked = running,
                    onCheckedChange = { onAction(HomeAction.SetServiceEnabled(it)) },
                )
            }
            Text(
                text =
                    when (serviceState) {
                        DaemonService.State.RUNNING -> "守护中，每 30 秒检查待发队列。关闭守护不会关闭转发。"
                        DaemonService.State.STOPPED -> "开启后显示常驻通知，定时重试向已配置的服务器转发短信和来电提醒。"
                        DaemonService.State.NOTIFICATIONS_DISABLED ->
                            "请在系统设置中允许 RenKei 通知并开启「转发守护」通知类别，然后重试。"
                        DaemonService.State.START_FAILED -> "无法启动守护，请检查系统后台运行限制后重试。"
                    },
                style = MaterialTheme.typography.bodyMedium,
            )
            HorizontalDivider()
            RootKeepAliveSection(
                state = rootKeepAlive,
                onToggle = { onAction(HomeAction.SetRootKeepAliveEnabled(it)) },
                onReapply = { onAction(HomeAction.ReapplyRootKeepAlive) },
                onRefresh = { onAction(HomeAction.RefreshKeepAliveDiagnostics) },
            )
        }
    }
}

@Composable
private fun SimulatedNotificationCard(
    isSending: Boolean,
    message: String?,
    isError: Boolean,
    onSend: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Bark 推送测试",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "通过当前服务器配置发送一条加密模拟消息。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onSend,
                enabled = !isSending,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (isSending) "正在发送…" else "发送模拟通知")
            }
            message?.let {
                Text(
                    text = it,
                    color =
                        if (isError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun SmsMoniterStatusCard(latestReceipt: SmsReceipt?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "短信接收测试",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = latestReceipt.description(),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun IncomingCallMoniterStatusCard(latestIncomingCall: IncomingCallReceipt?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "来电监听测试",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = latestIncomingCall.description(),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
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

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
            text =
                buildAnnotatedString {
                    append("RenKei ${buildRecord.version}")
                    append(" | ")
                    withLink(
                        link =
                            LinkAnnotation.Url(
                                url = "https://github.com/ShiinaKin/RenKei",
                                styles =
                                    TextLinkStyles(
                                        style =
                                            SpanStyle(
                                                color = MaterialTheme.colorScheme.primary,
                                                textDecoration = TextDecoration.None,
                                            ),
                                    ),
                            ),
                    ) {
                        append("Github")
                    }
                    append(" | ")
                    append("Shiina Kin")
                },
        )
        Text(
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
            text =
                buildAnnotatedString {
                    withLink(
                        link =
                            LinkAnnotation.Url(
                                url = "https://github.com/ShiinaKin/RenKei/commit/${buildRecord.commitId}",
                                styles =
                                    TextLinkStyles(
                                        style =
                                            SpanStyle(
                                                color = MaterialTheme.colorScheme.primary,
                                                textDecoration = TextDecoration.None,
                                            ),
                                    ),
                            ),
                    ) {
                        append(buildRecord.commitId)
                    }
                    append(" | ")
                    append(buildRecord.buildTime)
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
        "$time\n$callerNumber"
    }

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    HomeScreen(
        serviceState = DaemonService.State.RUNNING,
        uiState =
            HomeUiState(
                latestSms =
                    SmsReceipt(
                        receivedAtEpochMillis = System.currentTimeMillis(),
                        content = "测试短信内容",
                    ),
                latestIncomingCall =
                    IncomingCallReceipt(
                        receivedAtEpochMillis = System.currentTimeMillis(),
                        callerNumber = "+86 138 0000 0000",
                    ),
                rootKeepAlive =
                    RootKeepAliveUiState(
                        enabled = true,
                        diagnostics =
                            KeepAliveDiagnostics(
                                rootAccess =
                                    RootAccessInfo(
                                        state = RootAccessState.GRANTED,
                                        provider = RootProvider.KERNEL_SU,
                                        version = "ksud 1.0.5",
                                    ),
                                scriptInstalled = true,
                                scriptVersion = 1,
                                watchdogRunning = true,
                                watchdogPid = 4210,
                                dozeWhitelisted = true,
                                standbyBucket = "10",
                                oomScoreAdj = -900,
                                daemonServiceRunning = true,
                                reviveCount = 1,
                                lastHeartbeatEpochSeconds = System.currentTimeMillis() / MILLIS_PER_SECOND,
                            ),
                    ),
            ),
    )
}

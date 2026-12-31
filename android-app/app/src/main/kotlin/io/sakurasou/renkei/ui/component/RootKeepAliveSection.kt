@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.root.KeepAliveDiagnostics
import io.sakurasou.renkei.root.RootAccessInfo
import io.sakurasou.renkei.root.RootAccessState
import io.sakurasou.renkei.root.RootProvider
import io.sakurasou.renkei.ui.viewmodel.RootKeepAliveUiState
import java.text.DateFormat
import java.util.Date

private const val MILLIS_PER_SECOND = 1_000L

@Composable
fun RootKeepAliveSection(
    state: RootKeepAliveUiState,
    onToggle: (Boolean) -> Unit,
    onReapply: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RootKeepAliveHeader(state = state, onToggle = onToggle)
        Text(
            text = state.guidanceText(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        KeepAliveDiagnosticsSummary(diagnostics = state.diagnostics)
        state.message?.let { feedback ->
            Text(
                text = feedback,
                color =
                    if (state.isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        RootKeepAliveActions(
            enabled = state.enabled,
            isBusy = state.isBusy,
            onReapply = onReapply,
            onRefresh = onRefresh,
        )
    }
}

@Composable
private fun RootKeepAliveHeader(
    state: RootKeepAliveUiState,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("KSU Root 保活", style = MaterialTheme.typography.titleSmall)
            Text(
                text = state.statusBadgeText(),
                style = MaterialTheme.typography.bodySmall,
                color = state.statusBadgeColor(),
            )
        }
        Switch(
            checked = state.enabled,
            enabled = !state.isBusy,
            onCheckedChange = onToggle,
        )
    }
}

@Composable
private fun RootKeepAliveActions(
    enabled: Boolean,
    isBusy: Boolean,
    onReapply: () -> Unit,
    onRefresh: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (enabled) {
            OutlinedButton(
                onClick = onReapply,
                enabled = !isBusy,
            ) {
                Text(if (isBusy) "处理中…" else "重新应用策略")
            }
        }
        TextButton(
            onClick = onRefresh,
            enabled = !isBusy,
        ) {
            Text(if (isBusy) "检测中…" else "刷新诊断")
        }
    }
}

@Composable
private fun KeepAliveDiagnosticsSummary(diagnostics: KeepAliveDiagnostics) {
    val root = diagnostics.rootAccess
    if (root.state == RootAccessState.CHECKING) {
        Text(
            text = "诊断状态：正在检测 KernelSU Root 环境…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
        )
        return
    }
    if (!root.isGranted) return

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        diagnostics.summaryLines().forEach { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun RootKeepAliveUiState.statusBadgeText(): String =
    when {
        isBusy -> "正在应用 Root 配置…"
        enabled && diagnostics.watchdogRunning -> "守护脚本运行中"
        enabled && !diagnostics.rootAccess.isGranted -> "已开启，等待 Root 授权"
        enabled -> "已开启，等待守护拉起"
        diagnostics.rootAccess.state == RootAccessState.CHECKING -> "检测 Root 状态中…"
        diagnostics.rootAccess.isGranted -> "Root 已就绪，未开启保活"
        else -> "未检测到 Root 授权"
    }

@Composable
private fun RootKeepAliveUiState.statusBadgeColor() =
    when {
        isBusy || diagnostics.rootAccess.state == RootAccessState.CHECKING -> MaterialTheme.colorScheme.secondary
        enabled && diagnostics.watchdogRunning -> MaterialTheme.colorScheme.primary
        enabled -> MaterialTheme.colorScheme.error
        diagnostics.rootAccess.isGranted -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.error
    }

private fun RootKeepAliveUiState.guidanceText(): String =
    when {
        enabled ->
            "已写入 /data/adb/service.d 守护脚本并应用 Doze/AppOps/OOM 策略，支持开机自启与被杀拉活；手动关闭转发守护时将同步关闭。"
        diagnostics.rootAccess.isGranted ->
            "开启后将自动配置 Doze 与 AppOps 白名单、提升进程 OOM 优先级，并在 /data/adb/service.d 安装开机与拉活守护脚本。"
        else ->
            "需先在 KernelSU 管理器「超级用户」中为 RenKei 授权（可在「权限」页快捷跳转并检测），再开启 Root 保活。"
    }

private fun KeepAliveDiagnostics.summaryLines(): List<String> =
    buildList {
        add("Root 提供者：${rootAccess.providerLabel()}")
        val watchdog =
            when {
                watchdogRunning && watchdogPid != null -> "已安装 · 运行中 (PID $watchdogPid)"
                watchdogRunning -> "已安装 · 运行中"
                scriptInstalled -> "已安装 · 未运行"
                else -> "未安装"
            }
        add("KSU 守护脚本：$watchdog")
        val policyParts =
            buildList {
                add(if (dozeWhitelisted) "Doze 白名单已生效" else "Doze 白名单未生效")
                oomScoreAdj?.let { add("oom_score_adj=$it") }
                standbyBucket?.let { add("bucket=$it") }
            }
        add("系统策略：${policyParts.joinToString(" · ")}")
        lastHeartbeatEpochSeconds?.let { heartbeat ->
            val formattedTime = DateFormat.getTimeInstance().format(Date(heartbeat * MILLIS_PER_SECOND))
            add("守护心跳：$formattedTime · 累计拉活 $reviveCount 次")
        }
    }

private fun RootAccessInfo.providerLabel(): String {
    val name =
        when (provider) {
            RootProvider.KERNEL_SU -> "KernelSU"
            RootProvider.OTHER_SU -> "Root (su)"
            RootProvider.NONE -> "未授权"
        }
    return version.takeIf(String::isNotBlank)?.let { "$name ($it)" } ?: name
}

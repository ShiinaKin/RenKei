@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.root.KeepAliveDiagnostics
import io.sakurasou.renkei.root.RootAccessInfo
import io.sakurasou.renkei.root.RootAccessState
import io.sakurasou.renkei.root.RootProvider
import io.sakurasou.renkei.ui.viewmodel.RootKeepAliveUiState
import java.text.DateFormat
import java.util.Date
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val MILLIS_PER_SECOND = 1_000L

@Composable
fun RootKeepAliveSection(
    state: RootKeepAliveUiState,
    onToggle: (Boolean) -> Unit,
    onReapply: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        SwitchPreference(
            title = "KSU Root 保活",
            summary = state.guidanceText(),
            checked = state.enabled,
            enabled = !state.isBusy,
            onCheckedChange = onToggle,
        )
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "状态：${state.statusBadgeText()}",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = state.statusBadgeColor(),
            )
            KeepAliveDiagnosticsSummary(diagnostics = state.diagnostics)
            if (!state.enabled && (state.diagnostics.scriptInstalled || state.diagnostics.watchdogRunning)) {
                TextButton(
                    text = "重试清理",
                    enabled = !state.isBusy,
                    onClick = { onToggle(false) },
                )
            }
            state.message?.let { feedback ->
                Text(
                    text = feedback,
                    style = MiuixTheme.textStyles.footnote1,
                    color =
                        if (state.isError) {
                            MiuixTheme.colorScheme.error
                        } else {
                            MiuixTheme.colorScheme.primary
                        },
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
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (enabled) {
            TextButton(
                text = if (isBusy) "处理中…" else "重新应用策略",
                onClick = onReapply,
                enabled = !isBusy,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
        TextButton(
            text = if (isBusy) "检测中…" else "刷新诊断",
            onClick = onRefresh,
            enabled = !isBusy,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun KeepAliveDiagnosticsSummary(diagnostics: KeepAliveDiagnostics) {
    val root = diagnostics.rootAccess
    if (root.state == RootAccessState.CHECKING) {
        Text(
            text = "正在检测 KernelSU Root 环境…",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        return
    }
    if (!root.isGranted) return

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        diagnostics.summaryLines().forEach { line ->
            Text(
                text = line,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

private fun RootKeepAliveUiState.statusBadgeText(): String =
    when {
        isBusy -> "正在应用 Root 配置…"
        !enabled && (diagnostics.scriptInstalled || diagnostics.watchdogRunning) -> "已请求关闭，清理尚未完成"
        enabled && diagnostics.watchdogRunning && diagnostics.daemonServiceRunning -> "守护运行中"
        enabled && !diagnostics.rootAccess.isGranted -> "已开启，等待 Root 授权"
        enabled -> "已开启，等待守护拉起"
        diagnostics.rootAccess.state == RootAccessState.CHECKING -> "检测 Root 状态中…"
        diagnostics.rootAccess.isGranted -> "Root 已就绪，未开启保活"
        else -> "未检测到 Root 授权"
    }

@Composable
private fun RootKeepAliveUiState.statusBadgeColor() =
    when {
        isBusy || diagnostics.rootAccess.state == RootAccessState.CHECKING ->
            MiuixTheme.colorScheme.onSurfaceVariantSummary
        !enabled && (diagnostics.scriptInstalled || diagnostics.watchdogRunning) -> MiuixTheme.colorScheme.error
        enabled && diagnostics.watchdogRunning && diagnostics.daemonServiceRunning -> MiuixTheme.colorScheme.primary
        enabled -> MiuixTheme.colorScheme.error
        diagnostics.rootAccess.isGranted -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        else -> MiuixTheme.colorScheme.error
    }

private fun RootKeepAliveUiState.guidanceText(): String =
    when {
        enabled ->
            "已请求开启，实际运行状态请查看下方诊断。关闭转发守护时会同时请求清理。"
        diagnostics.rootAccess.isGranted ->
            "通过 KernelSU 写入开机与被杀拉活守护脚本，并豁免 Doze 限制与 LMK 查杀。"
        else ->
            "需先在 KernelSU「超级用户」中为 RenKei 授权（可在「权限」页快捷跳转）。"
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
        add(if (daemonServiceRunning) "前台服务：运行中" else "前台服务：未运行")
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

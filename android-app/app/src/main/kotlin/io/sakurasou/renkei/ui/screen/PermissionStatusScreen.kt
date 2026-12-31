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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.permission.AppPermission
import io.sakurasou.renkei.permission.PermissionStatus
import io.sakurasou.renkei.root.RootAccessInfo
import io.sakurasou.renkei.root.RootAccessState
import io.sakurasou.renkei.root.RootProvider
import io.sakurasou.renkei.ui.component.PermissionCard
import io.sakurasou.renkei.ui.theme.RenKeiTheme

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun PermissionStatusScreen(
    uiState: PermissionUiState,
    onAction: (PermissionAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasMissingPermission = uiState.permissions.any { !it.granted }

    Scaffold(modifier = modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
                    .fillMaxSize(),
        ) {
            Text(
                "这里集中准备短信转发、来电通知与 KernelSU Root 保活所需的权限。所有申请都由你主动触发。",
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(8.dp))
            PermissionRequirements(
                uiState = uiState,
                onAction = onAction,
            )

            if (hasMissingPermission) {
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { onAction(PermissionAction.RequestAllPermissions) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("申请所有缺少的运行时权限")
                }
                OutlinedButton(
                    onClick = { onAction(PermissionAction.OpenAppSettings) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("打开应用权限设置")
                }
            }
        }
    }
}

@Composable
private fun PermissionRequirements(
    uiState: PermissionUiState,
    onAction: (PermissionAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        uiState.permissions.forEach { status ->
            PermissionCard(
                label = "${status.permission.stage} · ${status.permission.title}",
                description = status.permission.description,
                granted = status.granted,
                actionLabel = "申请此权限",
                onAction = { onAction(PermissionAction.RequestPermission(status.permission)) },
            )
        }

        PermissionCard(
            label = "来电通知 · 来电识别角色",
            description = "允许系统在电话响铃前唤醒 RenKei。它不是普通权限，需要在单独的系统页面中确认。",
            granted = uiState.callScreeningRoleGranted,
            statusWhenMissing = if (uiState.callScreeningRoleAvailable) "未启用" else "设备不支持",
            actionLabel = "设置为来电识别应用",
            actionEnabled = uiState.callScreeningRoleAvailable,
            onAction = { onAction(PermissionAction.RequestCallScreeningRole) },
        )

        KsuRootPermissionCard(
            rootAccess = uiState.rootAccess,
            isChecking = uiState.isCheckingRoot,
            onAction = onAction,
        )

        PermissionCard(
            label = "后端连接 · 网络访问",
            description = "INTERNET 与网络状态权限属于安装时权限，无需系统弹窗。",
            granted = true,
            statusWhenGranted = "已具备",
        )
    }
}

@Composable
private fun KsuRootPermissionCard(
    rootAccess: RootAccessInfo,
    isChecking: Boolean,
    onAction: (PermissionAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("后台保活 · KernelSU Root", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = rootAccess.statusLabel(isChecking),
                    color = rootAccess.statusColor(isChecking),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = rootAccess.descriptionText(isChecking),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (!rootAccess.isGranted) {
                Spacer(Modifier.height(12.dp))
                KsuRootCardActions(
                    hasKsuManager = rootAccess.installedKsuManagerPackage != null,
                    isChecking = isChecking,
                    onAction = onAction,
                )
            }
        }
    }
}

@Composable
private fun KsuRootCardActions(
    hasKsuManager: Boolean,
    isChecking: Boolean,
    onAction: (PermissionAction) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hasKsuManager) {
            Button(
                onClick = { onAction(PermissionAction.OpenKsuManager) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("打开 KernelSU 授权")
            }
        }
        OutlinedButton(
            onClick = { onAction(PermissionAction.CheckRootAccess) },
            enabled = !isChecking,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (isChecking) "正在检测 Root…" else "重新检测 Root 权限")
        }
    }
}

private fun RootAccessInfo.statusLabel(isChecking: Boolean): String =
    when {
        isChecking || state == RootAccessState.CHECKING -> "检测中…"
        isGranted && provider == RootProvider.KERNEL_SU -> "已授权 (KSU)"
        isGranted -> "已授权 (Root)"
        state == RootAccessState.TIMEOUT -> "检测超时"
        else -> "未授权"
    }

@Composable
private fun RootAccessInfo.statusColor(isChecking: Boolean) =
    when {
        isChecking || state == RootAccessState.CHECKING -> MaterialTheme.colorScheme.secondary
        isGranted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.error
    }

private fun RootAccessInfo.descriptionText(isChecking: Boolean): String =
    when {
        isChecking || state == RootAccessState.CHECKING ->
            "正在通过 su 检测 KernelSU 超级用户授权状态…"
        isGranted && provider == RootProvider.KERNEL_SU -> {
            val ver = version.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()
            "已通过 KernelSU$ver 获取 Root 权限，可在主页「转发守护」卡片中开启 KSU Root 保活。"
        }
        isGranted -> {
            val ver = version.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()
            "已获取 Root 权限$ver。未检测到 ksud，但仍支持通过 su 与 /data/adb/service.d 启用后台保活。"
        }
        state == RootAccessState.TIMEOUT ->
            "执行 su 超时。请打开 KernelSU 管理器确认授权状态后，返回点击重新检测。"
        installedKsuManagerPackage != null ->
            "KernelSU 默认对未授权应用隐藏 su 且不会弹窗。请先点击「打开 KernelSU 授权」，在「超级用户」中开启 RenKei 后返回。"
        else ->
            "未获取到 Root 权限。若设备已刷入 KernelSU，请在 KernelSU 管理器的「超级用户」中为 RenKei 开启权限后再重新检测。"
    }

@Preview(showBackground = true)
@Composable
private fun PermissionStatusScreenPreview() {
    RenKeiTheme {
        PermissionStatusScreen(
            uiState =
                PermissionUiState(
                    permissions =
                        AppPermission.entries.mapIndexed { index, permission ->
                            PermissionStatus(permission = permission, granted = index == 0)
                        },
                    callScreeningRoleGranted = false,
                    callScreeningRoleAvailable = true,
                    rootAccess =
                        RootAccessInfo(
                            state = RootAccessState.DENIED,
                            installedKsuManagerPackage = "me.weishu.kernelsu",
                        ),
                ),
            onAction = {},
        )
    }
}

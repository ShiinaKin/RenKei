@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.call.bridge.CallAudioCapabilities
import io.sakurasou.renkei.permission.AppPermission
import io.sakurasou.renkei.permission.PermissionStatus
import io.sakurasou.renkei.root.RootAccessInfo
import io.sakurasou.renkei.root.RootAccessState
import io.sakurasou.renkei.root.RootProvider
import io.sakurasou.renkei.ui.component.PermissionRow
import io.sakurasou.renkei.ui.theme.RenKeiTheme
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
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun PermissionStatusScreen(
    uiState: PermissionUiState,
    onAction: (PermissionAction) -> Unit,
    modifier: Modifier = Modifier,
    bottomBarPadding: Dp = 0.dp,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val hasMissingPermission = uiState.permissions.any { !it.granted }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = "权限管理",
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
                Text(
                    text = "这里集中管理短信转发、实时语音转发与 KernelSU Root 保活所需的权限，点击未授权条目即可申请。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                )
            }
            item {
                SmallTitle("运行时权限")
                RuntimePermissionsCard(
                    permissions = uiState.permissions,
                    hasMissingPermission = hasMissingPermission,
                    onAction = onAction,
                )
            }
            item {
                SmallTitle("系统角色、Root 与音频直注")
                SystemAndRootCard(uiState = uiState, onAction = onAction)
            }
        }
    }
}

@Composable
private fun RuntimePermissionsCard(
    permissions: List<PermissionStatus>,
    hasMissingPermission: Boolean,
    onAction: (PermissionAction) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        permissions.forEachIndexed { index, status ->
            if (index > 0) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            }
            PermissionRow(
                title = "${status.permission.stage} · ${status.permission.title}",
                summary = status.permission.description,
                granted = status.granted,
                onAction = { onAction(PermissionAction.RequestPermission(status.permission)) },
            )
        }
        if (hasMissingPermission) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = "一键申请缺少权限",
                    onClick = { onAction(PermissionAction.RequestAllPermissions) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                TextButton(
                    text = "系统设置",
                    onClick = { onAction(PermissionAction.OpenAppSettings) },
                )
            }
        }
    }
}

@Composable
private fun SystemAndRootCard(
    uiState: PermissionUiState,
    onAction: (PermissionAction) -> Unit,
) {
    val caps = uiState.callAudioCapabilities
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        PermissionRow(
            title = "来电通知 · 来电识别角色",
            summary = "允许系统在电话响铃前唤醒 RenKei。它不是普通权限，需要在系统页面确认。",
            granted = uiState.callScreeningRoleGranted,
            statusWhenMissing = if (uiState.callScreeningRoleAvailable) "未启用" else "不支持",
            actionEnabled = uiState.callScreeningRoleAvailable,
            onAction = { onAction(PermissionAction.RequestCallScreeningRole) },
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        KsuRootRow(
            rootAccess = uiState.rootAccess,
            isChecking = uiState.isCheckingRoot,
            onAction = onAction,
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        PermissionRow(
            title = "语音转发 · 特权音频直注 (KSU 模块)",
            summary = caps.privilegedSummary(),
            granted = caps.hasCaptureAudioOutput && caps.hasTelephonyTxDevice,
            statusWhenGranted = "直注就绪",
            statusWhenMissing = "免提兜底",
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        PermissionRow(
            title = "后端连接 · 网络访问",
            summary = "INTERNET 与网络状态权限属于安装时权限，无需系统弹窗。",
            granted = true,
            statusWhenGranted = "已具备",
        )
    }
}

@Composable
private fun KsuRootRow(
    rootAccess: RootAccessInfo,
    isChecking: Boolean,
    onAction: (PermissionAction) -> Unit,
) {
    val badgeColor =
        when {
            isChecking || rootAccess.state == RootAccessState.CHECKING ->
                MiuixTheme.colorScheme.onSurfaceVariantSummary
            rootAccess.isGranted -> MiuixTheme.colorScheme.primary
            else -> MiuixTheme.colorScheme.error
        }

    BasicComponent(
        title = "后台保活 · KernelSU Root",
        summary = rootAccess.descriptionText(isChecking),
        endActions = {
            Text(
                text = rootAccess.badgeText(isChecking),
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = badgeColor,
            )
        },
        bottomAction =
            if (!rootAccess.isGranted) {
                {
                    KsuRootActions(
                        installedKsuManagerPackage = rootAccess.installedKsuManagerPackage,
                        isChecking = isChecking,
                        onAction = onAction,
                    )
                }
            } else {
                null
            },
    )
}

@Composable
private fun KsuRootActions(
    installedKsuManagerPackage: String?,
    isChecking: Boolean,
    onAction: (PermissionAction) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (installedKsuManagerPackage != null) {
            TextButton(
                text = "打开 KernelSU 授权",
                onClick = { onAction(PermissionAction.OpenKsuManager) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
        TextButton(
            text = if (isChecking) "正在检测 Root…" else "重新检测 Root 权限",
            onClick = { onAction(PermissionAction.CheckRootAccess) },
            enabled = !isChecking,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun RootAccessInfo.badgeText(isChecking: Boolean): String =
    when {
        isChecking || state == RootAccessState.CHECKING -> "检测中…"
        isGranted && provider == RootProvider.KERNEL_SU -> "已授权 (KSU)"
        isGranted -> "已授权 (Root)"
        state == RootAccessState.TIMEOUT -> "检测超时"
        else -> "未授权"
    }

private fun RootAccessInfo.descriptionText(isChecking: Boolean): String =
    when {
        isChecking || state == RootAccessState.CHECKING ->
            "正在通过 su 检测 KernelSU 超级用户授权状态…"
        isGranted && provider == RootProvider.KERNEL_SU -> {
            val ver = version.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()
            "已通过 KernelSU$ver 获取 Root 权限，可在主页开启 KSU Root 保活。"
        }
        isGranted -> {
            val ver = version.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()
            "已获取 Root 权限$ver。未检测到 ksud，但仍支持通过 su 与 /data/adb/service.d 保活。"
        }
        state == RootAccessState.TIMEOUT ->
            "执行 su 超时，请打开 KernelSU 管理器确认授权后返回重试。"
        installedKsuManagerPackage != null ->
            "KernelSU 默认对未授权应用隐藏 su 且不弹窗，请先打开 KernelSU 为 RenKei 授权。"
        else ->
            "未获取到 Root 权限，请在 KernelSU「超级用户」中为 RenKei 开启权限后重新检测。"
    }

private fun CallAudioCapabilities.privilegedSummary(): String {
    val rx = if (hasCaptureAudioOutput) "CAPTURE_AUDIO_OUTPUT 已具备" else "未具备 CAPTURE_AUDIO_OUTPUT"
    val tx = if (hasTelephonyTxDevice) "HAL 支持 Telephony Tx" else "未检测到 Telephony Tx"
    val dtmf = if (hasControlInCallExperience) "原生带外 DTMF 已具备" else "未具备原生带外 DTMF"
    val tail =
        if (hasCaptureAudioOutput && hasTelephonyTxDevice) {
            "已解锁无外放纯软件双向直注。"
        } else {
            "未刷入 ksu-module 时自动使用免提声学回环。"
        }
    return "$rx · $tx · $dtmf\n$tail"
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

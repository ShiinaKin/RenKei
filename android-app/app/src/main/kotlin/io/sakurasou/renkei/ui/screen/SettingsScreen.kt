@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.screen

import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.sakurasou.renkei.ui.component.RegenerateKeyDialog
import io.sakurasou.renkei.ui.component.RegistrationDialog
import io.sakurasou.renkei.ui.theme.RenKeiTheme
import io.sakurasou.renkei.ui.viewmodel.SettingsUiState
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun SettingsScreen(
    uiState: SettingsUiState,
    onAction: (SettingsAction) -> Unit,
    modifier: Modifier = Modifier,
    bottomBarPadding: Dp = 0.dp,
) {
    var showRegenerateKeyDialog by rememberSaveable { mutableStateOf(false) }
    var showRegistrationDialog by rememberSaveable { mutableStateOf(false) }
    val currentOnAction by rememberUpdatedState(onAction)
    val context = LocalContext.current
    val machineID =
        remember(context) {
            Settings.Secure
                .getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                .orEmpty()
        }

    if (uiState.isLoading) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            InfiniteProgressIndicator()
        }
        return
    }

    LaunchedEffect(machineID, uiState.identifier) {
        if (machineID.isNotBlank() && machineID != uiState.identifier) {
            currentOnAction(SettingsAction.ChangeIdentifier(machineID))
        }
    }

    SettingsContent(
        uiState = uiState,
        machineID = machineID,
        bottomBarPadding = bottomBarPadding,
        onAction = onAction,
        onRequestRegistration = { showRegistrationDialog = true },
        onRequestRegenerate = { showRegenerateKeyDialog = true },
        modifier = modifier,
    )

    RegenerateKeyDialog(
        show = showRegenerateKeyDialog,
        onConfirm = {
            showRegenerateKeyDialog = false
            onAction(SettingsAction.RegenerateKeyPair)
        },
        onDismiss = { showRegenerateKeyDialog = false },
    )

    RegistrationDialog(
        show = showRegistrationDialog,
        onConfirm = { username, password ->
            showRegistrationDialog = false
            onAction(SettingsAction.Register(username, password))
        },
        onDismiss = { showRegistrationDialog = false },
    )
}

@Composable
@Suppress("LongParameterList")
private fun SettingsContent(
    uiState: SettingsUiState,
    machineID: String,
    bottomBarPadding: Dp,
    onAction: (SettingsAction) -> Unit,
    onRequestRegistration: () -> Unit,
    onRequestRegenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollBehavior = MiuixScrollBehavior()
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = "应用设置",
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
                SmallTitle("设备标识")
                Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    BasicComponent(
                        title = "ANDROID_ID",
                        summary = machineID.ifBlank { "不可用" },
                    )
                }
            }
            item {
                SmallTitle("服务器配置")
                ServerConfigCard(
                    uiState = uiState,
                    onAction = onAction,
                    onRequestRegistration = onRequestRegistration,
                )
            }
            item {
                SmallTitle("端到端加密")
                EncryptConfigCard(
                    uiState = uiState,
                    onRequestRegenerate = onRequestRegenerate,
                )
            }
            item {
                SmallTitle("加解密测试")
                CryptoTestCard(uiState = uiState, onAction = onAction)
            }
        }
    }
}

@Composable
private fun ServerConfigCard(
    uiState: SettingsUiState,
    onAction: (SettingsAction) -> Unit,
    onRequestRegistration: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TextField(
                value = uiState.serverAddress,
                onValueChange = { onAction(SettingsAction.ChangeServerAddress(it)) },
                modifier = Modifier.fillMaxWidth(),
                label = "服务器地址（例如 https://example.com）",
                enabled = !uiState.isServerOperationInProgress,
                singleLine = true,
            )
            uiState.serverAddressError?.let { error ->
                Text(text = error, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error)
            }
            TextField(
                value = uiState.serverPort,
                onValueChange = { onAction(SettingsAction.ChangeServerPort(it)) },
                modifier = Modifier.fillMaxWidth(),
                label = "端口",
                enabled = !uiState.isServerOperationInProgress,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
            )
            uiState.serverPortError?.let { error ->
                Text(text = error, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.error)
            }
            Text(
                text = "状态：${uiState.registrationStatusText()}",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (uiState.hasRegistration && !uiState.isDirty) {
                    TextButton(
                        text = if (uiState.isTestingServer) "测试中…" else "测试连接",
                        onClick = { onAction(SettingsAction.TestServer) },
                        enabled = !uiState.isServerOperationInProgress,
                        modifier = Modifier.weight(1f),
                    )
                }
                TextButton(
                    text = if (uiState.isRegistering) "注册中…" else "注册设备",
                    onClick = onRequestRegistration,
                    enabled = !uiState.isServerOperationInProgress,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

@Composable
private fun EncryptConfigCard(
    uiState: SettingsUiState,
    onRequestRegenerate: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text =
                    if (uiState.hasKeyPair) {
                        "私钥已安全保存在 Android Keystore 中，不可导出。"
                    } else {
                        "尚未生成密钥对。"
                    },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            TextField(
                value = uiState.publicKey,
                onValueChange = {},
                modifier = Modifier.fillMaxWidth(),
                label = "公钥（Base64）",
                readOnly = true,
                minLines = 3,
                maxLines = 5,
            )
            TextButton(
                text = if (uiState.isCryptoBusy) "处理中…" else "重新生成密钥",
                onClick = onRequestRegenerate,
                enabled = !uiState.isServerOperationInProgress,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun CryptoTestCard(
    uiState: SettingsUiState,
    onAction: (SettingsAction) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "加密后可直接点击解密验证，也可以粘贴 Base64 密文后解密。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            TextField(
                value = uiState.testContent,
                onValueChange = { onAction(SettingsAction.ChangeTestContent(it)) },
                modifier = Modifier.fillMaxWidth(),
                label = "待测试内容",
                enabled = !uiState.isCryptoBusy,
                minLines = 2,
                maxLines = 4,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = "加密",
                    onClick = { onAction(SettingsAction.EncryptTestContent) },
                    enabled = uiState.hasKeyPair && !uiState.isCryptoBusy,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                TextButton(
                    text = "解密",
                    onClick = { onAction(SettingsAction.DecryptTestContent) },
                    enabled = uiState.hasKeyPair && !uiState.isCryptoBusy,
                    modifier = Modifier.weight(1f),
                )
            }
            TextField(
                value = uiState.testResult.ifEmpty { "暂无结果" },
                onValueChange = {},
                modifier = Modifier.fillMaxWidth(),
                label = "结果",
                readOnly = true,
                minLines = 2,
                maxLines = 5,
            )
        }
    }
}

private val SettingsUiState.isServerOperationInProgress: Boolean
    get() = isRegistering || isTestingServer || isCryptoBusy

private fun SettingsUiState.registrationStatusText(): String =
    when {
        isRegistering -> "注册中…"
        isTestingServer -> "测试中…"
        isCryptoBusy && hasRegistration -> "正在同步公钥…"
        hasRegistration && !isPublicKeySynchronized -> "公钥同步失败"
        hasRegistration && isDirty -> "配置已修改，待重新注册"
        hasRegistration -> "已注册"
        else -> "未注册"
    }

@Preview(showBackground = true)
@Composable
@Suppress("UnusedPrivateFunction")
private fun SettingsScreenPreview() {
    RenKeiTheme {
        SettingsScreen(
            uiState =
                SettingsUiState(
                    isLoading = false,
                    serverAddress = "https://example.com",
                    serverPort = "443",
                    identifier = "my-phone",
                    hasKeyPair = true,
                    publicKey = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8A...",
                ),
            onAction = {},
        )
    }
}

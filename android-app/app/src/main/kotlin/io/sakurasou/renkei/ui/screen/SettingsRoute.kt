@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.sakurasou.renkei.ui.component.AppMessageDialog
import io.sakurasou.renkei.ui.viewmodel.SettingsViewModel

@Composable
fun SettingsRoute(
    bottomBarPadding: Dp = 0.dp,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var lastMessage by remember { mutableStateOf("") }
    var lastIsError by remember { mutableStateOf(false) }

    uiState.message?.let { activeMessage ->
        lastMessage = activeMessage
        lastIsError = uiState.isMessageError
    }

    SettingsScreen(
        uiState = uiState,
        onAction = viewModel::onAction,
        bottomBarPadding = bottomBarPadding,
    )

    AppMessageDialog(
        show = uiState.message != null,
        message = lastMessage,
        isError = lastIsError,
        onDismiss = { viewModel.onAction(SettingsAction.DismissMessage) },
    )
}

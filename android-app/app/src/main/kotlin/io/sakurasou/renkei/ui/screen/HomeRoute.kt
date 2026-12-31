@file:Suppress("ktlint:standard:function-naming", "FunctionNaming")

package io.sakurasou.renkei.ui.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.sakurasou.renkei.consumer.DaemonService
import io.sakurasou.renkei.ui.viewmodel.HomeViewModel

@Composable
fun HomeRoute(viewModel: HomeViewModel = hiltViewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val serviceState by DaemonService.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.refreshKeepAliveDiagnostics()
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    HomeScreen(
        uiState = uiState,
        serviceState = serviceState,
        onAction = { action ->
            when (action) {
                is HomeAction.SetServiceEnabled -> viewModel.setServiceEnabled(action.enabled)
                is HomeAction.SetRootKeepAliveEnabled -> viewModel.setRootKeepAliveEnabled(action.enabled)
                HomeAction.ReapplyRootKeepAlive -> viewModel.reapplyRootKeepAlive()
                HomeAction.RefreshKeepAliveDiagnostics -> viewModel.refreshKeepAliveDiagnostics()
                HomeAction.SendSimulatedNotification -> viewModel.sendSimulatedNotification()
            }
        },
    )
}

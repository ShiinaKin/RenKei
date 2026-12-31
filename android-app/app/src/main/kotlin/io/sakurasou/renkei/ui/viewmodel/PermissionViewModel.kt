package io.sakurasou.renkei.ui.viewmodel

import android.app.role.RoleManager
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.sakurasou.renkei.call.bridge.CallAudioCapabilities
import io.sakurasou.renkei.call.bridge.CallAudioCapabilityInspector
import io.sakurasou.renkei.permission.PermissionStatus
import io.sakurasou.renkei.permission.permissionStatuses
import io.sakurasou.renkei.root.KsuKeepAliveManager
import io.sakurasou.renkei.ui.screen.PermissionUiState
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class PermissionViewModel
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val ksuKeepAliveManager: KsuKeepAliveManager,
    private val callAudioCapabilityInspector: CallAudioCapabilityInspector,
) : ViewModel() {
    private val roleManager = context.getSystemService(RoleManager::class.java)
    private val systemPermissions = MutableStateFlow(readSystemPermissions())

    val uiState: StateFlow<PermissionUiState> =
        combine(
            systemPermissions,
            ksuKeepAliveManager.diagnostics,
            ksuKeepAliveManager.isBusy,
        ) { system, diagnostics, isBusy ->
            PermissionUiState(
                permissions = system.permissions,
                callScreeningRoleGranted = system.callScreeningRoleGranted,
                callScreeningRoleAvailable = system.callScreeningRoleAvailable,
                rootAccess = diagnostics.rootAccess,
                isCheckingRoot = isBusy,
                callAudioCapabilities = system.callAudioCapabilities,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue =
                PermissionUiState(
                    permissions = systemPermissions.value.permissions,
                    callScreeningRoleGranted = systemPermissions.value.callScreeningRoleGranted,
                    callScreeningRoleAvailable = systemPermissions.value.callScreeningRoleAvailable,
                    callAudioCapabilities = systemPermissions.value.callAudioCapabilities,
                ),
        )

    init {
        checkRootAccess()
    }

    fun refresh() {
        systemPermissions.value = readSystemPermissions()
        checkRootAccess()
    }

    fun checkRootAccess() {
        viewModelScope.launch {
            ksuKeepAliveManager.checkRootAccess()
        }
    }

    private fun readSystemPermissions(): SystemPermissionSnapshot =
        SystemPermissionSnapshot(
            permissions = permissionStatuses(context),
            callScreeningRoleGranted = roleManager.isRoleHeld(RoleManager.ROLE_CALL_SCREENING),
            callScreeningRoleAvailable = roleManager.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING),
            callAudioCapabilities = callAudioCapabilityInspector.inspect(),
        )

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

private data class SystemPermissionSnapshot(
    val permissions: List<PermissionStatus>,
    val callScreeningRoleGranted: Boolean,
    val callScreeningRoleAvailable: Boolean,
    val callAudioCapabilities: CallAudioCapabilities,
)

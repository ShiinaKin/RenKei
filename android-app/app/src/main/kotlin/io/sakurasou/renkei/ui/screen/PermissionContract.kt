package io.sakurasou.renkei.ui.screen

import io.sakurasou.renkei.permission.AppPermission
import io.sakurasou.renkei.permission.PermissionStatus
import io.sakurasou.renkei.root.RootAccessInfo

data class PermissionUiState(
    val permissions: List<PermissionStatus> = emptyList(),
    val callScreeningRoleGranted: Boolean = false,
    val callScreeningRoleAvailable: Boolean = false,
    val rootAccess: RootAccessInfo = RootAccessInfo(),
    val isCheckingRoot: Boolean = false,
)

sealed interface PermissionAction {
    data class RequestPermission(
        val permission: AppPermission,
    ) : PermissionAction

    data object RequestAllPermissions : PermissionAction

    data object RequestCallScreeningRole : PermissionAction

    data object CheckRootAccess : PermissionAction

    data object OpenKsuManager : PermissionAction

    data object OpenAppSettings : PermissionAction
}

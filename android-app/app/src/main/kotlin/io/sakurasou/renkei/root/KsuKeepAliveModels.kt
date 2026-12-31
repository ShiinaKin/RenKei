package io.sakurasou.renkei.root

enum class RootProvider {
    NONE,
    KERNEL_SU,
    OTHER_SU,
}

enum class RootAccessState {
    CHECKING,
    GRANTED,
    DENIED,
    TIMEOUT,
}

data class RootAccessInfo(
    val state: RootAccessState = RootAccessState.CHECKING,
    val provider: RootProvider = RootProvider.NONE,
    val version: String = "",
    val installedKsuManagerPackage: String? = null,
    val errorDetail: String? = null,
) {
    val isGranted: Boolean
        get() = state == RootAccessState.GRANTED
}

data class KeepAliveDiagnostics(
    val rootAccess: RootAccessInfo = RootAccessInfo(),
    val scriptInstalled: Boolean = false,
    val scriptVersion: Int? = null,
    val watchdogRunning: Boolean = false,
    val watchdogPid: Int? = null,
    val dozeWhitelisted: Boolean = false,
    val standbyBucket: String? = null,
    val appPid: Int? = null,
    val oomScoreAdj: Int? = null,
    val daemonServiceRunning: Boolean = false,
    val reviveCount: Int = 0,
    val lastHeartbeatEpochSeconds: Long? = null,
)

data class KeepAliveOperationResult(
    val success: Boolean,
    val message: String,
    val diagnostics: KeepAliveDiagnostics,
)

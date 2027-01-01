package io.sakurasou.renkei.root

import android.content.ComponentName
import android.content.Context
import android.os.Process
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.sakurasou.renkei.consumer.DaemonService
import io.sakurasou.renkei.data.SettingsRepository
import io.sakurasou.renkei.module.IoDispatcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface KeepAliveEnvironment {
    val packageName: String
    val daemonServiceComponent: String

    fun currentPid(): Int

    fun findInstalledKsuManagerPackage(): String?

    fun areNotificationsAllowed(): Boolean

    fun startDaemonService()
}

interface KeepAlivePreferenceStore {
    val rootKeepAliveEnabled: Flow<Boolean>

    suspend fun setRootKeepAliveEnabled(enabled: Boolean)
}

@Singleton
class AndroidKeepAliveEnvironment
@Inject
constructor(
    @ApplicationContext private val context: Context,
) : KeepAliveEnvironment {
    override val packageName: String
        get() = context.packageName

    override val daemonServiceComponent: String
        get() = ComponentName(context, DaemonService::class.java).flattenToShortString()

    override fun currentPid(): Int = Process.myPid()

    override fun findInstalledKsuManagerPackage(): String? =
        KsuKeepAliveScripts.KNOWN_KSU_MANAGER_PACKAGES.firstOrNull { candidate ->
            context.packageManager.getLaunchIntentForPackage(candidate) != null
        }

    override fun areNotificationsAllowed(): Boolean = DaemonService.areNotificationsAllowed(context)

    override fun startDaemonService() {
        DaemonService.setEnabled(context, true)
    }
}

@Singleton
class SettingsKeepAlivePreferenceStore
@Inject
constructor(
    private val settingsRepository: SettingsRepository,
) : KeepAlivePreferenceStore {
    override val rootKeepAliveEnabled: Flow<Boolean> =
        settingsRepository.settings.map { it.rootKeepAliveEnabled }

    override suspend fun setRootKeepAliveEnabled(enabled: Boolean) {
        settingsRepository.setRootKeepAliveEnabled(enabled)
    }
}

@Singleton
class KsuKeepAliveManager
@Inject
constructor(
    private val rootShell: RootShell,
    private val environment: KeepAliveEnvironment,
    private val preferenceStore: KeepAlivePreferenceStore,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val operationMutex = Mutex()

    private val _diagnostics = MutableStateFlow(KeepAliveDiagnostics())
    val diagnostics: StateFlow<KeepAliveDiagnostics> = _diagnostics.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    val isEnabled: Flow<Boolean> = preferenceStore.rootKeepAliveEnabled

    suspend fun checkRootAccess(): RootAccessInfo =
        operationMutex.withLock {
            _isBusy.whileBusy {
                val installedManager = environment.findInstalledKsuManagerPackage()
                val probe = rootShell.execute(KsuKeepAliveScripts.buildProbeRootScript())
                val rootInfo = KsuKeepAliveScripts.parseRootAccessInfo(probe, installedManager)
                _diagnostics.value = _diagnostics.value.copy(rootAccess = rootInfo)
                rootInfo
            }
        }

    suspend fun refreshDiagnostics(): KeepAliveDiagnostics =
        operationMutex.withLock {
            _isBusy.whileBusy {
                inspectDiagnosticsInternal()
            }
        }

    suspend fun enable(): KeepAliveOperationResult =
        operationMutex.withLock {
            _isBusy.whileBusy {
                enableInternal(reapplying = false)
            }
        }

    suspend fun reapply(): KeepAliveOperationResult =
        operationMutex.withLock {
            if (!preferenceStore.rootKeepAliveEnabled.first()) {
                return KeepAliveOperationResult(false, "保活已关闭，已取消操作", diagnostics.value)
            }
            _isBusy.whileBusy {
                enableInternal(reapplying = true)
            }
        }

    suspend fun disable(): KeepAliveOperationResult =
        operationMutex.withLock { disableLocked() }

    suspend fun disableIfEnabled(): KeepAliveOperationResult? =
        operationMutex.withLock {
            if (!preferenceStore.rootKeepAliveEnabled.first()) return@withLock null
            disableLocked()
        }

    private suspend fun disableLocked(): KeepAliveOperationResult =
        _isBusy.whileBusy {
            preferenceStore.setRootKeepAliveEnabled(false)
            val result = rootShell.execute(KsuKeepAliveScripts.buildDisableKeepAliveScript())
            val latest = inspectDiagnosticsInternal()
            if (result.isSuccess && latest.isCleanlyDisabled()) {
                KeepAliveOperationResult(
                    success = true,
                    message = "已关闭 KSU Root 保活并移除守护脚本",
                    diagnostics = latest,
                )
            } else {
                KeepAliveOperationResult(
                    success = false,
                    message = "保活开关已关闭，未能确认守护脚本已清理，请刷新诊断并重试。",
                    diagnostics = latest,
                )
            }
        }

    suspend fun ensureActiveIfEnabled() {
        operationMutex.withLock {
            if (!preferenceStore.rootKeepAliveEnabled.first()) return
            _isBusy.whileBusy {
                val current = inspectDiagnosticsInternal()
                if (current.needsReapply()) {
                    enableInternal(reapplying = true)
                }
            }
        }
    }

    fun disableAsyncOnDaemonStopped() {
        scope.launch {
            runCatching { disableIfEnabled() }
                .onFailure { error -> Log.e(TAG, "Failed to disable Root keep-alive on daemon stop", error) }
        }
    }

    private suspend fun enableInternal(reapplying: Boolean): KeepAliveOperationResult {
        if (!environment.areNotificationsAllowed()) {
            return KeepAliveOperationResult(
                success = false,
                message = "请先授予通知权限并开启「转发守护」通知类别，再启用 Root 保活。",
                diagnostics = inspectDiagnosticsInternal(),
            )
        }
        val installedManager = environment.findInstalledKsuManagerPackage()
        val enableScript =
            KsuKeepAliveScripts.buildEnableKeepAliveScript(
                packageName = environment.packageName,
                componentName = environment.daemonServiceComponent,
                currentPid = environment.currentPid(),
            )
        val result = rootShell.execute(enableScript)
        return if (!result.isSuccess) {
            KeepAliveOperationResult(
                success = false,
                message = rootFailureMessage(result, installedManager),
                diagnostics = inspectDiagnosticsInternal(),
            )
        } else {
            preferenceStore.setRootKeepAliveEnabled(true)
            environment.startDaemonService()
            // Wait briefly for the detached watchdog to record its PID before inspecting.
            delay(WATCHDOG_SETTLE_DELAY_MILLIS)
            var latest = inspectDiagnosticsInternal()
            if (!latest.daemonServiceRunning) {
                rootShell.execute(
                    KsuKeepAliveScripts.buildStartDaemonViaRootScript(
                        packageName = environment.packageName,
                        componentName = environment.daemonServiceComponent,
                    ),
                )
                delay(WATCHDOG_SETTLE_DELAY_MILLIS)
                latest = inspectDiagnosticsInternal()
            }
            if (!latest.isHealthyActive()) {
                KeepAliveOperationResult(false, "已保存设置，但未确认守护正常运行，请检查诊断状态。", latest)
            } else {
                val actionText =
                    if (reapplying) {
                        "已重新应用 KSU Root 保活策略并刷新守护进程"
                    } else {
                        "已开启 KSU Root 保活并安装开机守护脚本"
                    }
                KeepAliveOperationResult(success = true, message = actionText, diagnostics = latest)
            }
        }
    }

    private suspend fun inspectDiagnosticsInternal(): KeepAliveDiagnostics {
        val installedManager = environment.findInstalledKsuManagerPackage()
        val script =
            KsuKeepAliveScripts.buildInspectDiagnosticsScript(
                packageName = environment.packageName,
                componentName = environment.daemonServiceComponent,
                currentPid = environment.currentPid(),
            )
        val result = rootShell.execute(script)
        val parsed = KsuKeepAliveScripts.parseDiagnostics(result, installedManager)
        _diagnostics.value = parsed
        return parsed
    }

    private companion object {
        const val TAG = "KsuKeepAliveManager"
        const val WATCHDOG_SETTLE_DELAY_MILLIS = 300L
    }
}

private suspend inline fun <T> MutableStateFlow<Boolean>.whileBusy(block: () -> T): T {
    value = true
    return try {
        block()
    } finally {
        value = false
    }
}

private fun KeepAliveDiagnostics.isCleanlyDisabled(): Boolean =
    rootAccess.isGranted && !scriptInstalled && !watchdogRunning

private fun KeepAliveDiagnostics.isHealthyActive(): Boolean =
    rootAccess.isGranted && scriptInstalled && watchdogRunning && daemonServiceRunning

private fun KeepAliveDiagnostics.needsReapply(): Boolean =
    rootAccess.isGranted &&
        (!scriptInstalled ||
            scriptVersion != KsuKeepAliveScripts.SCRIPT_VERSION ||
            !watchdogRunning ||
            !dozeWhitelisted ||
            oomScoreAdj != KsuKeepAliveScripts.TARGET_OOM_SCORE_ADJ)

private fun rootFailureMessage(
    result: RootCommandResult,
    installedManager: String?,
): String =
    when {
        result.timedOut -> "Root 命令执行超时，请检查 KernelSU 管理器状态后重试。"
        installedManager != null -> "未获得 KernelSU Root 授权，请在 KernelSU「超级用户」中为 RenKei 开启权限后重试。"
        result.stderr.isNotBlank() -> "Root 保活配置失败：${result.stderr}"
        else -> "未获取到 Root 权限，请在 KernelSU 中为 RenKei 授予超级用户权限。"
    }

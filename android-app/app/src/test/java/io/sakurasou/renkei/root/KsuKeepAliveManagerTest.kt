package io.sakurasou.renkei.root

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KsuKeepAliveManagerTest {
    @Test
    fun disabledStateRejectsDelayedReapply() = runBlocking {
        val shell = FakeRootShell(emptyList())
        val prefs = FakeKeepAlivePreferenceStore(initialEnabled = false)
        val manager = KsuKeepAliveManager(shell, FakeKeepAliveEnvironment(true), prefs, Dispatchers.Unconfined)
        assertFalse(manager.reapply().success)
        manager.ensureActiveIfEnabled()
        assertTrue(shell.executedScripts.isEmpty())
    }

    @Test
    fun residualWatchdogIsNotReportedAsClean() = runBlocking {
        val shell = FakeRootShell(listOf(RootCommandResult(0, "", ""), healthyDiagnosticsResult()))
        val prefs = FakeKeepAlivePreferenceStore(initialEnabled = true)
        val manager = KsuKeepAliveManager(shell, FakeKeepAliveEnvironment(true), prefs, Dispatchers.Unconfined)
        assertFalse(manager.disable().success)
        assertFalse(prefs.enabledFlow.value)
    }

    @Test
    fun enableSucceedsWhenNotificationsAndRootGranted() =
        runBlocking {
            val shell = FakeRootShell(
                listOf(
                    RootCommandResult(exitCode = 0, stdout = "", stderr = ""),
                    healthyDiagnosticsResult(),
                ),
            )
            val env = FakeKeepAliveEnvironment(notificationsAllowed = true)
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = false)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            val result = manager.enable()

            assertTrue(result.success)
            assertTrue(prefs.enabledFlow.value)
            assertEquals(1, env.startDaemonCalls)
            assertTrue(result.diagnostics.watchdogRunning)
            assertEquals(-900, result.diagnostics.oomScoreAdj)
            assertTrue(shell.executedScripts.first().contains(KsuKeepAliveScripts.SERVICE_D_SCRIPT_PATH))
        }

    @Test
    fun enableFallsBackToRootDaemonStartWhenServiceNotYetRunning() =
        runBlocking {
            val shell = FakeRootShell(
                listOf(
                    RootCommandResult(exitCode = 0, stdout = "", stderr = ""),
                    healthyDiagnosticsResult(daemonRunning = 0),
                    RootCommandResult(exitCode = 0, stdout = "", stderr = ""),
                    healthyDiagnosticsResult(daemonRunning = 1),
                ),
            )
            val env = FakeKeepAliveEnvironment(notificationsAllowed = true)
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = false)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            val result = manager.enable()

            assertTrue(result.success)
            assertTrue(result.diagnostics.daemonServiceRunning)
            assertEquals(4, shell.executedScripts.size)
            assertTrue(shell.executedScripts[2].contains("am start-foreground-service"))
        }

    @Test
    fun enableFailsWhenNotificationsDisabled() =
        runBlocking {
            val shell = FakeRootShell(listOf(healthyDiagnosticsResult()))
            val env = FakeKeepAliveEnvironment(notificationsAllowed = false)
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = false)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            val result = manager.enable()

            assertFalse(result.success)
            assertFalse(prefs.enabledFlow.value)
            assertEquals(0, env.startDaemonCalls)
            assertTrue(result.message.contains("通知"))
        }

    @Test
    fun enableFailsWhenRootDeniedWithoutPersistingEnabledState() =
        runBlocking {
            val denied = RootCommandResult(exitCode = 1, stdout = "", stderr = "NOT_ROOT")
            val shell = FakeRootShell(listOf(denied, denied))
            val env = FakeKeepAliveEnvironment(notificationsAllowed = true, ksuPackage = "me.weishu.kernelsu")
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = false)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            val result = manager.enable()

            assertFalse(result.success)
            assertFalse(prefs.enabledFlow.value)
            assertEquals(0, env.startDaemonCalls)
            assertTrue(result.message.contains("KernelSU"))
        }

    @Test
    fun disableClearsPreferenceAndRemovesScript() =
        runBlocking {
            val shell = FakeRootShell(
                listOf(
                    RootCommandResult(exitCode = 0, stdout = "", stderr = ""),
                    healthyDiagnosticsResult(scriptInstalled = 0, watchdogRunning = 0),
                ),
            )
            val env = FakeKeepAliveEnvironment(notificationsAllowed = true)
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = true)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            val result = manager.disable()

            assertTrue(result.success)
            assertFalse(prefs.enabledFlow.value)
            assertFalse(result.diagnostics.scriptInstalled)
            assertTrue(shell.executedScripts.first().contains("rm -f \"${KsuKeepAliveScripts.SERVICE_D_SCRIPT_PATH}\""))
        }

    @Test
    fun ensureActiveIfEnabledReappliesWhenWatchdogStopped() =
        runBlocking {
            val shell = FakeRootShell(
                listOf(
                    healthyDiagnosticsResult(watchdogRunning = 0),
                    RootCommandResult(exitCode = 0, stdout = "", stderr = ""),
                    healthyDiagnosticsResult(watchdogRunning = 1),
                ),
            )
            val env = FakeKeepAliveEnvironment(notificationsAllowed = true)
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = true)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            manager.ensureActiveIfEnabled()

            assertEquals(3, shell.executedScripts.size)
            assertTrue(manager.diagnostics.value.watchdogRunning)
        }

    @Test
    fun ensureActiveIfEnabledSkipsReapplyWhenAlreadyHealthy() =
        runBlocking {
            val shell = FakeRootShell(listOf(healthyDiagnosticsResult()))
            val env = FakeKeepAliveEnvironment(notificationsAllowed = true)
            val prefs = FakeKeepAlivePreferenceStore(initialEnabled = true)
            val manager = KsuKeepAliveManager(shell, env, prefs, Dispatchers.Unconfined)

            manager.ensureActiveIfEnabled()

            assertEquals(1, shell.executedScripts.size)
            assertEquals(0, env.startDaemonCalls)
        }

    private fun healthyDiagnosticsResult(
        scriptInstalled: Int = 1,
        watchdogRunning: Int = 1,
        daemonRunning: Int = 1,
    ): RootCommandResult =
        RootCommandResult(
            exitCode = 0,
            stdout =
                """
                UID=0
                KSU=1
                KSU_VER=ksud 1.0.5
                SCRIPT_INSTALLED=$scriptInstalled
                SCRIPT_VERSION=${KsuKeepAliveScripts.SCRIPT_VERSION}
                WATCHDOG_RUNNING=$watchdogRunning
                WATCHDOG_PID=3312
                DOZE_WHITELISTED=1
                STANDBY_BUCKET=10
                APP_PID=1234
                OOM_SCORE_ADJ=${KsuKeepAliveScripts.TARGET_OOM_SCORE_ADJ}
                DAEMON_RUNNING=$daemonRunning
                REVIVES=0
                LAST_TICK=1735660000
                """.trimIndent(),
            stderr = "",
        )
}

private class FakeRootShell(
    private val responses: List<RootCommandResult>,
) : RootShell {
    val executedScripts = mutableListOf<String>()
    private var index = 0

    override suspend fun execute(
        script: String,
        timeoutMillis: Long,
    ): RootCommandResult {
        executedScripts += script
        val current = responses.getOrElse(index) { responses.last() }
        index++
        return current
    }
}

private class FakeKeepAliveEnvironment(
    private val notificationsAllowed: Boolean,
    private val ksuPackage: String? = "me.weishu.kernelsu",
) : KeepAliveEnvironment {
    var startDaemonCalls: Int = 0

    override val packageName: String = "io.sakurasou.renkei"
    override val daemonServiceComponent: String = "io.sakurasou.renkei/.consumer.DaemonService"

    override fun currentPid(): Int = 1234

    override fun findInstalledKsuManagerPackage(): String? = ksuPackage

    override fun areNotificationsAllowed(): Boolean = notificationsAllowed

    override fun startDaemonService() {
        startDaemonCalls++
    }
}

private class FakeKeepAlivePreferenceStore(
    initialEnabled: Boolean,
) : KeepAlivePreferenceStore {
    val enabledFlow = MutableStateFlow(initialEnabled)
    override val rootKeepAliveEnabled: Flow<Boolean> = enabledFlow

    override suspend fun setRootKeepAliveEnabled(enabled: Boolean) {
        enabledFlow.value = enabled
    }
}

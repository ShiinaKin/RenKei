package io.sakurasou.renkei.root

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KsuKeepAliveScriptsTest {
    @Test
    fun parseRootAccessInfoRecognizesKernelSu() {
        val result =
            RootCommandResult(
                exitCode = 0,
                stdout =
                    """
                    UID=0
                    KSU=1
                    KSU_VER=ksud 1.0.5
                    """.trimIndent(),
                stderr = "",
            )

        val info = KsuKeepAliveScripts.parseRootAccessInfo(result, "me.weishu.kernelsu")

        assertEquals(RootAccessState.GRANTED, info.state)
        assertEquals(RootProvider.KERNEL_SU, info.provider)
        assertEquals("ksud 1.0.5", info.version)
        assertEquals("me.weishu.kernelsu", info.installedKsuManagerPackage)
        assertTrue(info.isGranted)
    }

    @Test
    fun parseRootAccessInfoRecognizesOtherSuProvider() {
        val result =
            RootCommandResult(
                exitCode = 0,
                stdout =
                    """
                    UID=0
                    KSU=0
                    SU_VER=28.0:MAGISKSU
                    """.trimIndent(),
                stderr = "",
            )

        val info = KsuKeepAliveScripts.parseRootAccessInfo(result, null)

        assertEquals(RootAccessState.GRANTED, info.state)
        assertEquals(RootProvider.OTHER_SU, info.provider)
        assertEquals("28.0:MAGISKSU", info.version)
    }

    @Test
    fun parseRootAccessInfoHandlesDeniedAndTimeout() {
        val denied =
            KsuKeepAliveScripts.parseRootAccessInfo(
                RootCommandResult(exitCode = 1, stdout = "UID=10234", stderr = "Permission denied"),
                "me.weishu.kernelsu",
            )
        assertEquals(RootAccessState.DENIED, denied.state)
        assertFalse(denied.isGranted)
        assertEquals("Permission denied", denied.errorDetail)

        val timedOut =
            KsuKeepAliveScripts.parseRootAccessInfo(
                RootCommandResult(exitCode = -2, stdout = "", stderr = "", timedOut = true),
                null,
            )
        assertEquals(RootAccessState.TIMEOUT, timedOut.state)
        assertFalse(timedOut.isGranted)
    }

    @Test
    fun parseDiagnosticsExtractsAllKeepAliveMetrics() {
        val result =
            RootCommandResult(
                exitCode = 0,
                stdout =
                    """
                    UID=0
                    KSU=1
                    KSU_VER=ksud 1.0.5
                    SCRIPT_INSTALLED=1
                    SCRIPT_VERSION=1
                    WATCHDOG_RUNNING=1
                    WATCHDOG_PID=4210
                    DOZE_WHITELISTED=1
                    STANDBY_BUCKET=10
                    APP_PID=9981
                    OOM_SCORE_ADJ=-900
                    DAEMON_RUNNING=1
                    REVIVES=3
                    LAST_TICK=1735660000
                    """.trimIndent(),
                stderr = "",
            )

        val diagnostics = KsuKeepAliveScripts.parseDiagnostics(result, "me.weishu.kernelsu")

        assertTrue(diagnostics.rootAccess.isGranted)
        assertEquals(RootProvider.KERNEL_SU, diagnostics.rootAccess.provider)
        assertTrue(diagnostics.scriptInstalled)
        assertEquals(1, diagnostics.scriptVersion)
        assertTrue(diagnostics.watchdogRunning)
        assertEquals(4210, diagnostics.watchdogPid)
        assertTrue(diagnostics.dozeWhitelisted)
        assertEquals("10", diagnostics.standbyBucket)
        assertEquals(9981, diagnostics.appPid)
        assertEquals(-900, diagnostics.oomScoreAdj)
        assertTrue(diagnostics.daemonServiceRunning)
        assertEquals(3, diagnostics.reviveCount)
        assertEquals(1735660000L, diagnostics.lastHeartbeatEpochSeconds)
    }

    @Test
    fun parseDiagnosticsReturnsEmptyMetricsWhenNotRoot() {
        val diagnostics =
            KsuKeepAliveScripts.parseDiagnostics(
                RootCommandResult(exitCode = -1, stdout = "", stderr = "Cannot run program \"su\""),
                null,
            )

        assertFalse(diagnostics.rootAccess.isGranted)
        assertFalse(diagnostics.scriptInstalled)
        assertFalse(diagnostics.watchdogRunning)
        assertNull(diagnostics.oomScoreAdj)
    }

    @Test
    fun buildWatchdogScriptContainsBootFbeGuardsAndKeepAlivePolicies() {
        val script =
            KsuKeepAliveScripts.buildWatchdogScript(
                packageName = "io.sakurasou.renkei",
                componentName = "io.sakurasou.renkei/.consumer.DaemonService",
            )

        assertTrue(script.startsWith("#!/system/bin/sh"))
        assertTrue(script.contains("--daemon"))
        assertTrue(script.contains("sys.boot_completed"))
        assertTrue(script.contains("sys.user.0.ce_available"))
        assertTrue(script.contains("dumpsys deviceidle whitelist"))
        assertTrue(script.contains("RUN_ANY_IN_BACKGROUND allow"))
        assertTrue(script.contains("oom_score_adj"))
        assertTrue(script.contains("am start-foreground-service --user 0 -n"))
        assertTrue(script.contains("SCRIPT_VERSION=${KsuKeepAliveScripts.SCRIPT_VERSION}"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildEnableKeepAliveScriptRejectsUnsafePackageName() {
        KsuKeepAliveScripts.buildEnableKeepAliveScript(
            packageName = "io.sakurasou.renkei; rm -rf /",
            componentName = "io.sakurasou.renkei/.consumer.DaemonService",
            currentPid = 1234,
        )
    }

    @Test
    fun generatedShellScriptsPassPosixSyntaxCheck() {
        val shBinary = File("/bin/sh")
        if (!shBinary.canExecute()) return

        val pkg = "io.sakurasou.renkei"
        val component = "io.sakurasou.renkei/.consumer.DaemonService"
        val scripts =
            mapOf(
                "probe" to KsuKeepAliveScripts.buildProbeRootScript(),
                "inspect" to KsuKeepAliveScripts.buildInspectDiagnosticsScript(pkg, component, 1234),
                "watchdog" to KsuKeepAliveScripts.buildWatchdogScript(pkg, component),
                "enable" to KsuKeepAliveScripts.buildEnableKeepAliveScript(pkg, component, 1234),
                "disable" to KsuKeepAliveScripts.buildDisableKeepAliveScript(),
                "startDaemon" to KsuKeepAliveScripts.buildStartDaemonViaRootScript(pkg, component),
            )

        scripts.forEach { (name, script) ->
            val process = ProcessBuilder(shBinary.absolutePath, "-n").start()
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(script)
                writer.newLine()
            }
            val stderr = process.errorStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            assertEquals("POSIX sh -n failed for $name: $stderr", 0, exitCode)
        }
    }
}

package io.sakurasou.renkei.root

object KsuKeepAliveScripts {
    const val SERVICE_D_DIR = "/data/adb/service.d"
    const val SERVICE_D_SCRIPT_PATH = "$SERVICE_D_DIR/renkei_keepalive.sh"
    const val STATE_DIR = "/data/adb/renkei"
    const val ENABLED_FILE = "$STATE_DIR/enabled"
    const val PID_FILE = "$STATE_DIR/watchdog.pid"
    const val STATUS_FILE = "$STATE_DIR/status"
    const val TARGET_OOM_SCORE_ADJ = -900
    const val CHECK_INTERVAL_SECONDS = 30
    const val POLICY_REFRESH_TICKS = 20
    const val SCRIPT_VERSION = 1

    val KNOWN_KSU_MANAGER_PACKAGES: List<String> =
        listOf(
            "me.weishu.kernelsu",
            "com.rifsxd.ksunext",
            "com.sukisu.ultra",
        )

    private val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9._]+$")
    private val SAFE_COMPONENT_REGEX = Regex("^[A-Za-z0-9._/$]+$")
    private const val SCRIPT_EOF_MARKER = "RENKEI_KSU_KEEPALIVE_SCRIPT_EOF"

    fun buildProbeRootScript(): String =
        """
        UID=${'$'}(id -u 2>/dev/null)
        echo "UID=${'$'}UID"
        if [ -x /data/adb/ksud ]; then
          echo "KSU=1"
          echo "KSU_VER=${'$'}(/data/adb/ksud -V 2>/dev/null | head -n 1)"
        elif [ -d /data/adb/ksu ]; then
          echo "KSU=1"
          echo "KSU_VER=${'$'}(su -V 2>/dev/null | head -n 1)"
        else
          echo "KSU=0"
          echo "SU_VER=${'$'}(su -v 2>/dev/null | head -n 1)"
        fi
        """.trimIndent()

    fun buildInspectDiagnosticsScript(
        packageName: String,
        componentName: String,
        currentPid: Int,
    ): String {
        val pkg = requireSafeIdentifier(packageName, SAFE_PACKAGE_REGEX, "package name")
        val component = requireSafeIdentifier(componentName, SAFE_COMPONENT_REGEX, "component name")
        return listOf(
            buildProbeRootScript(),
            KsuKeepAliveScriptTemplates.inspectWatchdogSnippet(),
            KsuKeepAliveScriptTemplates.inspectProcessAndPolicySnippet(pkg, component, currentPid),
        ).joinToString("\n")
    }

    fun buildWatchdogScript(
        packageName: String,
        componentName: String,
    ): String {
        val pkg = requireSafeIdentifier(packageName, SAFE_PACKAGE_REGEX, "package name")
        val component = requireSafeIdentifier(componentName, SAFE_COMPONENT_REGEX, "component name")
        return listOf(
            KsuKeepAliveScriptTemplates.watchdogHeaderAndBootstrap(pkg, component),
            KsuKeepAliveScriptTemplates.watchdogHelperFunctions(),
            KsuKeepAliveScriptTemplates.watchdogMainLoop(),
        ).joinToString("\n\n")
    }

    fun buildEnableKeepAliveScript(
        packageName: String,
        componentName: String,
        currentPid: Int,
    ): String {
        val pkg = requireSafeIdentifier(packageName, SAFE_PACKAGE_REGEX, "package name")
        val component = requireSafeIdentifier(componentName, SAFE_COMPONENT_REGEX, "component name")
        val watchdogBody = buildWatchdogScript(pkg, component)
        check(!watchdogBody.contains(SCRIPT_EOF_MARKER)) { "Watchdog script contains reserved EOF marker" }
        val prepareAndOpenHeredoc =
            """
            if [ "${'$'}(id -u 2>/dev/null)" != "0" ]; then
              echo "NOT_ROOT" >&2
              exit 1
            fi
            mkdir -p "$SERVICE_D_DIR" "$STATE_DIR" || exit 1
            if [ -f "$PID_FILE" ]; then
              OLD_PID=${'$'}(cat "$PID_FILE" 2>/dev/null)
              if [ -n "${'$'}OLD_PID" ] && kill -0 "${'$'}OLD_PID" 2>/dev/null; then
                OLD_CMD=${'$'}(tr '\0' ' ' < "/proc/${'$'}OLD_PID/cmdline" 2>/dev/null)
                case "${'$'}OLD_CMD" in
                  *renkei_keepalive.sh*) kill "${'$'}OLD_PID" 2>/dev/null ;;
                esac
              fi
              rm -f "$PID_FILE"
            fi
            cat <<'$SCRIPT_EOF_MARKER' > "$SERVICE_D_SCRIPT_PATH.tmp"
            """.trimIndent()
        val closeHeredocAndApplyPolicies =
            """
            $SCRIPT_EOF_MARKER
            chmod 0755 "$SERVICE_D_SCRIPT_PATH.tmp" || exit 1
            mv -f "$SERVICE_D_SCRIPT_PATH.tmp" "$SERVICE_D_SCRIPT_PATH" || exit 1
            echo "1" > "$ENABLED_FILE" || exit 1
            dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1
            am set-standby-bucket "$pkg" active >/dev/null 2>&1
            cmd activity set-inactive "$pkg" false >/dev/null 2>&1
            cmd appops set "$pkg" RUN_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set "$pkg" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set "$pkg" WAKE_LOCK allow >/dev/null 2>&1
            cmd appops set "$pkg" START_FOREGROUND allow >/dev/null 2>&1
            cmd appops set "$pkg" BOOT_COMPLETED allow >/dev/null 2>&1
            cmd appops set "$pkg" AUTO_START allow >/dev/null 2>&1
            TARGET_PID="$currentPid"
            if [ -z "${'$'}TARGET_PID" ] || [ ! -w "/proc/${'$'}TARGET_PID/oom_score_adj" ]; then
              set -- ${'$'}(pidof "$pkg" 2>/dev/null)
              TARGET_PID="${'$'}1"
            fi
            if [ -n "${'$'}TARGET_PID" ] && [ -w "/proc/${'$'}TARGET_PID/oom_score_adj" ]; then
              echo "$TARGET_OOM_SCORE_ADJ" > "/proc/${'$'}TARGET_PID/oom_score_adj" 2>/dev/null
            fi
            /system/bin/sh "$SERVICE_D_SCRIPT_PATH"
            """.trimIndent()
        return listOf(prepareAndOpenHeredoc, watchdogBody, closeHeredocAndApplyPolicies).joinToString("\n")
    }

    fun buildDisableKeepAliveScript(): String =
        """
        if [ "${'$'}(id -u 2>/dev/null)" != "0" ]; then
          echo "NOT_ROOT" >&2
          exit 1
        fi
        rm -f "$ENABLED_FILE"
        if [ -f "$PID_FILE" ]; then
          OLD_PID=${'$'}(cat "$PID_FILE" 2>/dev/null)
          if [ -n "${'$'}OLD_PID" ] && kill -0 "${'$'}OLD_PID" 2>/dev/null; then
            OLD_CMD=${'$'}(tr '\0' ' ' < "/proc/${'$'}OLD_PID/cmdline" 2>/dev/null)
            case "${'$'}OLD_CMD" in
              *renkei_keepalive.sh*) kill "${'$'}OLD_PID" 2>/dev/null ;;
            esac
          fi
        fi
        rm -f "$SERVICE_D_SCRIPT_PATH" "$SERVICE_D_SCRIPT_PATH.tmp"
        rm -rf "$STATE_DIR"
        """.trimIndent()

    fun buildStartDaemonViaRootScript(
        packageName: String,
        componentName: String,
    ): String {
        val pkg = requireSafeIdentifier(packageName, SAFE_PACKAGE_REGEX, "package name")
        val component = requireSafeIdentifier(componentName, SAFE_COMPONENT_REGEX, "component name")
        return """
            if [ "${'$'}(id -u 2>/dev/null)" != "0" ]; then
              exit 1
            fi
            cmd activity set-inactive "$pkg" false >/dev/null 2>&1
            am start-foreground-service --user 0 -n "$component" >/dev/null 2>&1 || \
              am startservice --user 0 -n "$component" >/dev/null 2>&1
            """.trimIndent()
    }

    fun parseKeyValueOutput(stdout: String): Map<String, String> =
        stdout
            .lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) {
                    null
                } else {
                    line.substring(0, separator).trim() to line.substring(separator + 1).trim()
                }
            }.toMap()

    fun parseRootAccessInfo(
        result: RootCommandResult,
        installedKsuManagerPackage: String?,
    ): RootAccessInfo {
        val values = parseKeyValueOutput(result.stdout)
        return when {
            result.timedOut ->
                RootAccessInfo(
                    state = RootAccessState.TIMEOUT,
                    installedKsuManagerPackage = installedKsuManagerPackage,
                    errorDetail = "Root 权限检测超时",
                )
            !result.isSuccess || values["UID"] != "0" ->
                RootAccessInfo(
                    state = RootAccessState.DENIED,
                    installedKsuManagerPackage = installedKsuManagerPackage,
                    errorDetail = result.stderr.takeIf(String::isNotBlank),
                )
            else -> {
                val isKsu = values["KSU"] == "1"
                RootAccessInfo(
                    state = RootAccessState.GRANTED,
                    provider = if (isKsu) RootProvider.KERNEL_SU else RootProvider.OTHER_SU,
                    version = if (isKsu) values["KSU_VER"].orEmpty() else values["SU_VER"].orEmpty(),
                    installedKsuManagerPackage = installedKsuManagerPackage,
                )
            }
        }
    }

    fun parseDiagnostics(
        result: RootCommandResult,
        installedKsuManagerPackage: String?,
    ): KeepAliveDiagnostics {
        val rootAccess = parseRootAccessInfo(result, installedKsuManagerPackage)
        return if (!rootAccess.isGranted) {
            KeepAliveDiagnostics(rootAccess = rootAccess)
        } else {
            val values = parseKeyValueOutput(result.stdout)
            KeepAliveDiagnostics(
                rootAccess = rootAccess,
                scriptInstalled = values["SCRIPT_INSTALLED"] == "1",
                scriptVersion = values["SCRIPT_VERSION"]?.toIntOrNull(),
                watchdogRunning = values["WATCHDOG_RUNNING"] == "1",
                watchdogPid = values["WATCHDOG_PID"]?.toIntOrNull(),
                dozeWhitelisted = values["DOZE_WHITELISTED"] == "1",
                standbyBucket = values["STANDBY_BUCKET"]?.takeIf(String::isNotBlank),
                appPid = values["APP_PID"]?.toIntOrNull(),
                oomScoreAdj = values["OOM_SCORE_ADJ"]?.toIntOrNull(),
                daemonServiceRunning = values["DAEMON_RUNNING"] == "1",
                reviveCount = values["REVIVES"]?.toIntOrNull() ?: 0,
                lastHeartbeatEpochSeconds = values["LAST_TICK"]?.toLongOrNull(),
            )
        }
    }

    private fun requireSafeIdentifier(
        value: String,
        regex: Regex,
        label: String,
    ): String {
        require(regex.matches(value)) { "Invalid $label: $value" }
        return value
    }
}

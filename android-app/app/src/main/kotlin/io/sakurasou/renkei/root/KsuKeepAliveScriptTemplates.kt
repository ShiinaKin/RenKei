package io.sakurasou.renkei.root

internal object KsuKeepAliveScriptTemplates {
    fun inspectWatchdogSnippet(): String =
        """
        if [ "${'$'}UID" != "0" ]; then
          exit 0
        fi
        if [ -x "${KsuKeepAliveScripts.SERVICE_D_SCRIPT_PATH}" ]; then
          echo "SCRIPT_INSTALLED=1"
          VER_LINE=${'$'}(grep -m 1 '^SCRIPT_VERSION=' "${KsuKeepAliveScripts.SERVICE_D_SCRIPT_PATH}" 2>/dev/null)
          echo "SCRIPT_VERSION=${'$'}{VER_LINE#SCRIPT_VERSION=}"
        else
          echo "SCRIPT_INSTALLED=0"
          echo "SCRIPT_VERSION="
        fi
        WATCHDOG_RUNNING=0
        WATCHDOG_PID=""
        if [ -f "${KsuKeepAliveScripts.PID_FILE}" ]; then
          CANDIDATE_PID=${'$'}(cat "${KsuKeepAliveScripts.PID_FILE}" 2>/dev/null)
          if [ -n "${'$'}CANDIDATE_PID" ] && kill -0 "${'$'}CANDIDATE_PID" 2>/dev/null; then
            CMDLINE=${'$'}(tr '\0' ' ' < "/proc/${'$'}CANDIDATE_PID/cmdline" 2>/dev/null)
            case "${'$'}CMDLINE" in
              *renkei_keepalive.sh*)
                WATCHDOG_RUNNING=1
                WATCHDOG_PID="${'$'}CANDIDATE_PID"
                ;;
            esac
          fi
        fi
        echo "WATCHDOG_RUNNING=${'$'}WATCHDOG_RUNNING"
        echo "WATCHDOG_PID=${'$'}WATCHDOG_PID"
        """.trimIndent()

    fun inspectProcessAndPolicySnippet(
        pkg: String,
        component: String,
        currentPid: Int,
    ): String =
        """
        WHITELIST_OUT=${'$'}(dumpsys deviceidle whitelist 2>/dev/null)
        case "${'$'}WHITELIST_OUT" in
          *",$pkg,"*|*",$pkg") echo "DOZE_WHITELISTED=1" ;;
          *) echo "DOZE_WHITELISTED=0" ;;
        esac
        BUCKET=${'$'}(am get-standby-bucket "$pkg" 2>/dev/null | head -n 1)
        echo "STANDBY_BUCKET=${'$'}BUCKET"
        APP_PID="$currentPid"
        if [ -z "${'$'}APP_PID" ] || [ ! -d "/proc/${'$'}APP_PID" ]; then
          set -- ${'$'}(pidof "$pkg" 2>/dev/null)
          APP_PID="${'$'}1"
        fi
        echo "APP_PID=${'$'}APP_PID"
        if [ -n "${'$'}APP_PID" ] && [ -r "/proc/${'$'}APP_PID/oom_score_adj" ]; then
          echo "OOM_SCORE_ADJ=${'$'}(cat "/proc/${'$'}APP_PID/oom_score_adj" 2>/dev/null)"
        else
          echo "OOM_SCORE_ADJ="
        fi
        SVC_DUMP=${'$'}(dumpsys activity services "$component" 2>/dev/null)
        case "${'$'}SVC_DUMP" in
          *"ServiceRecord{"*"app=ProcessRecord{"*) echo "DAEMON_RUNNING=1" ;;
          *) echo "DAEMON_RUNNING=0" ;;
        esac
        if [ -f "${KsuKeepAliveScripts.STATUS_FILE}" ]; then
          while IFS='=' read -r k v; do
            case "${'$'}k" in
              revives) echo "REVIVES=${'$'}v" ;;
              last_tick) echo "LAST_TICK=${'$'}v" ;;
            esac
          done < "${KsuKeepAliveScripts.STATUS_FILE}"
        fi
        """.trimIndent()

    fun watchdogHeaderAndBootstrap(
        pkg: String,
        component: String,
    ): String =
        """
        #!/system/bin/sh
        # RenKei KernelSU keep-alive watchdog

        PKG="$pkg"
        COMPONENT="$component"
        STATE_DIR="${KsuKeepAliveScripts.STATE_DIR}"
        ENABLED_FILE="${KsuKeepAliveScripts.ENABLED_FILE}"
        PID_FILE="${KsuKeepAliveScripts.PID_FILE}"
        STATUS_FILE="${KsuKeepAliveScripts.STATUS_FILE}"
        OOM_ADJ="${KsuKeepAliveScripts.TARGET_OOM_SCORE_ADJ}"
        CHECK_INTERVAL=${KsuKeepAliveScripts.CHECK_INTERVAL_SECONDS}
        POLICY_REFRESH_TICKS=${KsuKeepAliveScripts.POLICY_REFRESH_TICKS}
        SCRIPT_VERSION=${KsuKeepAliveScripts.SCRIPT_VERSION}

        if [ "${'$'}1" != "--daemon" ]; then
          if command -v setsid >/dev/null 2>&1; then
            setsid /system/bin/sh "${'$'}0" --daemon </dev/null >/dev/null 2>&1 &
          elif command -v nohup >/dev/null 2>&1; then
            nohup /system/bin/sh "${'$'}0" --daemon </dev/null >/dev/null 2>&1 &
          else
            /system/bin/sh "${'$'}0" --daemon </dev/null >/dev/null 2>&1 &
          fi
          exit 0
        fi

        trap '' HUP
        mkdir -p "${'$'}STATE_DIR"

        if [ -f "${'$'}PID_FILE" ]; then
          OLD_PID=${'$'}(cat "${'$'}PID_FILE" 2>/dev/null)
          if [ -n "${'$'}OLD_PID" ] && [ "${'$'}OLD_PID" != "${'$'}${'$'}" ] && kill -0 "${'$'}OLD_PID" 2>/dev/null; then
            OLD_CMD=${'$'}(tr '\0' ' ' < "/proc/${'$'}OLD_PID/cmdline" 2>/dev/null)
            case "${'$'}OLD_CMD" in
              *renkei_keepalive.sh*) exit 0 ;;
            esac
          fi
        fi

        echo "${'$'}${'$'}" > "${'$'}PID_FILE"
        trap 'rm -f "${'$'}PID_FILE"' EXIT INT TERM
        [ -f "${'$'}ENABLED_FILE" ] || exit 0
        """.trimIndent()

    fun watchdogHelperFunctions(): String =
        """
        while [ "${'$'}(getprop sys.boot_completed)" != "1" ]; do
          [ -f "${'$'}ENABLED_FILE" ] || exit 0
          sleep 2
        done

        while [ "${'$'}(getprop sys.user.0.ce_available)" != "true" ] && [ ! -d "/data/user/0/${'$'}PKG/files" ]; do
          [ -f "${'$'}ENABLED_FILE" ] || exit 0
          sleep 2
        done

        apply_system_policies() {
          dumpsys deviceidle whitelist "+${'$'}PKG" >/dev/null 2>&1
          am set-standby-bucket "${'$'}PKG" active >/dev/null 2>&1
          cmd activity set-inactive "${'$'}PKG" false >/dev/null 2>&1
          cmd appops set "${'$'}PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1
          cmd appops set "${'$'}PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
          cmd appops set "${'$'}PKG" WAKE_LOCK allow >/dev/null 2>&1
          cmd appops set "${'$'}PKG" START_FOREGROUND allow >/dev/null 2>&1
          cmd appops set "${'$'}PKG" BOOT_COMPLETED allow >/dev/null 2>&1
          cmd appops set "${'$'}PKG" AUTO_START allow >/dev/null 2>&1
        }

        get_app_pid() {
          set -- ${'$'}(pidof "${'$'}PKG" 2>/dev/null)
          echo "${'$'}1"
        }

        apply_oom_adj() {
          TARGET_PID="${'$'}1"
          if [ -n "${'$'}TARGET_PID" ] && [ -w "/proc/${'$'}TARGET_PID/oom_score_adj" ]; then
            echo "${'$'}OOM_ADJ" > "/proc/${'$'}TARGET_PID/oom_score_adj" 2>/dev/null
          fi
        }

        is_daemon_running() {
          SVC_DUMP=${'$'}(dumpsys activity services "${'$'}COMPONENT" 2>/dev/null)
          case "${'$'}SVC_DUMP" in
            *"ServiceRecord{"*"app=ProcessRecord{"*) return 0 ;;
            *) return 1 ;;
          esac
        }
        """.trimIndent()

    fun watchdogMainLoop(): String =
        """
        write_status() {
          NOW=${'$'}(date +%s 2>/dev/null)
          CUR_PID="${'$'}1"
          CUR_OOM=""
          if [ -n "${'$'}CUR_PID" ] && [ -r "/proc/${'$'}CUR_PID/oom_score_adj" ]; then
            CUR_OOM=${'$'}(cat "/proc/${'$'}CUR_PID/oom_score_adj" 2>/dev/null)
          fi
          cat <<STATUS_EOF > "${'$'}STATUS_FILE.tmp"
        script_version=${'$'}SCRIPT_VERSION
        watchdog_pid=${'$'}${'$'}
        last_tick=${'$'}NOW
        app_pid=${'$'}CUR_PID
        oom_score_adj=${'$'}CUR_OOM
        daemon_running=${'$'}2
        revives=${'$'}3
        STATUS_EOF
          mv -f "${'$'}STATUS_FILE.tmp" "${'$'}STATUS_FILE"
        }

        apply_system_policies
        REVIVES=0
        POLICY_TICKS=0

        while [ -f "${'$'}ENABLED_FILE" ]; do
          if ! pm path "${'$'}PKG" >/dev/null 2>&1; then
            write_status "" "0" "${'$'}REVIVES"
            sleep "${'$'}CHECK_INTERVAL"
            continue
          fi

          DAEMON_UP=1
          if ! is_daemon_running; then
            cmd activity set-inactive "${'$'}PKG" false >/dev/null 2>&1
            am start-foreground-service --user 0 -n "${'$'}COMPONENT" >/dev/null 2>&1 || \
              am startservice --user 0 -n "${'$'}COMPONENT" >/dev/null 2>&1
            sleep 2
            if is_daemon_running; then
              REVIVES=${'$'}((REVIVES + 1))
              DAEMON_UP=1
            else
              DAEMON_UP=0
            fi
          fi

          APP_PID=${'$'}(get_app_pid)
          apply_oom_adj "${'$'}APP_PID"

          POLICY_TICKS=${'$'}((POLICY_TICKS + 1))
          if [ "${'$'}POLICY_TICKS" -ge "${'$'}POLICY_REFRESH_TICKS" ]; then
            apply_system_policies
            POLICY_TICKS=0
          fi

          write_status "${'$'}APP_PID" "${'$'}DAEMON_UP" "${'$'}REVIVES"
          sleep "${'$'}CHECK_INTERVAL"
        done
        """.trimIndent()
}

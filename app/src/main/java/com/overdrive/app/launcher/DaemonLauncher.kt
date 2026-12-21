package com.overdrive.app.launcher

import android.content.Context
import com.overdrive.app.R
import android.provider.Settings
import com.overdrive.app.logging.LogManager
import com.overdrive.app.util.ShellProcessScripts

/**
 * Launches daemon processes via ADB shell using app_process.
 * 
 * This class handles launching various daemon processes that run independently
 * of the app's lifecycle as shell user (UID 2000).
 * 
 * Note: This uses ADB shell (via AdbShellExecutor/Dadb) for launching daemons.
 * For system shell operations, see the shell/ package (PrivilegedShellSetup, etc.)
 * 
 * ProxyDaemon is launched via privileged shell (UID 1000) for elevated privileges.
 */
class DaemonLauncher(
    private val context: Context,
    private val adbShellExecutor: AdbShellExecutor,
    private val logManager: LogManager
) {
    // Error texts follow the in-app language, not the system locale.
    private val strings: Context get() = com.overdrive.app.util.AppLocaleContext.of(context)

    companion object {
        private const val TAG = "DaemonLauncher"
        
        // Log file paths for daemons
        private val CAMERA_DAEMON_LOG: String get() = com.overdrive.app.util.ScratchRoot.path("cam_daemon.log")
        private val SENTRY_DAEMON_LOG: String get() = com.overdrive.app.util.ScratchRoot.path("sentry_daemon.log")
        private const val SENTRY_DAEMON_LOG_SYSTEM = "/data/data/com.android.providers.settings/sentry_daemon.log"
        private val ACC_SENTRY_DAEMON_LOG: String get() = com.overdrive.app.util.ScratchRoot.path("acc_sentry_daemon.log")
        private val PROXY_DAEMON_LOG: String get() = com.overdrive.app.util.ScratchRoot.path("proxy_daemon.log")
        private val TELEGRAM_DAEMON_LOG: String get() = com.overdrive.app.util.ScratchRoot.path("telegrambotdaemon.log")

        // ==================== LOG ROTATION ====================
        // Hard ceiling for a daemon's stdout-redirect log (the files the UI
        // surfaces under /data/local/tmp). Bounded by the in-run poller below,
        // NOT by DaemonLogger's Java rotation (compiled out in release via
        // DaemonLogConfig) — the shell poller is the only effective mechanism
        // on-device. Kept as a single coherent constant rather than threaded
        // from app config: daemon RELAUNCH paths (Telegram bot → cam/acc-sentry)
        // run under UID 2000 and can't read the app's SharedPreferences, so a
        // config-driven shell limit would be split-brain across launch sources.
        const val LOG_MAX_BYTES = 5_242_880L  // 5 MB
        // Housekeeping cadence. The poller checks once on daemon start (to catch
        // a log left oversized by a previous run) then every interval while the
        // daemon is alive. 4h keeps wakeups negligible on a parked car.
        const val LOG_POLL_INTERVAL_SEC = 14_400  // 4 hours

        // Process names for daemon identification
        private const val CAMERA_DAEMON_PROCESS = "byd_cam_daemon"
        private const val SENTRY_DAEMON_PROCESS = "sentry_daemon"
        private const val ACC_SENTRY_DAEMON_PROCESS = "acc_sentry_daemon"
        private const val PROXY_DAEMON_PROCESS = "sentry_proxy"
        private const val TELEGRAM_DAEMON_PROCESS = "telegram_bot_daemon"
        private const val ZROK_PROCESS = "zrok"
        private val CAMERA_WATCHDOG_SCRIPT: String get() = com.overdrive.app.util.ScratchRoot.path("start_cam_daemon.sh")
        private val CAMERA_WATCHDOG_PID_FILE: String get() = com.overdrive.app.util.ScratchRoot.path("cam_watchdog.pid")
        // Shark 6 (alternate scratch root) ships no bmmcamera.jar, and app_process aborts on
        // a missing classpath entry. Legacy text stays byte-identical.
        private fun cameraClasspathPrefix(): String =
            if (com.overdrive.app.util.ScratchRoot.usesLegacyDir()
                || java.io.File(BMM_CAMERA_JAR).isFile) "$BMM_CAMERA_JAR:" else ""
        private const val BMM_CAMERA_JAR = "/system/framework/bmmcamera.jar"
        private val CAMERA_WATCHDOG_LOCK_PATH: String get() = com.overdrive.app.util.ScratchRoot.path("cam_watchdog.lock")
        private val ACC_SENTRY_WATCHDOG_SCRIPT: String get() = com.overdrive.app.util.ScratchRoot.path("start_acc_sentry.sh")
        private val ACC_SENTRY_WATCHDOG_PID_FILE: String get() = com.overdrive.app.util.ScratchRoot.path("acc_sentry_watchdog.pid")
        private val ACC_SENTRY_WATCHDOG_LOCK_PATH: String get() = com.overdrive.app.util.ScratchRoot.path("acc_sentry_watchdog.lock")
        private val TELEGRAM_WATCHDOG_SCRIPT: String get() = com.overdrive.app.util.ScratchRoot.path("start_telegram.sh")
        private val TELEGRAM_WATCHDOG_PID_FILE: String get() = com.overdrive.app.util.ScratchRoot.path("telegram_watchdog.pid")
        private val TELEGRAM_WATCHDOG_LOCK_PATH: String get() = com.overdrive.app.util.ScratchRoot.path("telegram_watchdog.lock")
        private val TELEGRAM_SENTINEL_PATH: String get() = com.overdrive.app.util.ScratchRoot.path("telegram_bot_daemon.disabled")

        /**
         * Test one `ps -A -o S,ARGS` snapshot for a live daemon process.
         * A SIGKILL can leave a short-lived zombie row; it is not a running daemon.
         */
        @JvmStatic
        fun processAliveInSnapshot(snapshot: String, processName: String): Boolean {
            return snapshot.lineSequence().any { rawLine ->
                val line = rawLine.trim()
                val separator = line.indexOfFirst { it == ' ' || it == '\t' }
                if (separator <= 0 || line.substring(0, separator).startsWith("Z")) {
                    return@any false
                }
                val args = line.substring(separator).trimStart()
                if (processName == SENTRY_DAEMON_PROCESS) {
                    args.contains(processName) && !args.contains("acc_")
                } else {
                    args.contains(processName)
                }
            }
        }
        
        // Use privileged shell for proxy daemon
        private const val USE_PRIVILEGED_SHELL_FOR_PROXY = true
        
        // DISABLED: Privileged shell for sentry daemon causes BYD default dashcam
        // to show "no signal". Running as UID 1000 elevates camera priority via
        // setPkg2AccWhiteList, stealing AVMCamera feed from the dashcam app.
        private const val USE_PRIVILEGED_SHELL_FOR_SENTRY = false
        
        // Guards to prevent concurrent launch attempts (shared across all instances).
        //
        // These are TIMESTAMPED, not plain booleans: a launch sets the guard to
        // the current time, and the guard is considered "held" only while it is
        // both non-zero AND younger than LAUNCH_GUARD_TIMEOUT_MS. This makes the
        // guard self-healing — if a launch path drops its async callback (e.g.
        // the ADB-shell executor never invokes onSuccess/onError, which wedged
        // CameraDaemon restarts), the stale guard expires instead of blocking
        // every future launch forever. 0 == not held.
        private const val LAUNCH_GUARD_TIMEOUT_MS = 60_000L
        @Volatile
        private var accSentryLaunchStartedAt = 0L
        @Volatile
        private var cameraLaunchStartedAt = 0L
        // Telegram needs the same guard: boot (+15s timer), the ACC-off edge,
        // the 30s health check and a user tap can all call launchTelegramDaemon
        // within the same window. Each deploys start_telegram.sh and nohup's it,
        // so without a guard several watchdogs end up alive; every daemon they
        // spawn SIGKILLs the others via killOldInstances, those watchdogs
        // respawn, and the loop re-announces "bot ready" on each cycle.
        @Volatile
        private var telegramLaunchStartedAt = 0L
        // Callers that arrived while a launch was in flight, keyed by that launch's epoch; they
        // receive its real outcome instead of an immediate, unearned success.
        private val telegramLaunchJoiners = HashMap<Long, MutableList<LaunchCallback>>()

        /** True if a launch guard set at [startedAt] is still active (held + unexpired). */
        private fun guardHeld(startedAt: Long): Boolean {
            if (startedAt == 0L) return false
            val age = System.currentTimeMillis() - startedAt
            // age < 0 (clock moved back) is treated as expired, not held.
            return age in 0 until LAUNCH_GUARD_TIMEOUT_MS
        }

        /**
         * Build a shell snippet that ps+greps for [pattern], filters out the
         * helper grep process AND the calling shell's PID, and SIGKILLs the
         * remaining matches. This replaces every `pkill -9 -f '<pattern>'`
         * that used to live in shell payloads — pkill -f matches against
         * /proc/<pid>/cmdline, which means the calling sh -c wrapper
         * (whose cmdline contains the literal pattern) self-matches and
         * gets SIGKILLed before any subsequent commands in the same
         * payload run. ps+awk+kill avoids that by keying on PID.
         *
         * Caller note: [pattern] is interpolated raw into a shell
         * argument to `grep -F`. Pass static patterns only; if a future
         * caller needs to pass user input, escape single quotes first.
         *
         * @return a multi-statement shell snippet, terminated with `; ` so
         *         it can concatenate cleanly into a one-line payload.
         */
        fun psAwkKill(pattern: String): String =
            ShellProcessScripts.psAwkKill(pattern)

        /** Newline-terminated form for use inside `buildString` script bodies. */
        fun psAwkKillLine(pattern: String): String =
            ShellProcessScripts.psAwkKillLine(pattern)

        const val CLOUDFLARED_STOPPED = "CLOUDFLARED_STOPPED"
        const val CLOUDFLARED_STILL_RUNNING = "CLOUDFLARED_STILL_RUNNING"

        /**
         * SIGKILLs cloudflared and its `sh -c` wrapper, then prints exactly one of [CLOUDFLARED_STOPPED] /
         * [CLOUDFLARED_STILL_RUNNING]; output with neither marker is "not verified", never stopped.
         */
        @JvmStatic
        fun killCloudflaredAndVerify(): String =
            psAwkKill("libcloudflared.so") + "; " +
            psAwkKill("/cloudflared ") + "; " +
            "killall -9 cloudflared libcloudflared.so 2>/dev/null; sleep 0.3; " +
            "if ps -A -o S,NAME | grep -v '^ *Z ' | grep -qF cloudflared; " +
            "then echo $CLOUDFLARED_STILL_RUNNING; else echo $CLOUDFLARED_STOPPED; fi"

        /**
         * Stop the deployed ACC worker/watchdog before replacing its
         * mode-specific script after a committed vehicle-mode transition.
         *
         * Unlike a user start, this never clears the manual-stop sentinel and
         * it does nothing during an onOnly parked shutdown.
         */
        fun buildAccSentryModeSyncCleanupScript(): String {
            val sentinel = com.overdrive.app.util.ScratchRoot.path(
                "acc_sentry_daemon.disabled")
            val parked = com.overdrive.app.util.ScratchRoot.path(
                "overdrive_parked_shutdown")
            val watchdogScript = com.overdrive.app.util.ScratchRoot.path(
                "start_acc_sentry.sh")
            val daemonLock = com.overdrive.app.util.ScratchRoot.path(
                "acc_sentry_daemon.lock")
            val healthFile = com.overdrive.app.util.ScratchRoot.path(
                com.overdrive.app.power.AccSentryHealthMarker.FILE_NAME)
            return buildString {
                append("#!/system/bin/sh\n")
                append("if [ -f \"$sentinel\" ]; then ")
                append("echo MODE_SYNC_SKIPPED_DISABLED; exit 0; fi\n")
                append("if [ -f \"$parked\" ]; then ")
                append("echo MODE_SYNC_SKIPPED_PARKED; exit 0; fi\n")
                append("rm -f \"$watchdogScript\" 2>/dev/null\n")
                append(psAwkKillLine("acc_sentry"))
                append("sleep 1\n")
                append("rm -f \"$daemonLock\" ")
                append("\"$ACC_SENTRY_WATCHDOG_PID_FILE\" ")
                append("\"$healthFile\" \"$healthFile\".tmp.* 2>/dev/null\n")
                append("rm -rf \"$ACC_SENTRY_WATCHDOG_LOCK_PATH\" 2>/dev/null\n")
                append("echo MODE_SYNC_REDEPLOY_READY\n")
            }
        }

        /**
         * Build the shell lines for a backgrounded log-size poller that bounds
         * the daemon's stdout-redirect log (`$LOG_FILE`) *while the daemon is
         * alive*, not merely at respawn.
         *
         * Why a co-process: in every watchdog the daemon is launched via a
         * BLOCKING call (`app_process ... >> "$LOG_FILE"`, or `wait $PID`) that
         * does not return until the daemon dies. A size-check at the loop top
         * therefore fires only once per crash/respawn — useless for a healthy
         * daemon that stays up for days. This poller runs in parallel for the
         * lifetime of [daemonPidVar] and truncates on a fixed cadence.
         *
         * Truncation is an in-place `true > "$LOG_FILE"`, NOT rm+recreate:
         * the daemon holds an O_APPEND fd to this inode, so an in-place truncate
         * keeps its writes flowing to the same file. An rm would strand the fd
         * on the unlinked inode and the log would silently stop updating.
         *
         * Sleep cadence: the poller sleeps in 60s increments and only truncates
         * once the accumulated elapsed time crosses [LOG_POLL_INTERVAL_SEC],
         * rather than one big `sleep $LOG_POLL_INTERVAL_SEC`. This matters on a
         * crash-looping daemon: when the outer loop kills the poller subshell
         * mid-sleep, the in-flight `sleep` child is orphaned to init and runs to
         * completion — a 60s orphan drains harmlessly, a 4h orphan would pile up
         * (one per respawn) against the phantom-process cap. The short loop also
         * lets the poller self-exit within ~60s of the daemon dying (its
         * `kill -0` check fails on the next tick) instead of lingering up to 4h.
         * Same 60s-tick shape the zrok edge probe already uses.
         *
         * The caller MUST:
         *   1. background the daemon and capture its pid into [daemonPidVar],
         *   2. emit these lines (which start a background subshell),
         *   3. `wait` on the daemon pid,
         *   4. kill the poller pid (captured into [pollerPidVar]) afterward.
         *
         * @param daemonPidVar shell var name holding the daemon PID (no `$`).
         * @param pollerPidVar shell var name to receive the poller PID (no `$`).
         */
        fun logRotateCoprocessLines(daemonPidVar: String, pollerPidVar: String): List<String> = listOf(
            "  (",
            // Kill our own in-flight `sleep` child (and only it) when the outer
            // loop signals us via `kill $pollerPidVar`. Without this the
            // backgrounded `sleep` is orphaned to init and lives out its full
            // 60s on every respawn. NOT `kill 0` — that would signal the entire
            // process group, including the daemon and the watchdog itself.
            "    trap 'kill \$SLEEP_PID 2>/dev/null; exit 0' TERM",
            "    LOG_ELAPSED=0",
            "    while kill -0 \$$daemonPidVar 2>/dev/null; do",
            "      sleep 60 &",
            "      SLEEP_PID=\$!",
            "      wait \$SLEEP_PID",
            "      LOG_ELAPSED=\$((LOG_ELAPSED + 60))",
            "      if [ \$LOG_ELAPSED -ge $LOG_POLL_INTERVAL_SEC ]; then",
            "        LOG_ELAPSED=0",
            "        if [ -f \"\$LOG_FILE\" ]; then",
            "          LOG_SZ=\$(stat -c%s \"\$LOG_FILE\" 2>/dev/null || echo 0)",
            "          if [ \"\$LOG_SZ\" -gt $LOG_MAX_BYTES ]; then",
            *logArchiveLines("            ").toTypedArray(),
            "          fi",
            "        fi",
            "      fi",
            "    done",
            "  ) &",
            "  $pollerPidVar=\$!"
        )

        /**
         * DiLink 5-only progress supervision for AccSentryDaemon.
         *
         * The child publishes a PID + monotonic timestamp marker only when its
         * DiLink 5 ACC heartbeat is running. Until a marker matching the exact
         * launched PID is observed HEALTH_ARMED remains zero, so legacy modes
         * have no additional kill path. A long gap in the supervisor's own
         * monotonic clock is treated as whole-system suspend and grants a fresh
         * grace window rather than misclassifying resume as a daemon hang.
         */
        fun accSentryHealthCoprocessLines(
            daemonPidVar: String,
            pollerPidVar: String
        ): List<String> = listOf(
            "  (",
            "    trap 'kill \$HEALTH_SLEEP_PID 2>/dev/null; exit 0' TERM",
            "    HEALTH_ARMED=0",
            "    HEALTH_LAST_GOOD=0",
            "    HEALTH_LAST_MARKER=",
            "    HEALTH_LAST_CHECK=\$(awk '{print int(\$1)}' /proc/uptime 2>/dev/null)",
            "    case \"\$HEALTH_LAST_CHECK\" in ''|*[!0-9]*) HEALTH_LAST_CHECK=0 ;; esac",
            "    while kill -0 \$$daemonPidVar 2>/dev/null; do",
            "      sleep \$HEALTH_POLL_SEC &",
            "      HEALTH_SLEEP_PID=\$!",
            "      wait \$HEALTH_SLEEP_PID",
            "      kill -0 \$$daemonPidVar 2>/dev/null || exit 0",
            "      NOW_SEC=\$(awk '{print int(\$1)}' /proc/uptime 2>/dev/null)",
            "      case \"\$NOW_SEC\" in ''|*[!0-9]*) continue ;; esac",
            "      if [ \$HEALTH_LAST_CHECK -gt 0 ]; then",
            "        HEALTH_CHECK_GAP=\$((NOW_SEC - HEALTH_LAST_CHECK))",
            "        if [ \$HEALTH_CHECK_GAP -gt \$HEALTH_SUSPEND_GAP_SEC ]; then",
            "          if [ \$HEALTH_ARMED -eq 1 ]; then",
            "            HEALTH_LAST_GOOD=\$NOW_SEC",
            "            echo \"[\$(date)] AccSentry health supervisor resumed after \${HEALTH_CHECK_GAP}s gap; granting fresh grace window\" >> \"\$LOG_FILE\"",
            "          fi",
            "        fi",
            "      fi",
            "      HEALTH_LAST_CHECK=\$NOW_SEC",
            "      HEALTH_ROW=\$(awk 'NF == 2 && \$1 ~ /^[0-9]+\$/ && \$2 ~ /^[0-9]+\$/ {print \$1 \" \" \$2; exit}' \"\$HEALTH_FILE\" 2>/dev/null)",
            "      HEALTH_MARKER_PID=\${HEALTH_ROW%% *}",
            "      HEALTH_MARKER_SEC=\${HEALTH_ROW#* }",
            "      if [ -n \"\$HEALTH_ROW\" ] && [ \"\$HEALTH_MARKER_PID\" = \"\$$daemonPidVar\" ] && [ \"\$HEALTH_MARKER_SEC\" != \"\$HEALTH_ROW\" ]; then",
            "        if [ \$HEALTH_ARMED -eq 0 ]; then",
            "          HEALTH_ARMED=1",
            "          HEALTH_LAST_MARKER=\$HEALTH_MARKER_SEC",
            "          HEALTH_LAST_GOOD=\$NOW_SEC",
            "          echo \"[\$(date)] DiLink 5 AccSentry progress supervision armed for PID \$$daemonPidVar\" >> \"\$LOG_FILE\"",
            "        elif [ \"\$HEALTH_MARKER_SEC\" != \"\$HEALTH_LAST_MARKER\" ]; then",
            "          HEALTH_LAST_MARKER=\$HEALTH_MARKER_SEC",
            "          HEALTH_LAST_GOOD=\$NOW_SEC",
            "        fi",
            "      fi",
            "      if [ \$HEALTH_ARMED -eq 1 ]; then",
            "        HEALTH_AGE=\$((NOW_SEC - HEALTH_LAST_GOOD))",
            "        if [ \$HEALTH_AGE -lt 0 ]; then",
            "          HEALTH_LAST_GOOD=\$NOW_SEC",
            "        elif [ \$HEALTH_AGE -gt \$HEALTH_STALE_SEC ]; then",
            "          echo \"[\$(date)] DiLink 5 AccSentry heartbeat stale for \${HEALTH_AGE}s; restarting PID \$$daemonPidVar\" >> \"\$LOG_FILE\"",
            "          kill -9 \$$daemonPidVar 2>/dev/null",
            "          exit 0",
            "        fi",
            "      fi",
            "    done",
            "  ) &",
            "  $pollerPidVar=\$!"
        )

        /**
         * One-shot guard for the TOP of a watchdog loop, before the daemon (re)starts:
         * archives what the last run wrote ([logArchiveBeforeStartLines]), so no restart,
         * crash or redeploy loses it. Complements [logRotateCoprocessLines], which bounds
         * the log while the daemon runs. A log this user cannot write is removed instead:
         * no daemon of ours can hold it open.
         */
        fun logRotateGuardLines(): List<String> = listOf(
            "  if [ -f \"\$LOG_FILE\" ]; then",
            // A log this user cannot write (left by another user) fails every daemon start's
            // `>> $LOG_FILE`; the scratch dir is ours, so replace it.
            "    [ -w \"\$LOG_FILE\" ] || rm -f \"\$LOG_FILE\" 2>/dev/null",
            "    LOG_SZ=\$(stat -c%s \"\$LOG_FILE\" 2>/dev/null || echo 0)",
            // Every (re)start archives what the last run wrote, so no restart, crash or
            // redeploy loses the log history. A log under LOG_ARCHIVE_MIN_BYTES stays in place
            // and the next run appends to it (#1911: a daemon that exits at once, e.g. on the
            // singleton lock, left one near-empty .log.gz per retry minute).
            "    if [ \"\$LOG_SZ\" -ge $LOG_ARCHIVE_MIN_BYTES ]; then",
            // #1911: a daemon started outside this loop (the bare `nohup … >> log` launch) can
            // hold the singleton while this loop retries. Moving the log then sends that live
            // daemon's writes into the archive copy, which the gzip deletes: its whole run is
            // lost. A log another process still has open is left in place (the co-process of
            // the live daemon's own loop bounds it).
            "      if ls -l /proc/[0-9]*/fd 2>/dev/null | awk -v f=\"\$LOG_FILE\" '\$NF == f { o = 1 } END { exit !o }'; then",
            "        echo \"[\$(date)] Log still open by a running daemon; not archived\" >> \"\$LOG_FILE\"",
            "      else",
            *logArchiveBeforeStartLines("        ").toTypedArray(),
            "      fi",
            "    fi",
            "  fi"
        )

        /** Where rotated logs go: dated gzip files in "logs/" beside the live log. */
        // The cap counts the daemon archives only, not the whole logs/ folder: anything else
        // stored there would otherwise push the folder over the cap and delete every archive.
        const val LOG_ARCHIVE_DAYS = 3
        const val LOG_ARCHIVE_MAX_KB = 307_200   // 300 MB for the daemon archives together
        /** A log smaller than this is not archived before a (re)start; the next run appends. */
        const val LOG_ARCHIVE_MIN_BYTES = 4_096L

        /** Sets `$LOG_GZIP` to 1 or 0, once per shell: toybox on API 28 head units has no gzip. */
        private fun gzipProbeLine(): String =
            "[ -n \"\$LOG_GZIP\" ] || { command -v gzip >/dev/null 2>&1 && LOG_GZIP=1 || LOG_GZIP=0; }"

        /** The behaviour without archives: one previous copy (.1), then empty the live log in place. */
        private fun logTruncateLines(): List<String> = listOf(
            "cp -f \"\$LOG_FILE\" \"\$LOG_FILE.1\" 2>/dev/null",
            // Not `: >`: a failed redirect on a special builtin would end the shell.
            "true 2>/dev/null > \"\$LOG_FILE\"",
            "echo \"[\$(date)] Log truncated in place (was \${LOG_SZ} bytes)\" >> \"\$LOG_FILE\"",
        )

        /** Drops archives older than [LOG_ARCHIVE_DAYS], then the oldest while over [LOG_ARCHIVE_MAX_KB]. */
        private fun logPruneLines(): List<String> = listOf(
            "find \"\$LOG_ARCH_DIR\" -name '*.log.gz' -mtime +$LOG_ARCHIVE_DAYS -exec rm -f {} \\; 2>/dev/null",
            "while [ \"\$(ls -l \"\$LOG_ARCH_DIR\"/*.log.gz 2>/dev/null | awk '{s+=\$5} END {print int(s/1024)}')\" -gt $LOG_ARCHIVE_MAX_KB ] 2>/dev/null; do",
            "  LOG_OLDEST=\$(ls -tr \"\$LOG_ARCH_DIR\"/*.log.gz 2>/dev/null | head -1)",
            "  [ -n \"\$LOG_OLDEST\" ] || break",
            "  rm -f \"\$LOG_OLDEST\"",
            "done",
        )

        /**
         * While the daemon runs (needs `$LOG_SZ`; called past [LOG_MAX_BYTES]): gzip the live log to
         * logs/<name>-<stamp>.log.gz and empty it in place only when that archive was written, so
         * the daemon's O_APPEND fd stays on this inode. Without gzip, or when it fails: the .1 copy
         * and truncate, as before. Then prune.
         */
        fun logArchiveLines(indent: String): List<String> = (listOf(
            "LOG_ARCH_DIR=\"\$(dirname \"\$LOG_FILE\")/logs\"",
            "mkdir -p \"\$LOG_ARCH_DIR\" 2>/dev/null",
            gzipProbeLine(),
            "LOG_ARCH=\"\$LOG_ARCH_DIR/\$(basename \"\$LOG_FILE\" .log)-\$(date +%Y%m%d-%H%M%S).log.gz\"",
            "if [ \"\$LOG_GZIP\" = 1 ] && gzip -c \"\$LOG_FILE\" > \"\$LOG_ARCH\" 2>/dev/null && [ -s \"\$LOG_ARCH\" ]; then",
            "  true 2>/dev/null > \"\$LOG_FILE\"",
            "  echo \"[\$(date)] Log archived to \$LOG_ARCH (was \${LOG_SZ} bytes)\" >> \"\$LOG_FILE\"",
            "else",
            "  rm -f \"\$LOG_ARCH\" 2>/dev/null",
        ) + logTruncateLines().map { "  $it" } + listOf("fi") + logPruneLines()).map { indent + it }

        /**
         * Before a daemon (re)start, while it is not running (needs `$LOG_SZ`, called only from
         * [LOG_ARCHIVE_MIN_BYTES] up, so a near-empty log is left to be appended to): move the last
         * run's log aside to logs/<name>-<stamp>.log and gzip that copy in the background, so the
         * daemon starts at once. If the gzip fails, the copy becomes the .1 file. Without gzip: as
         * before, the .1 copy and truncate, only past [LOG_MAX_BYTES].
         */
        fun logArchiveBeforeStartLines(indent: String): List<String> = (listOf(
            "LOG_ARCH_DIR=\"\$(dirname \"\$LOG_FILE\")/logs\"",
            "mkdir -p \"\$LOG_ARCH_DIR\" 2>/dev/null",
            gzipProbeLine(),
            "LOG_MOVED=\"\$LOG_ARCH_DIR/\$(basename \"\$LOG_FILE\" .log)-\$(date +%Y%m%d-%H%M%S).log\"",
            "if [ \"\$LOG_GZIP\" = 1 ] && mv -f \"\$LOG_FILE\" \"\$LOG_MOVED\" 2>/dev/null; then",
            "  echo \"[\$(date)] Last run's log moved to \$LOG_MOVED for archiving (was \${LOG_SZ} bytes)\" >> \"\$LOG_FILE\"",
            "  (",
            "    gzip -f \"\$LOG_MOVED\" 2>/dev/null || mv -f \"\$LOG_MOVED\" \"\$LOG_FILE.1\" 2>/dev/null",
        ) + logPruneLines().map { "    $it" } + listOf(
            "  ) </dev/null >/dev/null 2>&1 &",
            "elif [ \"\$LOG_SZ\" -gt $LOG_MAX_BYTES ]; then",
        ) + logTruncateLines().map { "  $it" } + listOf("fi")).map { indent + it }

        /**
         * Build the command used by the UI path to deploy a watchdog script.
         *
         * `echo` is not byte-preserving across Android shells: sequences such
         * as `\000` may be interpreted and written as a binary NUL. The
         * watchdog ownership probe contains exactly that sequence for
         * `/proc/<pid>/cmdline`, so an echo-written script can be corrupted
         * before it ever reaches its first log statement. `printf` with a
         * fixed `%s\n` format preserves the escaped argument literally.
         *
         * One printf into a per-shell temp file, then an atomic rename: a starting watchdog
         * reads a complete script, never an interleaved one, and a failed write exits
         * non-zero and leaves the previous script in place.
         */
        fun buildWatchdogScriptWriteCommand(
            scriptPath: String,
            scriptLines: List<String>
        ): String = buildString {
            append("T=\"$scriptPath.tmp.\$\$\"; printf '%s\\n'")
            scriptLines.forEach { line ->
                val escapedLine = line
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\$", "\\$")
                    .replace("`", "\\`")
                append(" \"$escapedLine\"")
            }
            append(" > \"\$T\" && chmod 755 \"\$T\" && mv -f \"\$T\" $scriptPath")
            append(" || { rm -f \"\$T\" 2>/dev/null; exit 1; }")
        }

        /**
         * Shell condition, true when the Telegram watchdog lock names a live start_telegram.sh
         * owner. A leftover rotate subshell or a yielding duplicate is not supervision.
         */
        fun telegramWatchdogOwnerAlive(): String =
            "{ O=\$(cat \"$TELEGRAM_WATCHDOG_LOCK_PATH/pid\" 2>/dev/null); [ -n \"\$O\" ] && " +
            "C=\$(cat \"/proc/\$O/cmdline\" 2>/dev/null | tr '\\000' ' ') && " +
            "case \"\$C\" in *\" -c \"*) false ;; " +
            "*\"$TELEGRAM_WATCHDOG_SCRIPT\"*) true ;; *) false ;; esac; }"

        /**
         * Removes the Telegram disable sentinel unless it records a user stop (the text rule
         * of DaemonStartupManager.ifNotUserStopped), then prints USER_STOP if one remains.
         */
        fun telegramMachineStopClearLine(): String =
            // A user stop is never moved, so concurrent readers always see it. Only machine text
            // is moved aside, then re-read: a user stop that raced in is restored, and one
            // written after the rename lands on a fresh $S that this never touches.
            "S=\"$TELEGRAM_SENTINEL_PATH\"; R=\$(head -1 \"\$S\" 2>/dev/null); " +
            "case \"\$R\" in $TELEGRAM_USER_STOP_CASE) ;; " +
            "*) T=\"\$S.chk.\$\$\"; if mv -f \"\$S\" \"\$T\" 2>/dev/null; then " +
            "R2=\$(head -1 \"\$T\" 2>/dev/null); " +
            "case \"\$R2\" in $TELEGRAM_USER_STOP_CASE) " +
            "[ -f \"\$S\" ] || mv -f \"\$T\" \"\$S\" 2>/dev/null;; esac; " +
            "rm -f \"\$T\" 2>/dev/null; fi;; esac; " +
            "[ -f \"\$S\" ] && echo USER_STOP; true\n"

        /** Sentinel texts that record a user stop; an empty (truncated) file counts too. */
        private const val TELEGRAM_USER_STOP_CASE =
            "'disabled by ui'*|'disabled by telegram'*|'disabled by user'*|''"

        /**
         * Launch verification probe. A present sentinel names the stop: USER_STOP for user
         * text, else MACHINE_STOP:<first line>. Otherwise prints the daemon's ps line, only
         * while a live watchdog owner supervises it.
         */
        fun telegramVerifyProbe(): String =
            "S=\"$TELEGRAM_SENTINEL_PATH\"; if [ -f \"\$S\" ]; then R=\$(head -1 \"\$S\" 2>/dev/null); " +
            "case \"\$R\" in $TELEGRAM_USER_STOP_CASE) echo USER_STOP;; " +
            "*) echo \"MACHINE_STOP:\$R\";; esac; exit 0; fi; " +
            "D=\$(ps -A -o PID,UID,ARGS | grep $TELEGRAM_DAEMON_PROCESS | grep -v grep | head -1); " +
            "[ -n \"\$D\" ] && ${telegramWatchdogOwnerAlive()} && echo \"\$D\"; true"

        /**
         * Process-safe ownership for a detached shell watchdog.
         *
         * `mkdir` is the atomic acquisition primitive. Android's shell SELinux
         * policy can reject hard-link creation in `/data/local/tmp` even when
         * both paths are shell-owned, so `ln` cannot be used here. Directory
         * creation is supported on the affected DiLink generation and two
         * simultaneous launchers still cannot both win.
         *
         * A pre-existing owner is recognized only when its PID is numeric
         * and `/proc/<pid>/cmdline` still names this exact watchdog script.
         * An invalid lock is deliberately not stolen here: deleting a lock
         * after a stale read can race a newer owner. Relaunch/deployment
         * cleanup removes stale lock files only after killing old wrappers;
         * Telegram's launchers never do, its [onLockHeld] takes the lock over.
         *
         * Cleanup is owner-only. The EXIT trap compares the owner and legacy
         * PID files with `$$` before removing the lock directory.
         */
        private fun watchdogOwnershipLines(
            scriptPath: String,
            pidFile: String,
            lockPath: String,
            onLockHeld: List<String> = listOf("  exit 0")
        ): List<String> = listOf(
            "WATCHDOG_SCRIPT=\"$scriptPath\"",
            "WATCHDOG_PID_FILE=\"$pidFile\"",
            "WATCHDOG_LOCK_DIR=\"$lockPath\"",
            "WATCHDOG_LOCK_OWNER=\"\$WATCHDOG_LOCK_DIR/pid\"",
            "WATCHDOG_LOCK_OWNED=0",
            "",
            "watchdog_pid_matches() {",
            "  CANDIDATE_PID=\"\$1\"",
            "  [ -n \"\$CANDIDATE_PID\" ] || return 1",
            "  case \"\$CANDIDATE_PID\" in *[!0-9]*) return 1 ;; esac",
            "  [ -r \"/proc/\$CANDIDATE_PID/cmdline\" ] || return 1",
            // Not `tr < cmdline`: toybox tr spins forever if the PID exits before its read.
            "  CANDIDATE_CMD=\$(cat \"/proc/\$CANDIDATE_PID/cmdline\" 2>/dev/null | tr '\\000' ' ')",
            // A launcher's `sh -c` payload names this script too; only the watchdog runs it.
            "  case \"\$CANDIDATE_CMD\" in *\" -c \"*) return 1 ;; esac",
            "  printf '%s' \"\$CANDIDATE_CMD\" | grep -F \"\$WATCHDOG_SCRIPT\" >/dev/null 2>&1",
            "}",
            "",
            "acquire_watchdog_lock() {",
            "  if mkdir \"\$WATCHDOG_LOCK_DIR\" 2>/dev/null; then",
            "    if ! echo \$\$ > \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null; then",
            "      rmdir \"\$WATCHDOG_LOCK_DIR\" 2>/dev/null",
            "      return 1",
            "    fi",
            "    if ! echo \$\$ > \"\$WATCHDOG_PID_FILE\" 2>/dev/null; then",
            "      rm -f \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null",
            "      rmdir \"\$WATCHDOG_LOCK_DIR\" 2>/dev/null",
            "      return 1",
            "    fi",
            "    WATCHDOG_LOCK_OWNED=1",
            "    return 0",
            "  fi",
            "  OLD_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  if watchdog_pid_matches \"\$OLD_WPID\"; then",
            "    return 1",
            "  fi",
            "  # Fail closed on an invalid lock. The launcher cleanup path",
            "  # removes it after old watchdog processes have been killed.",
            "  return 1",
            "}",
            "",
            "cleanup_watchdog_lock() {",
            "  [ \"\$WATCHDOG_LOCK_OWNED\" = \"1\" ] || return",
            "  CURRENT_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  if [ \"\$CURRENT_WPID\" = \"\$\$\" ]; then",
            "    rm -f \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null",
            "    rmdir \"\$WATCHDOG_LOCK_DIR\" 2>/dev/null",
            "  fi",
            "  LEGACY_WPID=\$(cat \"\$WATCHDOG_PID_FILE\" 2>/dev/null)",
            "  if [ \"\$LEGACY_WPID\" = \"\$\$\" ]; then",
            "    rm -f \"\$WATCHDOG_PID_FILE\" 2>/dev/null",
            "  fi",
            "  WATCHDOG_LOCK_OWNED=0",
            "}",
            "",
            "trap 'cleanup_watchdog_lock' EXIT",
            "trap 'exit 0' HUP INT TERM",
            "if ! acquire_watchdog_lock; then"
        ) + onLockHeld + listOf(
            "fi"
        )

        /**
         * Telegram-only lock takeover, emitted before [watchdogOwnershipLines]. A lock whose
         * recorded owner is not a live watchdog (dead, empty, or our own reused PID) is taken
         * over; this is race-safe only because every copy calls `watchdog_yields` each loop.
         */
        private fun watchdogTakeoverLines(): List<String> = listOf(
            "steal_stale_watchdog_lock() {",
            "  STALE_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            // An empty owner may be a live copy between mkdir and its PID write.
            "  if [ -z \"\$STALE_WPID\" ] && [ -d \"\$WATCHDOG_LOCK_DIR\" ]; then",
            "    sleep 1",
            "    STALE_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  fi",
            "  [ \"\$STALE_WPID\" != \"\$\$\" ] && watchdog_pid_matches \"\$STALE_WPID\" && return 1",
            "  [ -d \"\$WATCHDOG_LOCK_DIR\" ] || { acquire_watchdog_lock; return \$?; }",
            // Replace only the owner record, atomically: deleting the directory would let a
            // concurrent stealer drop a live owner's lock, leaving the lock naming nobody.
            "  STEAL_TMP=\"\$WATCHDOG_LOCK_DIR.steal.\$\$\"",
            "  echo \$\$ > \"\$STEAL_TMP\" 2>/dev/null || { rm -f \"\$STEAL_TMP\" 2>/dev/null; return 1; }",
            "  mv -f \"\$STEAL_TMP\" \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null || { rm -f \"\$STEAL_TMP\" 2>/dev/null; return 1; }",
            // Last writer wins; an earlier stealer sees a foreign owner here and stands down.
            "  [ \"\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)\" = \"\$\$\" ] || return 1",
            "  echo \$\$ > \"\$WATCHDOG_PID_FILE\" 2>/dev/null",
            "  WATCHDOG_LOCK_OWNED=1",
            "  return 0",
            "}",
            "",
            // An owner seen ONCE may be inside its own exit cleanup, which releases the lock.
            // Standing down to it would leave nobody supervising, so require two sightings.
            "watchdog_owner_live_twice() {",
            "  OWNER_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  [ \"\$OWNER_WPID\" = \"\$\$\" ] && return 1",
            "  watchdog_pid_matches \"\$OWNER_WPID\" || return 1",
            "  sleep 2",
            "  OWNER_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  [ \"\$OWNER_WPID\" = \"\$\$\" ] && return 1",
            "  watchdog_pid_matches \"\$OWNER_WPID\"",
            "}",
            "",
            "watchdog_yields() {",
            "  OWNER_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  [ \"\$OWNER_WPID\" = \"\$\$\" ] && return 1",
            "  watchdog_owner_live_twice && return 0",
            "  steal_stale_watchdog_lock && return 1",
            "  OWNER_WPID=\$(cat \"\$WATCHDOG_LOCK_OWNER\" 2>/dev/null)",
            "  [ \"\$OWNER_WPID\" != \"\$\$\" ] && watchdog_pid_matches \"\$OWNER_WPID\"",
            "}",
            ""
        )

        /**
         * Build the start_acc_sentry.sh watchdog script body. Static so the
         * Telegram bot daemon can emit the SAME watchdog the UI uses. The
         * acc-sentry watchdog is intentionally UNCAPPED (no MAX_RETRIES, no
         * backoff) — see [[feedback_acc_sentry_uncapped_immortal]].
         *
         * Conservative generator used by tests and any legacy caller that has
         * not explicitly selected DiLink 5. Its output remains byte-identical
         * to the pre-health-supervisor watchdog.
         */
        fun buildAccSentryWatchdogScript(
            apkPath: String,
            proxyArgs: String
        ): List<String> = buildAccSentryWatchdogScript(
            apkPath, proxyArgs, false)

        fun buildAccSentryWatchdogScript(
            apkPath: String,
            proxyArgs: String,
            enableDi5HealthSupervision: Boolean
        ): List<String> {
            val lockFile = com.overdrive.app.util.ScratchRoot.path("acc_sentry_daemon.lock")
            val healthFile = com.overdrive.app.util.ScratchRoot.path(
                com.overdrive.app.power.AccSentryHealthMarker.FILE_NAME)
            return listOf(
                "#!/system/bin/sh",
                "# AccSentryDaemon Watchdog Script",
                "APK_PATH=\"$apkPath\"",
                "CLS=\"com.overdrive.app.daemon.AccSentryDaemon\"",
                "PROCESS_NAME=\"$ACC_SENTRY_DAEMON_PROCESS\"",
                "LOG_FILE=\"$ACC_SENTRY_DAEMON_LOG\"",
                "LOCK_FILE=\"$lockFile\"",
                "SENTINEL=\"${com.overdrive.app.util.ScratchRoot.path("acc_sentry_daemon.disabled")}\"",
                // "Vehicle ON only" parked-shutdown marker (ParkedShutdown.MARKER_PATH).
                // Unlike every other watchdog, THIS one does NOT exit on it: acc_sentry_daemon
                // is the parked ACC judge — the park reaper deliberately spares it, it is the
                // only process with a hardware view of ACC while parked, it relights the panel
                // and erases the marker on the real ACC-on. A judge that dies mid-park and is
                // never respawned leaves the car with a dark centre screen and no recovery
                // except a BYD broadcast or a reboot. So the marker only slows the respawn
                // cadence (see the sleep at the bottom of the loop) so a crash-looping daemon
                // cannot keep a parked head unit busy. In onAndOff it exists only after a low-battery cutoff.
                "PARKED=\"${com.overdrive.app.util.ScratchRoot.path("overdrive_parked_shutdown")}\"",
                "PARKED_RESPAWNS=0",
                *(if (enableDi5HealthSupervision) listOf(
                    "HEALTH_FILE=\"$healthFile\"",
                    "HEALTH_STALE_SEC=${com.overdrive.app.power.AccSentryHealthMarker.STALE_AFTER_SECONDS}",
                    "HEALTH_POLL_SEC=${com.overdrive.app.power.AccSentryHealthMarker.WATCHDOG_POLL_SECONDS}",
                    "HEALTH_SUSPEND_GAP_SEC=${com.overdrive.app.power.AccSentryHealthMarker.SUSPEND_GAP_SECONDS}"
                ) else emptyList()).toTypedArray(),
                "PROXY_ARGS=\"$proxyArgs\"",
                *watchdogOwnershipLines(
                    ACC_SENTRY_WATCHDOG_SCRIPT,
                    ACC_SENTRY_WATCHDOG_PID_FILE,
                    ACC_SENTRY_WATCHDOG_LOCK_PATH
                ).toTypedArray(),
                "",
                "/system/bin/device_config put activity_manager max_phantom_processes 2147483647 > /dev/null 2>&1",
                "",
                // Append: ">" erased the previous run's log at every watchdog start,
                // which is every boot. The size guard below bounds the file.
                "echo \"[\$(date)] === WATCHDOG STARTED ===\" >> \$LOG_FILE",
                "",
                "echo \"[\$(date)] Waiting for system boot to complete...\" >> \$LOG_FILE",
                "BOOT_WAIT=0",
                "while [ \"\$(getprop sys.boot_completed)\" != \"1\" ] && [ \$BOOT_WAIT -lt 120 ]; do",
                "  if [ -f \"\$SENTINEL\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user during boot-wait. Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                "  sleep 2",
                "  BOOT_WAIT=\$((BOOT_WAIT + 2))",
                "done",
                "echo \"[\$(date)] Boot completed (waited \${BOOT_WAIT}s)\" >> \$LOG_FILE",
                "",
                "sleep 5",
                "",
                "while true; do",
                // Catch a log left oversized by a previous run before relaunch.
                // Real-time bounding during the daemon's life is done by the
                // poller co-process below (the app_process call blocks until
                // the daemon dies, so a loop-top check alone fires only once
                // per respawn). Both truncate in place — see helper docs.
                *logRotateGuardLines().toTypedArray(),
                "",
                "  if [ -f \"\$SENTINEL\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user (sentinel file exists). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                "",
                "  RESOLVED_APK=\$(pm path com.overdrive.app 2>/dev/null | grep '/base.apk\$' | head -n 1 | sed 's/^package://')",
                "  if [ -n \"\$RESOLVED_APK\" ] && [ -f \"\$RESOLVED_APK\" ]; then APK_PATH=\"\$RESOLVED_APK\"; fi",
                "  echo \"[\$(date)] Starting Daemon from \$APK_PATH...\" >> \"\$LOG_FILE\"",
                *(if (enableDi5HealthSupervision) listOf(
                    "  rm -f \"\$HEALTH_FILE\" \"\$HEALTH_FILE\".tmp.* 2>/dev/null"
                ) else emptyList()).toTypedArray(),
                // Backgrounded so the log poller can supervise it while it runs.
                "  CLASSPATH=\"\$APK_PATH\" app_process \$PROXY_ARGS /system/bin --nice-name=\"\$PROCESS_NAME\" \"\$CLS\" >> \"\$LOG_FILE\" 2>&1 &",
                "  DAEMON_PID=\$!",
                *logRotateCoprocessLines("DAEMON_PID", "ROTATE_PID").toTypedArray(),
                *(if (enableDi5HealthSupervision)
                    accSentryHealthCoprocessLines(
                        "DAEMON_PID", "HEALTH_WATCH_PID")
                else emptyList()).toTypedArray(),
                "  wait \$DAEMON_PID",
                "  EXIT_CODE=\$?",
                "  kill \$ROTATE_PID 2>/dev/null; wait \$ROTATE_PID 2>/dev/null",
                *(if (enableDi5HealthSupervision) listOf(
                    "  kill \$HEALTH_WATCH_PID 2>/dev/null; wait \$HEALTH_WATCH_PID 2>/dev/null",
                    "  rm -f \"\$HEALTH_FILE\" \"\$HEALTH_FILE\".tmp.* 2>/dev/null"
                ) else emptyList()).toTypedArray(),
                "  if [ -f \"\$SENTINEL\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user (sentinel written during shutdown). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                "",
                "  echo \"[\$(date)] Daemon DIED (Code: \$EXIT_CODE). Respawning...\" >> \"\$LOG_FILE\"",
                // SIGKILL/SIGABRT (137/134) doesn't run shutdown hooks, so
                // the daemon's FileLock-backed lock file is left holding
                // the dead PID. Without the rm here, the next app_process
                // invocation hits acquireSingletonLock's PID-cmdline check
                // and refuses to start (returns false → System.exit(1)),
                // entering an infinite respawn loop because exit 1 isn't
                // a healthy-uptime exit either. Cam/Telegram watchdogs
                // already do this; AccSentry missed it.
                "  if [ \$EXIT_CODE -eq 137 ] || [ \$EXIT_CODE -eq 134 ]; then",
                "    rm -f \"\$LOCK_FILE\" 2>/dev/null",
                "  fi",
                // Parked (marker present): the judge must come back, but a crash loop
                // must not keep a sleeping head unit busy (each start-up probes the
                // hardware and may flash the panel). Slow cadence, then very slow.
                // Both back-offs poll the marker every 10 s so that the moment the
                // park ends (marker erased on ACC-on) the judge is back within 10 s
                // instead of at the end of a long sleep.
                "  if [ -f \"\$PARKED\" ]; then",
                "    PARKED_RESPAWNS=\$((PARKED_RESPAWNS + 1))",
                "    if [ \$PARKED_RESPAWNS -gt 5 ]; then",
                "      echo \"[\$(date)] Parked (marker present) — respawn #\$PARKED_RESPAWNS, backing off 5 min\" >> \"\$LOG_FILE\"",
                "      PARK_WAIT=30",
                "    else",
                "      echo \"[\$(date)] Parked (marker present) — respawn #\$PARKED_RESPAWNS in 30s\" >> \"\$LOG_FILE\"",
                "      PARK_WAIT=3",
                "    fi",
                "    while [ \$PARK_WAIT -gt 0 ] && [ -f \"\$PARKED\" ]; do",
                "      sleep 10",
                "      PARK_WAIT=\$((PARK_WAIT - 1))",
                "    done",
                "  else",
                "    PARKED_RESPAWNS=0",
                "    sleep 2",
                "  fi",
                "done"
            )
        }

        /**
         * Build the start_telegram.sh watchdog script body. Same retry
         * policy as cam_daemon (no cap, healthy-uptime reset, monotonic
         * uptime, 60s backoff cap). The Telegram bot daemon was previously
         * spawned bare via `nohup sh -c '<inner>' > log &`; if it crashed,
         * only the in-process 30s health-check covered it — and only when
         * MainActivity was alive. Worst-case downtime was ~12 minutes
         * (ProcessRevivalReceiver alarm → revive → next health-check tick).
         * With this watchdog, recovery is seconds.
         *
         * Single owner: the app and AccSentry can deploy it concurrently, and two live
         * copies SIGKILL each other's daemon forever, so a non-owner exits.
         */
        fun buildTelegramWatchdogScript(apkPath: String, proxyArgs: String): List<String> {
            // Backgrounded (trailing &) so the log poller can supervise it
            // while it runs; $! is captured into DAEMON_PID below.
            val appProcessLine =
                "  CLASSPATH=\"\$APK_PATH\" app_process " +
                "${proxyArgs}/system/bin " +
                "--nice-name=$TELEGRAM_DAEMON_PROCESS " +
                "com.overdrive.app.daemon.TelegramBotDaemon >> \"\$LOG_FILE\" 2>&1 &"
            val yieldCheck = listOf(
                "  if watchdog_yields; then",
                "    echo \"[\$(date)] Watchdog PID \$OWNER_WPID owns supervision. Exiting duplicate watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi"
            )

            return listOf(
                "#!/system/bin/sh",
                "# TelegramBotDaemon Watchdog Script",
                "LOG_FILE=\"$TELEGRAM_DAEMON_LOG\"",
                "LOCK_FILE=\"${com.overdrive.app.util.ScratchRoot.path("telegram_bot_daemon.lock")}\"",
                "SENTINEL=\"${com.overdrive.app.util.ScratchRoot.path("telegram_bot_daemon.disabled")}\"",
                "PARKED=\"${com.overdrive.app.util.ScratchRoot.path("overdrive_parked_shutdown")}\"",
                "APK_PATH=\"$apkPath\"",
                "RETRY_COUNT=0",
                "HEALTHY_UPTIME_SEC=300",
                *watchdogTakeoverLines().toTypedArray(),
                *watchdogOwnershipLines(
                    TELEGRAM_WATCHDOG_SCRIPT,
                    TELEGRAM_WATCHDOG_PID_FILE,
                    TELEGRAM_WATCHDOG_LOCK_PATH,
                    // Exit only for a live owner; a takeover lost to a concurrent copy is retried.
                    onLockHeld = listOf(
                        "  WATCHDOG_TRIES=0",
                        "  until steal_stale_watchdog_lock; do",
                        "    WATCHDOG_TRIES=\$((WATCHDOG_TRIES + 1))",
                        "    if [ \$WATCHDOG_TRIES -ge 5 ] || watchdog_owner_live_twice; then",
                        "      echo \"[\$(date)] Watchdog lock not acquired (owner PID \$OWNER_WPID). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                        "      exit 0",
                        "    fi",
                        "    sleep 1",
                        "  done"
                    )
                ).toTypedArray(),
                "",
                "while true; do",
                *yieldCheck.toTypedArray(),
                // Catch a log left oversized by a previous run before relaunch;
                // real-time bounding is the poller co-process below.
                *logRotateGuardLines().toTypedArray(),
                "  if [ -f \"\$SENTINEL\" ] || [ -f \"\$PARKED\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user (sentinel file exists). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                // An update replaces the APK path; the loop text keeps the one it was deployed with.
                // Resolve only when the path is gone (an update moved it): the lookup can block on
                // binder, and this runs while holding the lock, so it is also time-bounded. `cmd`
                // directly, not `pm`: pm is a non-exec wrapper, so timeout would miss the worker.
                "  if [ ! -f \"\$APK_PATH\" ]; then",
                "    RESOLVED_APK=\$(timeout -k 2 10 cmd package path com.overdrive.app 2>/dev/null | grep '/base.apk\$' | head -n 1 | sed 's/^package://')",
                "    [ -f \"\$RESOLVED_APK\" ] || RESOLVED_APK=\$(ls /data/app/*/com.overdrive.app*/base.apk 2>/dev/null | head -n 1)",
                "    [ -f \"\$RESOLVED_APK\" ] || RESOLVED_APK=\$(ls /data/app/com.overdrive.app*/base.apk 2>/dev/null | head -n 1)",
                "    if [ -n \"\$RESOLVED_APK\" ] && [ -f \"\$RESOLVED_APK\" ]; then APK_PATH=\"\$RESOLVED_APK\"; fi",
                "  fi",
                // Spawning against a missing classpath only burns a restart per minute.
                "  if [ ! -f \"\$APK_PATH\" ]; then",
                "    echo \"[\$(date)] APK \$APK_PATH missing and pm path unavailable; waiting 60s\" >> \"\$LOG_FILE\"",
                "    sleep 60",
                "    continue",
                "  fi",
                "  echo \"[\$(date)] Starting TelegramBotDaemon...\" >> \"\$LOG_FILE\"",
                "  START_EPOCH=\$(awk '{print int(\$1)}' /proc/uptime 2>/dev/null || date +%s)",
                "",
                appProcessLine,
                "  DAEMON_PID=\$!",
                *logRotateCoprocessLines("DAEMON_PID", "ROTATE_PID").toTypedArray(),
                "  wait \$DAEMON_PID",
                "  EXIT_CODE=\$?",
                "  kill \$ROTATE_PID 2>/dev/null; wait \$ROTATE_PID 2>/dev/null",
                // A duplicate's daemon dies to the owner's: leave before touching LOCK_FILE.
                *yieldCheck.toTypedArray(),
                "  END_EPOCH=\$(awk '{print int(\$1)}' /proc/uptime 2>/dev/null || date +%s)",
                "  UPTIME_SEC=\$((END_EPOCH - START_EPOCH))",
                "  if [ \$UPTIME_SEC -lt 0 ]; then UPTIME_SEC=0; fi",
                "  if [ -f \"\$SENTINEL\" ] || [ -f \"\$PARKED\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user (sentinel written during shutdown). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                "  if [ \$EXIT_CODE -eq 0 ]; then",
                "    echo \"[\$(date)] Daemon exited cleanly (code 0), restarting in 10s...\" >> \"\$LOG_FILE\"",
                "    RETRY_COUNT=0",
                "    sleep 10",
                "  else",
                "    if [ \$UPTIME_SEC -ge \$HEALTHY_UPTIME_SEC ] && [ \$RETRY_COUNT -gt 0 ]; then",
                "      echo \"[\$(date)] Daemon ran healthy for \${UPTIME_SEC}s before exit \$EXIT_CODE — resetting retry counter\" >> \"\$LOG_FILE\"",
                "      RETRY_COUNT=0",
                "    fi",
                "    RETRY_COUNT=\$((RETRY_COUNT + 1))",
                "    DELAY=\$((RETRY_COUNT * 3))",
                "    if [ \$DELAY -gt 60 ]; then DELAY=60; fi",
                "    echo \"[\$(date)] Daemon exited with code \$EXIT_CODE after \${UPTIME_SEC}s (attempt \$RETRY_COUNT), retrying in \${DELAY}s...\" >> \"\$LOG_FILE\"",
                "    if [ \$EXIT_CODE -eq 137 ] || [ \$EXIT_CODE -eq 134 ]; then",
                "      rm -f \"\$LOCK_FILE\" 2>/dev/null",
                "    fi",
                "    sleep \$DELAY",
                "  fi",
                "done"
            )
        }

        /**
         * Build the start_cam_daemon.sh watchdog script body. Static so the
         * Telegram bot daemon — which lives in a separate process and can't
         * easily own a DaemonLauncher instance — can emit the SAME watchdog
         * the UI uses, instead of an old retry-policy variant. See
         * [[feedback_watchdog_no_retry_cap]] for the no-cap rationale.
         */
        fun buildCamDaemonWatchdogScript(
                apkPath: String,
                nativeLibDir: String,
                outputDir: String,
                proxyArgs: String
        ): List<String> {
            // Backgrounded (trailing &) so the log poller can supervise it
            // while it runs; $! is captured into DAEMON_PID below. The cam
            // daemon is the highest-volume stdout logger, so real-time
            // bounding of cam_daemon.log (the UI-shown file) matters most here.
            val appProcessLine =
                "  CLASSPATH=${cameraClasspathPrefix()}$apkPath app_process " +
                "-Djava.library.path=$nativeLibDir:/system/lib64:/vendor/lib64:/product/lib64:/odm/lib64 " +
                com.overdrive.app.daemon.DaemonHeap.launchArgs(android.os.Build.VERSION.SDK_INT) +
                "${proxyArgs}/system/bin " +
                "--nice-name=$CAMERA_DAEMON_PROCESS " +
                "com.overdrive.app.daemon.CameraDaemon " +
                "$outputDir $nativeLibDir >> \"\$LOG_FILE\" 2>&1 &"

            return listOf(
                "#!/system/bin/sh",
                "# CameraDaemon Watchdog Script",
                "LOG_FILE=\"$CAMERA_DAEMON_LOG\"",
                "LOCK_FILE=\"${com.overdrive.app.util.ScratchRoot.path("camera_daemon.lock")}\"",
                "SENTINEL=\"${com.overdrive.app.util.ScratchRoot.path("camera_daemon.disabled")}\"",
                "PARKED=\"${com.overdrive.app.util.ScratchRoot.path("overdrive_parked_shutdown")}\"",
                "RETRY_COUNT=0",
                "HEALTHY_UPTIME_SEC=300",
                *watchdogOwnershipLines(
                    CAMERA_WATCHDOG_SCRIPT,
                    CAMERA_WATCHDOG_PID_FILE,
                    CAMERA_WATCHDOG_LOCK_PATH
                ).toTypedArray(),
                "",
                "while true; do",
                // Catch a log left oversized by a previous run before relaunch;
                // real-time bounding is the poller co-process below.
                *logRotateGuardLines().toTypedArray(),
                "  if [ -f \"\$SENTINEL\" ] || [ -f \"\$PARKED\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user (sentinel file exists). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                "  echo \"[\$(date)] Starting CameraDaemon...\" >> \"\$LOG_FILE\"",
                "  START_EPOCH=\$(awk '{print int(\$1)}' /proc/uptime 2>/dev/null || date +%s)",
                "",
                appProcessLine,
                "  DAEMON_PID=\$!",
                *logRotateCoprocessLines("DAEMON_PID", "ROTATE_PID").toTypedArray(),
                "  wait \$DAEMON_PID",
                "  EXIT_CODE=\$?",
                "  kill \$ROTATE_PID 2>/dev/null; wait \$ROTATE_PID 2>/dev/null",
                "  END_EPOCH=\$(awk '{print int(\$1)}' /proc/uptime 2>/dev/null || date +%s)",
                "  UPTIME_SEC=\$((END_EPOCH - START_EPOCH))",
                "  if [ \$UPTIME_SEC -lt 0 ]; then UPTIME_SEC=0; fi",
                "  export OD_PREVIOUS_CAMERA_EXIT=\$DAEMON_PID,\$EXIT_CODE,\$UPTIME_SEC",
                "  if [ -f \"\$SENTINEL\" ] || [ -f \"\$PARKED\" ]; then",
                "    echo \"[\$(date)] Daemon disabled by user (sentinel written during shutdown). Exiting watchdog.\" >> \"\$LOG_FILE\"",
                "    exit 0",
                "  fi",
                "  if [ \$EXIT_CODE -eq 0 ]; then",
                "    echo \"[\$(date)] Daemon exited cleanly (code 0), restarting in 10s...\" >> \"\$LOG_FILE\"",
                "    RETRY_COUNT=0",
                "    sleep 10",
                "  else",
                "    if [ \$UPTIME_SEC -ge \$HEALTHY_UPTIME_SEC ] && [ \$RETRY_COUNT -gt 0 ]; then",
                "      echo \"[\$(date)] Daemon ran healthy for \${UPTIME_SEC}s before exit \$EXIT_CODE — resetting retry counter\" >> \"\$LOG_FILE\"",
                "      RETRY_COUNT=0",
                "    fi",
                "    RETRY_COUNT=\$((RETRY_COUNT + 1))",
                "    DELAY=\$((RETRY_COUNT * 3))",
                "    if [ \$DELAY -gt 60 ]; then DELAY=60; fi",
                "    echo \"[\$(date)] Daemon exited with code \$EXIT_CODE after \${UPTIME_SEC}s (attempt \$RETRY_COUNT), retrying in \${DELAY}s...\" >> \"\$LOG_FILE\"",
                "    if [ \$EXIT_CODE -eq 137 ] || [ \$EXIT_CODE -eq 134 ]; then",
                "      rm -f \"\$LOCK_FILE\" 2>/dev/null",
                "    fi",
                "    sleep \$DELAY",
                "  fi",
                "done"
            )
        }
    }
    
    interface LaunchCallback {
        fun onLog(message: String)
        fun onLaunched()
        fun onError(error: String)
    }
    
    /**
     * Get JVM proxy arguments from system settings.
     * This allows app_process daemons to honor the Android system's Global Proxy settings.
     */
    private fun getProxyArgs(): String {
        val sb = StringBuilder()
        try {
            // Read Global HTTP Proxy (standard for WiFi/Ethernet)
            val globalProxy = Settings.Global.getString(context.contentResolver, Settings.Global.HTTP_PROXY)
            if (!globalProxy.isNullOrEmpty()) {
                val parts = globalProxy.split(":")
                if (parts.isNotEmpty()) {
                    val host = parts[0]
                    val port = if (parts.size > 1) parts[1] else "8080"
                    
                    // Add HTTP and HTTPS proxy flags
                    sb.append("-Dhttp.proxyHost=$host ")
                    sb.append("-Dhttp.proxyPort=$port ")
                    sb.append("-Dhttps.proxyHost=$host ")
                    sb.append("-Dhttps.proxyPort=$port ")
                    // Essential: Bypass proxy for localhost to avoid loopbacks
                    sb.append("-Dhttp.nonProxyHosts=\"localhost|127.*|[::1]\" ")
                    
                    logManager.debug(TAG, "Proxy args: host=$host, port=$port")
                }
            }
        } catch (e: Exception) {
            logManager.warn(TAG, "Failed to read proxy settings: ${e.message}")
        }
        return sb.toString()
    }
    
    /**
     * Launch the CameraDaemon via ADB shell.
     * The daemon will run independently of this app as shell user (UID 2000).
    */
    fun launchCameraDaemon(outputDir: String, nativeLibDir: String, callback: LaunchCallback) {
        // Prevent concurrent launch attempts (self-healing: a stale guard from a
        // dropped callback expires after LAUNCH_GUARD_TIMEOUT_MS instead of
        // wedging every future launch).
        if (guardHeld(cameraLaunchStartedAt)) {
            logManager.info(TAG, "CameraDaemon launch already in progress, skipping")
            callback.onLog("Launch already in progress")
            callback.onLaunched()
            return
        }
        cameraLaunchStartedAt = System.currentTimeMillis()
        
        logManager.info(TAG, "Launching CameraDaemon...")
        callback.onLog("Launching CameraDaemon...")
        
        // Check if already running using isDaemonRunning (handles zombies properly)
        isDaemonRunning(CAMERA_DAEMON_PROCESS) { isRunning ->
            if (isRunning) {
                logManager.info(TAG, "CameraDaemon already running")
                callback.onLog("CameraDaemon already running")
                // Clear the disable sentinel synchronously (in the rm's own
                // onSuccess callback) BEFORE reporting success. If we fired
                // onLaunched() before the rm landed, a daemon exit racing
                // the rm could let the watchdog gate-2 see the still-present
                // sentinel and exit 0 — silent permanent stop. With the rm
                // gated, the caller sees "running" only once the sentinel
                // is actually gone.
                adbShellExecutor.execute(
                    command = "rm -f /data/local/tmp/camera_daemon.disabled 2>/dev/null; echo done",
                    callback = object : AdbShellExecutor.ShellCallback {
                        override fun onSuccess(o: String) {
                            callback.onLaunched()
                            cameraLaunchStartedAt = 0L
                        }
                        override fun onError(e: String) {
                            // rm failure is non-fatal but log it — better to
                            // proceed than wedge the launcher.
                            logManager.warn(TAG, "Sentinel rm failed on already-running short-circuit: $e")
                            callback.onLaunched()
                            cameraLaunchStartedAt = 0L
                        }
                    }
                )
            } else {
                launchCameraDaemonInternal(outputDir, nativeLibDir, object : LaunchCallback {
                    override fun onLog(message: String) = callback.onLog(message)
                    override fun onLaunched() {
                        cameraLaunchStartedAt = 0L
                        callback.onLaunched()
                    }
                    override fun onError(error: String) {
                        cameraLaunchStartedAt = 0L
                        callback.onError(error)
                    }
                })
            }
        }
    }
    
    private fun launchCameraDaemonInternal(outputDir: String, nativeLibDir: String, callback: LaunchCallback) {
        val apkPath = context.applicationInfo.sourceDir
        val proxyArgs = getProxyArgs()
        val scriptPath = com.overdrive.app.util.ScratchRoot.path("start_cam_daemon.sh")
        
        logManager.debug(TAG, "Deploying CameraDaemon watchdog script...")
        callback.onLog("Deploying watchdog script...")
        
        // Step 1: Kill old processes and clean up.
        // Use script-via-tmpfile so toybox `pkill -f 'cam_daemon'` can't
        // self-match the calling shell's argv. Order: clear sentinel,
        // remove the deployable script, kill the old owner, settle, then
        // remove daemon + watchdog ownership artifacts. Ownership cleanup
        // stays AFTER the kill so no second watchdog can acquire while the
        // old shell is still alive.
        val cleanupScript = buildString {
            append("rm -f /data/local/tmp/camera_daemon.disabled 2>/dev/null\n")
            append("rm -f $scriptPath 2>/dev/null\n")
            append(psAwkKillLine("cam_daemon"))
            append("killall -9 $CAMERA_DAEMON_PROCESS 2>/dev/null\n")
            append("sleep 1\n")
            append("rm -f /data/local/tmp/camera_daemon.lock $CAMERA_WATCHDOG_PID_FILE 2>/dev/null\n")
            append("rm -rf $CAMERA_WATCHDOG_LOCK_PATH 2>/dev/null\n")
            append("echo done\n")
        }

        adbShellExecutor.executeScript(
            scriptBody = cleanupScript,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    callback.onLog("Old processes cleaned up, writing script...")
                    writeCamDaemonScript(apkPath, proxyArgs, outputDir, nativeLibDir, scriptPath, callback)
                }
                
                override fun onError(error: String) {
                    callback.onLog("Writing script...")
                    writeCamDaemonScript(apkPath, proxyArgs, outputDir, nativeLibDir, scriptPath, callback)
                }
            }
        )
    }
    
    private fun writeCamDaemonScript(
        apkPath: String, proxyArgs: String, outputDir: String, nativeLibDir: String,
        scriptPath: String, callback: LaunchCallback
    ) {
        // Single source of truth for the watchdog body lives in the companion
        // (buildCamDaemonWatchdogScript) so the Telegram bot daemon can emit
        // the same script. See [[feedback_watchdog_no_retry_cap]].
        val scriptLines = buildCamDaemonWatchdogScript(apkPath, nativeLibDir, outputDir, proxyArgs)

        val writeCmd = buildWatchdogScriptWriteCommand(scriptPath, scriptLines)
        
        adbShellExecutor.execute(
            command = writeCmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "CameraDaemon script written successfully")
                    callback.onLog("Script ready, launching...")
                    launchCamDaemonScript(scriptPath, callback)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to write daemon script: $error")
                    callback.onLog("Script write failed, using fallback...")
                    launchCamDaemonFallback(callback)
                }
            }
        )
    }
    
    private fun launchCamDaemonScript(scriptPath: String, callback: LaunchCallback) {
        val launchCmd = "nohup sh $scriptPath > /dev/null 2>&1 &"
        
        adbShellExecutor.execute(
            command = launchCmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "CameraDaemon watchdog launched")
                    callback.onLog("Watchdog active. Verifying daemon...")
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyDaemonRunning(CAMERA_DAEMON_PROCESS, "CameraDaemon", CAMERA_DAEMON_LOG, callback)
                    }, 1500)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to launch watchdog: $error")
                    callback.onLog("Watchdog launch failed, using fallback...")
                    launchCamDaemonFallback(callback)
                }
            }
        )
    }
    
    /**
     * Fallback: Launch CameraDaemon directly without watchdog (original simple method).
     * This path has no watchdog ownership lock, so it must not add a second daemon.
     */
    private fun launchCamDaemonFallback(callback: LaunchCallback) {
        adbShellExecutor.execute(
            command = "ps -A | grep -w $CAMERA_DAEMON_PROCESS | grep -v grep",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim().isNotEmpty()) {
                        logManager.info(TAG, "CameraDaemon already running: ${output.trim()}")
                        callback.onLog("CameraDaemon already running")
                        callback.onLaunched()
                        return
                    }
                    launchCamDaemonFallbackInternal(callback)
                }

                override fun onError(error: String) {
                    launchCamDaemonFallbackInternal(callback)
                }
            }
        )
    }

    private fun launchCamDaemonFallbackInternal(callback: LaunchCallback) {
        val apkPath = context.applicationInfo.sourceDir
        val proxyArgs = getProxyArgs()
        val outputDir = context.getExternalFilesDir(null)?.absolutePath ?: context.filesDir.absolutePath
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        
        val innerCmd = buildString {
            append("CLASSPATH=${cameraClasspathPrefix()}$apkPath ")
            append("app_process ")
            append("-Djava.library.path=$nativeLibDir:/system/lib64:/vendor/lib64:/product/lib64:/odm/lib64 ")
            append(com.overdrive.app.daemon.DaemonHeap.launchArgs(android.os.Build.VERSION.SDK_INT))
            append(proxyArgs)
            append("/system/bin ")
            append("--nice-name=$CAMERA_DAEMON_PROCESS ")
            append("com.overdrive.app.daemon.CameraDaemon ")
            append("$outputDir ")
            append("$nativeLibDir")
        }
        
        // Append, not truncate: a live daemon's O_APPEND fd on the same file would
        // otherwise be left writing past a reset offset.
        val cmd = "nohup sh -c '$innerCmd' >> $CAMERA_DAEMON_LOG 2>&1 &"
        
        adbShellExecutor.execute(
            command = cmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "CameraDaemon launched (fallback, no watchdog)")
                    callback.onLog("Launch command sent, verifying...")
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyDaemonRunning(CAMERA_DAEMON_PROCESS, "CameraDaemon", CAMERA_DAEMON_LOG, callback)
                    }, 1500)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to launch CameraDaemon: $error")
                    callback.onError(strings.getString(R.string.cloudflared_error_spawn_failed, error))
                }
            }
        )
    }
    
    /**
     * Launch the SentryDaemon via ADB shell.
     * Monitors ACC state and manages recording/location services.
     */
    fun launchSentryDaemon(callback: LaunchCallback) {
        logManager.info(TAG, "Launching SentryDaemon...")
        callback.onLog("Launching SentryDaemon...")
        
        // Use word boundary to avoid matching acc_sentry_daemon
        adbShellExecutor.execute(
            command = "ps -A | grep -w $SENTRY_DAEMON_PROCESS | grep -v grep | grep -v acc_",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim().isNotEmpty()) {
                        logManager.info(TAG, "SentryDaemon already running: ${output.trim()}")
                        callback.onLog("SentryDaemon already running")
                        callback.onLaunched()
                        return
                    }
                    launchSentryDaemonInternal(callback)
                }
                
                override fun onError(error: String) {
                    launchSentryDaemonInternal(callback)
                }
            }
        )
    }
    
    private fun launchSentryDaemonInternal(callback: LaunchCallback) {
        callback.onLog("Granting bodywork permissions...")
        grantBodyworkPermissions(callback) {
            val apkPath = context.applicationInfo.sourceDir
            val proxyArgs = getProxyArgs()
            
            val innerCmd = buildString {
                append("CLASSPATH=$apkPath ")
                append("app_process ")
                append(proxyArgs)
                append("/system/bin ")
                append("--nice-name=$SENTRY_DAEMON_PROCESS ")
                append("com.overdrive.app.daemon.SentryDaemon")
            }
            
            logManager.debug(TAG, "SentryDaemon command: $innerCmd")
            callback.onLog("Executing daemon launch command...")
            
            // Try privileged shell first (UID 1000) for better permissions
            if (USE_PRIVILEGED_SHELL_FOR_SENTRY) {
                callback.onLog("Checking privileged shell availability...")
                
                // Use ADB to check if port 1234 is open and running as UID 1000
                adbShellExecutor.execute(
                    command = "echo 'id' | nc localhost 1234 2>/dev/null | head -1",
                    callback = object : AdbShellExecutor.ShellCallback {
                        override fun onSuccess(output: String) {
                            if (output.contains("uid=1000")) {
                                logManager.info(TAG, "Privileged shell available (UID 1000 confirmed)")
                                callback.onLog("Using privileged shell (UID 1000)...")
                                // UID 1000 can write to /data/system, redirect logs there
                                val privCmd = "nohup sh -c '$innerCmd' >> $SENTRY_DAEMON_LOG_SYSTEM 2>&1 &"
                                launchSentryDaemonViaPrivilegedShell(privCmd, innerCmd, callback)
                            } else if (output.contains("uid=")) {
                                logManager.warn(TAG, "Shell available but not UID 1000: $output")
                                callback.onLog("Shell not UID 1000, using ADB shell...")
                                val adbCmd = "nohup sh -c '$innerCmd' >> $SENTRY_DAEMON_LOG 2>&1 &"
                                launchSentryDaemonViaAdb(adbCmd, callback)
                            } else {
                                logManager.info(TAG, "Privileged shell not available, using ADB shell")
                                callback.onLog("Privileged shell not available, using ADB shell...")
                                val adbCmd = "nohup sh -c '$innerCmd' >> $SENTRY_DAEMON_LOG 2>&1 &"
                                launchSentryDaemonViaAdb(adbCmd, callback)
                            }
                        }
                        
                        override fun onError(error: String) {
                            logManager.info(TAG, "Privileged shell check failed: $error, using ADB shell")
                            callback.onLog("Using ADB shell...")
                            val adbCmd = "nohup sh -c '$innerCmd' >> $SENTRY_DAEMON_LOG 2>&1 &"
                            launchSentryDaemonViaAdb(adbCmd, callback)
                        }
                    }
                )
            } else {
                val adbCmd = "nohup sh -c '$innerCmd' >> $SENTRY_DAEMON_LOG 2>&1 &"
                launchSentryDaemonViaAdb(adbCmd, callback)
            }
        }
    }
    
    /**
     * Launch SentryDaemon via privileged shell (UID 1000).
     * This gives the daemon system-level privileges for better access to BYD services.
     */
    private fun launchSentryDaemonViaPrivilegedShell(cmd: String, innerCmd: String, callback: LaunchCallback) {
        // Escape single quotes for piping through nc
        // Replace ' with '\'' (end quote, escaped quote, start quote)
        val escapedCmd = cmd.replace("'", "'\\''")
        val ncCmd = "echo '$escapedCmd' | nc localhost 1234"
        
        logManager.debug(TAG, "Executing SentryDaemon via privileged shell: $ncCmd")
        
        adbShellExecutor.execute(
            command = ncCmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "SentryDaemon launch via privileged shell: $output")
                    callback.onLog("Launch command sent via privileged shell (UID 1000), verifying...")
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        // Check both possible log locations
                        verifySentryDaemonRunning(callback)
                    }, 2000)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Privileged shell launch failed: $error, falling back to ADB")
                    callback.onLog("Privileged shell failed, using ADB shell...")
                    val adbCmd = "nohup sh -c '$innerCmd' >> $SENTRY_DAEMON_LOG 2>&1 &"
                    launchSentryDaemonViaAdb(adbCmd, callback)
                }
            }
        )
    }
    
    /**
     * Launch SentryDaemon via ADB shell (UID 2000).
     * Fallback method when privileged shell is not available.
     */
    private fun launchSentryDaemonViaAdb(cmd: String, callback: LaunchCallback) {
        logManager.debug(TAG, "Executing SentryDaemon via ADB: $cmd")
        
        adbShellExecutor.execute(
            command = cmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "SentryDaemon launch command sent via ADB")
                    callback.onLog("Launch command sent via ADB shell (UID 2000), verifying...")
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifySentryDaemonRunning(callback)
                    }, 2000)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to launch SentryDaemon: $error")
                    callback.onError(strings.getString(R.string.cloudflared_error_spawn_failed, error))
                }
            }
        )
    }
    
    /**
     * Verify SentryDaemon is running and report its UID.
     */
    private fun verifySentryDaemonRunning(callback: LaunchCallback) {
        // First check if process is running and get its UID
        // Use grep -v acc_ to exclude acc_sentry_daemon
        adbShellExecutor.execute(
            command = "ps -A -o PID,UID,ARGS | grep -w $SENTRY_DAEMON_PROCESS | grep -v grep | grep -v acc_ | head -1",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim().isNotEmpty()) {
                        // Parse PID and UID from output
                        val parts = output.trim().split(Regex("\\s+"))
                        val pid = parts.getOrNull(0) ?: "?"
                        val uid = parts.getOrNull(1) ?: "?"
                        
                        val uidName = when (uid) {
                            "1000" -> "system"
                            "2000" -> "shell"
                            "0" -> "root"
                            else -> "uid=$uid"
                        }
                        
                        logManager.info(TAG, "SentryDaemon running with PID: $pid, UID: $uid ($uidName)")
                        callback.onLog("SentryDaemon running with PID: $pid as $uidName")
                        callback.onLaunched()
                    } else {
                        // Process not found, check logs
                        checkSentryDaemonLogs(callback)
                    }
                }
                
                override fun onError(error: String) {
                    checkSentryDaemonLogs(callback)
                }
            }
        )
    }
    
    /**
     * Check SentryDaemon logs from both possible locations.
     */
    private fun checkSentryDaemonLogs(callback: LaunchCallback) {
        // Check both log locations:
        // - /data/data/com.android.providers.settings/sentry_daemon.log (UID 1000)
        // - /data/local/tmp/sentry_daemon.log (UID 2000)
        adbShellExecutor.execute(
            command = "cat $SENTRY_DAEMON_LOG_SYSTEM 2>/dev/null | tail -30; cat $SENTRY_DAEMON_LOG 2>/dev/null | tail -30",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(logContent: String) {
                    if (logContent.trim().isNotEmpty()) {
                        logManager.error(TAG, "SentryDaemon failed to start. Log: $logContent")
                        callback.onError(strings.getString(R.string.daemon_err_failed_to_start_log, "SentryDaemon", logContent))
                    } else {
                        logManager.error(TAG, "SentryDaemon process not found and no log output")
                        callback.onError(strings.getString(R.string.daemon_err_process_not_found, "SentryDaemon"))
                    }
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "SentryDaemon process not found and couldn't read log: $error")
                    callback.onError(strings.getString(R.string.daemon_err_process_not_found, "SentryDaemon"))
                }
            }
        )
    }
    
    /**
     * Launch the AccSentryDaemon via ADB shell (UID 2000).
     * 
     * This daemon handles:
     * - ACC state monitoring
     * - Screen control (input keyevent) - MUST run as UID 2000
     * - Surveillance enable/disable
     * 
     * System whitelisting is handled by SentryDaemon (UID 1000) separately.
     */
    fun launchAccSentryDaemon(callback: LaunchCallback) {
        // Prevent concurrent launch attempts (self-healing timestamped guard;
        // see launchCameraDaemon for the dropped-callback rationale).
        if (guardHeld(accSentryLaunchStartedAt)) {
            logManager.info(TAG, "AccSentryDaemon launch already in progress, skipping")
            callback.onLog("Launch already in progress")
            callback.onLaunched()
            return
        }
        accSentryLaunchStartedAt = System.currentTimeMillis()
        
        logManager.info(TAG, "Launching AccSentryDaemon (UID 2000)...")
        callback.onLog("Launching AccSentryDaemon (UID 2000 for screen control)...")
        
        // Check if daemon or watchdog process is running
        adbShellExecutor.execute(
            command = "ps -A | grep -E '($ACC_SENTRY_DAEMON_PROCESS|start_acc_sentry)' | grep -v grep",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    val hasDaemon = output.contains(ACC_SENTRY_DAEMON_PROCESS)
                    val hasWatchdog = output.contains("start_acc_sentry")
                    
                    if (hasDaemon || hasWatchdog) {
                        // Clear the disable sentinel synchronously on the
                        // already-running path: report success only after
                        // the rm has landed, so a daemon exit racing the rm
                        // can't let the watchdog gate-2 see a still-present
                        // sentinel and exit 0 (silent permanent stop).
                        val statusMsg = if (hasDaemon) "AccSentryDaemon already running"
                                         else "Watchdog active, daemon will respawn"
                        if (hasDaemon) {
                            logManager.info(TAG, "AccSentryDaemon already running")
                        } else {
                            logManager.info(TAG, "Watchdog process running - daemon will spawn")
                        }
                        callback.onLog(statusMsg)
                        adbShellExecutor.execute(
                            command = "rm -f /data/local/tmp/acc_sentry_daemon.disabled 2>/dev/null; echo done",
                            callback = object : AdbShellExecutor.ShellCallback {
                                override fun onSuccess(o: String) {
                                    callback.onLaunched()
                                    accSentryLaunchStartedAt = 0L
                                }
                                override fun onError(e: String) {
                                    logManager.warn(TAG, "Sentinel rm failed on already-running short-circuit: $e")
                                    callback.onLaunched()
                                    accSentryLaunchStartedAt = 0L
                                }
                            }
                        )
                        return
                    }
                    
                    launchAccSentryDaemonInternal(callback)
                }
                
                override fun onError(error: String) {
                    launchAccSentryDaemonInternal(callback)
                }
            }
        )
    }

    /**
     * Replace the ACC watchdog after the camera daemon commits a vehicle-mode
     * transition. The deployed script is mode-specific, so this deliberately
     * bypasses [launchAccSentryDaemon]'s already-running fast path.
     *
     * The caller supplies the committed mode explicitly. This avoids re-reading
     * a process-local selector after asynchronous cleanup has begun.
     */
    fun redeployAccSentryDaemonForVehicleMode(
        enableDi5HealthSupervision: Boolean,
        callback: LaunchCallback
    ) {
        if (guardHeld(accSentryLaunchStartedAt)) {
            callback.onError(strings.getString(R.string.daemon_err_launch_in_progress, "AccSentryDaemon"))
            return
        }
        accSentryLaunchStartedAt = System.currentTimeMillis()

        val selectedMode =
            if (enableDi5HealthSupervision) "DiLink 5" else "legacy"
        logManager.info(
            TAG,
            "Redeploying AccSentryDaemon watchdog for committed $selectedMode mode")
        callback.onLog("Reconciling ACC watchdog for $selectedMode mode...")

        adbShellExecutor.executeScript(
            scriptBody = buildAccSentryModeSyncCleanupScript(),
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    when {
                        output.contains("MODE_SYNC_SKIPPED_DISABLED") -> {
                            accSentryLaunchStartedAt = 0L
                            callback.onLog(
                                "ACC watchdog mode sync skipped: daemon manually stopped")
                            callback.onLaunched()
                        }
                        output.contains("MODE_SYNC_SKIPPED_PARKED") -> {
                            accSentryLaunchStartedAt = 0L
                            callback.onLog(
                                "ACC watchdog mode sync skipped: parked shutdown active")
                            callback.onLaunched()
                        }
                        output.contains("MODE_SYNC_REDEPLOY_READY") -> {
                            val apkPath = context.applicationInfo.sourceDir
                            val proxyArgs = getProxyArgs()
                            val scriptPath =
                                com.overdrive.app.util.ScratchRoot.path(
                                    "start_acc_sentry.sh")
                            writeWatchdogScript(
                                apkPath,
                                proxyArgs,
                                scriptPath,
                                callback,
                                enableDi5HealthSupervision,
                                allowBareFallback = false)
                        }
                        else -> {
                            accSentryLaunchStartedAt = 0L
                            callback.onError(
                                "ACC watchdog mode-sync cleanup returned no readiness marker")
                        }
                    }
                }

                override fun onError(error: String) {
                    accSentryLaunchStartedAt = 0L
                    callback.onError(
                        "ACC watchdog mode-sync cleanup failed: $error")
                }
            }
        )
    }
    
    private fun launchAccSentryDaemonInternal(callback: LaunchCallback) {
        val apkPath = context.applicationInfo.sourceDir
        val proxyArgs = getProxyArgs()
        val watchdogScriptPath = com.overdrive.app.util.ScratchRoot.path("start_acc_sentry.sh")
        val lockFilePath = com.overdrive.app.util.ScratchRoot.path("acc_sentry_daemon.lock")
        
        logManager.debug(TAG, "Deploying Immortal Watchdog Script for AccSentryDaemon...")
        callback.onLog("Deploying watchdog script via ADB (UID 2000)...")
        
        // Use script-via-tmpfile so toybox `pkill -f 'acc_sentry'` can't
        // self-match the calling shell's argv. Order: clear sentinel,
        // remove the deployable script, kill the old owner, settle, then
        // remove daemon + watchdog ownership artifacts.
        val cleanupScript = buildString {
            append("rm -f /data/local/tmp/acc_sentry_daemon.disabled 2>/dev/null\n")
            append("rm -f $watchdogScriptPath 2>/dev/null\n")
            append(psAwkKillLine("acc_sentry"))
            append("sleep 1\n")
            append("rm -f $lockFilePath $ACC_SENTRY_WATCHDOG_PID_FILE 2>/dev/null\n")
            append("rm -rf $ACC_SENTRY_WATCHDOG_LOCK_PATH 2>/dev/null\n")
            append("echo done\n")
        }

        adbShellExecutor.executeScript(
            scriptBody = cleanupScript,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    callback.onLog("Old processes cleaned up, writing watchdog script...")
                    writeWatchdogScript(apkPath, proxyArgs, watchdogScriptPath, callback)
                }
                
                override fun onError(error: String) {
                    // pkill returns error if no process found - that's OK
                    callback.onLog("Writing watchdog script...")
                    writeWatchdogScript(apkPath, proxyArgs, watchdogScriptPath, callback)
                }
            }
        )
    }
    
    /**
     * Write the watchdog script to /data/local/tmp/ using printf (more reliable than heredoc).
     */
    private fun writeWatchdogScript(
        apkPath: String,
        proxyArgs: String,
        scriptPath: String,
        callback: LaunchCallback,
        enableDi5HealthSupervision: Boolean =
            com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected(),
        allowBareFallback: Boolean = true
    ) {
        // Single source of truth for the script body lives in the companion
        // (buildAccSentryWatchdogScript) so the Telegram path can emit the
        // same script. Sentinel-gated, uncapped — see
        // [[feedback_acc_sentry_uncapped_immortal]].
        val scriptLines = buildAccSentryWatchdogScript(
            apkPath,
            proxyArgs,
            enableDi5HealthSupervision)
        
        val writeCmd = buildWatchdogScriptWriteCommand(scriptPath, scriptLines)
        
        adbShellExecutor.execute(
            command = writeCmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "Watchdog script written successfully")
                    callback.onLog("Watchdog script ready, launching...")
                    launchWatchdogScript(
                        scriptPath, callback, allowBareFallback)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to write watchdog script: $error")
                    if (allowBareFallback) {
                        callback.onLog("Watchdog script failed, using fallback...")
                        launchAccSentryDaemonFallback(callback)
                    } else {
                        accSentryLaunchStartedAt = 0L
                        callback.onError(
                            "Mode-specific ACC watchdog write failed: $error")
                    }
                }
            }
        )
    }
    
    /**
     * Launch the watchdog script in background using nohup.
     */
    private fun launchWatchdogScript(
        scriptPath: String,
        callback: LaunchCallback,
        allowBareFallback: Boolean = true
    ) {
        val launchCmd = "nohup sh $scriptPath > /dev/null 2>&1 &"
        
        adbShellExecutor.execute(
            command = launchCmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "Watchdog script launched successfully")
                    callback.onLog("Watchdog active. Verifying daemon...")
                    
                    // Watchdog has 5-second delay after boot wait before starting daemon
                    // Wait 8 seconds to ensure daemon has time to start
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyAccSentryDaemonRunning(callback)
                    }, 8000)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to launch watchdog: $error")
                    if (allowBareFallback) {
                        callback.onLog("Watchdog launch failed, using fallback...")
                        launchAccSentryDaemonFallback(callback)
                    } else {
                        accSentryLaunchStartedAt = 0L
                        callback.onError(
                            "Mode-specific ACC watchdog launch failed: $error")
                    }
                }
            }
        )
    }
    
    /**
     * Fallback: Launch AccSentryDaemon directly without watchdog (original simple method).
     */
    private fun launchAccSentryDaemonFallback(callback: LaunchCallback) {
        val apkPath = context.applicationInfo.sourceDir
        val proxyArgs = getProxyArgs()
        
        val innerCmd = buildString {
            append("CLASSPATH=$apkPath ")
            append("app_process ")
            append(proxyArgs)
            append("/system/bin ")
            append("--nice-name=$ACC_SENTRY_DAEMON_PROCESS ")
            append("com.overdrive.app.daemon.AccSentryDaemon")
        }
        
        val cmd = "nohup sh -c '$innerCmd' >> $ACC_SENTRY_DAEMON_LOG 2>&1 &"
        
        logManager.debug(TAG, "AccSentryDaemon fallback command: $cmd")
        callback.onLog("Launching via simple nohup (fallback)...")
        
        adbShellExecutor.execute(
            command = cmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "AccSentryDaemon fallback launch sent")
                    callback.onLog("Launch command sent, verifying...")
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyAccSentryDaemonRunning(callback)
                    }, 2000)
                }
                
                override fun onError(error: String) {
                    accSentryLaunchStartedAt = 0L  // Reset flag
                    logManager.error(TAG, "Failed to launch AccSentryDaemon (fallback): $error")
                    callback.onError(strings.getString(R.string.cloudflared_error_spawn_failed, error))
                }
            }
        )
    }
    
    private fun verifyAccSentryDaemonRunning(callback: LaunchCallback) {
        adbShellExecutor.execute(
            command = "ps -A -o PID,UID,ARGS | grep $ACC_SENTRY_DAEMON_PROCESS | grep -v grep | head -1",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    accSentryLaunchStartedAt = 0L  // Reset flag
                    if (output.trim().isNotEmpty()) {
                        val parts = output.trim().split(Regex("\\s+"))
                        val pid = parts.getOrNull(0) ?: "?"
                        val uid = parts.getOrNull(1) ?: "?"
                        
                        val uidName = when (uid) {
                            "2000" -> "shell (correct!)"
                            "1000" -> "system (WRONG - screen control won't work!)"
                            else -> "uid=$uid"
                        }
                        
                        logManager.info(TAG, "AccSentryDaemon running with PID: $pid, UID: $uid ($uidName)")
                        callback.onLog("AccSentryDaemon running with PID: $pid as $uidName")
                        callback.onLaunched()
                    } else {
                        // Check logs
                        adbShellExecutor.execute(
                            command = "cat $ACC_SENTRY_DAEMON_LOG 2>/dev/null | tail -30",
                            callback = object : AdbShellExecutor.ShellCallback {
                                override fun onSuccess(logContent: String) {
                                    if (logContent.trim().isNotEmpty()) {
                                        logManager.error(TAG, "AccSentryDaemon failed. Log: $logContent")
                                        callback.onError(strings.getString(R.string.daemon_err_failed_log, "AccSentryDaemon", logContent))
                                    } else {
                                        callback.onError(strings.getString(R.string.daemon_err_not_found_no_log, "AccSentryDaemon"))
                                    }
                                }
                                
                                override fun onError(error: String) {
                                    callback.onError(strings.getString(R.string.daemon_err_not_found, "AccSentryDaemon"))
                                }
                            }
                        )
                    }
                }
                
                override fun onError(error: String) {
                    accSentryLaunchStartedAt = 0L  // Reset flag
                    callback.onError(strings.getString(R.string.daemon_err_verify_failed, "AccSentryDaemon", error))
                }
            }
        )
    }
    
    // ==================== TELEGRAM BOT DAEMON ====================
    
    /**
     * Launch the Telegram Bot daemon via ADB shell.
     * Handles Telegram bot polling and notifications.
     */
    fun launchTelegramDaemon(callback: LaunchCallback) {
        // Single-flight, same self-healing timestamped guard the camera and
        // acc-sentry launches use. Boot, ACC-off, the 30s health check and a
        // user tap can otherwise each deploy their own watchdog concurrently
        // (see telegramLaunchStartedAt) and produce a respawn loop that
        // re-announces "bot ready" every cycle.
        val launchEpoch: Long
        synchronized(telegramLaunchJoiners) {
            val inFlight = telegramLaunchStartedAt
            if (guardHeld(inFlight)) {
                logManager.info(TAG, "TelegramBotDaemon launch already in progress, joining it")
                callback.onLog("Launch already in progress")
                telegramLaunchJoiners.getOrPut(inFlight) { ArrayList() }.add(callback)
                return
            }
            launchEpoch = System.currentTimeMillis()
            telegramLaunchStartedAt = launchEpoch
        }

        logManager.info(TAG, "Launching TelegramBotDaemon...")
        callback.onLog("Launching TelegramBotDaemon...")

        // Release the guard on every terminal outcome of the async chain, but only while this
        // chain still owns it: a late callback must not unguard a newer launch. Callers that
        // joined this launch get the same outcome.
        val guarded = object : LaunchCallback {
            private fun finish(): List<LaunchCallback> = synchronized(telegramLaunchJoiners) {
                if (telegramLaunchStartedAt == launchEpoch) telegramLaunchStartedAt = 0L
                telegramLaunchJoiners.remove(launchEpoch).orEmpty()
            }
            override fun onLog(message: String) = callback.onLog(message)
            // try/finally: a throwing first callback must not strand the callers that joined.
            override fun onLaunched() {
                val joiners = finish()
                try { callback.onLaunched() } finally { joiners.forEach { it.onLaunched() } }
            }
            override fun onError(error: String) {
                val joiners = finish()
                try { callback.onError(error) } finally { joiners.forEach { it.onError(error) } }
            }
        }

        probeTelegramSupervision(guarded, launchEpoch)
    }

    /** True while [launchEpoch] still owns the launch guard with at least half its window left. */
    private fun telegramGuardHasRoom(launchEpoch: Long): Boolean = synchronized(telegramLaunchJoiners) {
        telegramLaunchStartedAt == launchEpoch &&
            System.currentTimeMillis() - launchEpoch in 0 until LAUNCH_GUARD_TIMEOUT_MS / 2
    }

    /**
     * Supervised = a live watchdog owner; one with no daemon is in backoff, confirmed after 2 s and
     * left alone. A machine stop is cleared first in the same shell, so the watchdog cannot exit on
     * it between check and clear; a user stop ends the start. Exits 0 always: onError = transport.
     */
    private fun probeTelegramSupervision(
        guarded: LaunchCallback, launchEpoch: Long, retriesLeft: Int = 1
    ) {
        adbShellExecutor.execute(
            command = telegramMachineStopClearLine() +
                "D=\$(ps -A | grep $TELEGRAM_DAEMON_PROCESS | grep -v grep); " +
                "${telegramWatchdogOwnerAlive()} && " +
                "{ [ -n \"\$D\" ] || { sleep 2; ${telegramWatchdogOwnerAlive()}; }; } && " +
                "echo \"SUPERVISED:\${D:-watchdog restarting the daemon}\"; true",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.contains("USER_STOP")) {
                        logManager.info(TAG, "Telegram start aborted: user stop recorded")
                        guarded.onError(strings.getString(R.string.daemon_err_stopped_by_user))
                        return
                    }
                    if (output.contains("SUPERVISED:")) {
                        logManager.info(TAG, "TelegramBotDaemon already running: " +
                            output.substringAfter("SUPERVISED:").trim())
                        guarded.onLog("TelegramBotDaemon already running")
                        guarded.onLaunched()
                        return
                    }
                    launchTelegramDaemonInternal(guarded)
                }

                override fun onError(error: String) {
                    // State unknown: never relaunch on it. Look once more only while this launch
                    // still owns the guard (past it, a newer launch may run), then report.
                    logManager.warn(TAG, "Telegram supervision probe failed: $error")
                    val giveUp = { guarded.onError(strings.getString(R.string.daemon_err_telegram_check_failed, error)) }
                    if (retriesLeft > 0 && telegramGuardHasRoom(launchEpoch)) {
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (telegramGuardHasRoom(launchEpoch)) {
                                probeTelegramSupervision(guarded, launchEpoch, retriesLeft - 1)
                            } else {
                                giveUp()
                            }
                        }, 2000)
                    } else {
                        giveUp()
                    }
                }
            }
        )
    }

    private fun launchTelegramDaemonInternal(callback: LaunchCallback) {
        val apkPath = context.applicationInfo.sourceDir
        val proxyArgs = getProxyArgs()
        val watchdogScriptPath = com.overdrive.app.util.ScratchRoot.path("start_telegram.sh")

        // Write output_dir to telegram config so daemon knows where events are stored
        writeOutputDirToTelegramConfig()

        // Deploy before killing: a failed write leaves the running bot alone.
        writeTelegramWatchdogScript(apkPath, proxyArgs, watchdogScriptPath, callback) {
            stopOldTelegramProcesses(watchdogScriptPath, callback)
        }
    }

    private fun stopOldTelegramProcesses(watchdogScriptPath: String, callback: LaunchCallback) {
        // Pre-launch sweep via executeScript (tmpfile path so toybox
        // `pkill -f 'telegram_bot_daemon'` can't self-match the calling
        // shell). Clear a machine-written disable sentinel; a user stop stays
        // and the new watchdog exits on it.
        // Lock-rm goes AFTER pkill with a settle to prevent the lockfile
        // resurrection race.
        //
        // CRITICAL: kill prior watchdog shells BEFORE killing the daemon.
        // The watchdog shell's argv (`sh /data/local/tmp/start_telegram.sh`)
        // does NOT contain "telegram_bot_daemon", so killing just the daemon
        // leaves the supervising shell alive — it respawns the daemon within
        // 10 s and the new watchdog we're about to deploy ends up racing
        // the old one. On reboot, multiple boot paths (DaemonStartupManager
        // 15 s timer + AccSentry ACC-off + 60 s periodic health check) each
        // call launchTelegramDaemon and stack watchdogs, producing the
        // restart-loop symptom (each daemon's killOldInstances kills the
        // others' daemons, those watchdogs respawn instantly, repeat).
        //
        // Kill and relaunch in ONE script: a transport drop between two commands would
        // otherwise leave the bot killed and never restarted. A recorded user stop aborts
        // before the kill, so a stop racing this launch is not undone.
        val cleanupScript =
            // A session hangup between the kills and the nohup would leave the bot dead.
            "trap '' HUP\n" +
            telegramMachineStopClearLine() +
            "if [ -f /data/local/tmp/telegram_bot_daemon.disabled ]; then echo aborted; exit 0; fi\n" +
            psAwkKillLine("start_telegram.sh") +
            psAwkKillLine("telegram_bot_daemon") +
            "sleep 1\n" +
            "rm -f /data/local/tmp/telegram_bot_daemon.lock 2>/dev/null\n" +
            "nohup sh $watchdogScriptPath > /dev/null 2>&1 &\n" +
            "echo launched\n"

        adbShellExecutor.executeScript(
            scriptBody = cleanupScript,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.contains("USER_STOP") || output.contains("aborted")) {
                        logManager.info(TAG, "Telegram launch aborted: user stop recorded")
                        callback.onError(strings.getString(R.string.daemon_err_stopped_by_user))
                        return
                    }
                    logManager.info(TAG, "TelegramBotDaemon watchdog launched")
                    callback.onLog("Watchdog active, verifying daemon...")
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyTelegramDaemonRunning(callback)
                    }, 4000)
                }
                override fun onError(error: String) {
                    // The script ignores HUP and may have finished on the device after the
                    // transport failed, so report the bot's real state rather than this error.
                    logManager.warn(TAG, "Telegram relaunch script result lost: $error; verifying")
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyTelegramDaemonRunning(callback)
                    }, 4000)
                }
            }
        )
    }

    private fun writeTelegramWatchdogScript(
            apkPath: String, proxyArgs: String, scriptPath: String, callback: LaunchCallback,
            onWritten: () -> Unit) {
        // Single source of truth for the script body lives in the companion
        // (buildTelegramWatchdogScript). Same retry policy as cam_daemon:
        // sentinel-gated, no retry cap, monotonic uptime via /proc/uptime,
        // healthy-uptime reset at 300s, backoff capped at 60s.
        val scriptLines = buildTelegramWatchdogScript(apkPath, proxyArgs)

        val writeCmd = buildWatchdogScriptWriteCommand(scriptPath, scriptLines)

        adbShellExecutor.execute(
            command = writeCmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "Telegram watchdog script written")
                    callback.onLog("Watchdog script ready, replacing old processes...")
                    onWritten()
                }
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to write Telegram watchdog: $error")
                    callback.onError(strings.getString(R.string.daemon_err_watchdog_write_failed, error))
                }
            }
        )
    }

    /**
     * Write output_dir and apk_path to the unified telegram config so the
     * daemon can find event recordings and AccSentryDaemon can launch the
     * telegram daemon with the correct classpath. Cross-UID safe — the
     * unified config file is world-RW.
     */
    private fun writeOutputDirToTelegramConfig() {
        try {
            val outputDir = context.getExternalFilesDir(null)?.absolutePath
                ?: "/sdcard/DCIM/BYDCam"
            val apkPath = context.applicationInfo.sourceDir
            com.overdrive.app.telegram.config.UnifiedTelegramConfig
                .setLaunchPaths(outputDir, apkPath)
            logManager.debug(TAG, "Wrote outputDir/apkPath to unified telegram config")
        } catch (e: Exception) {
            logManager.warn(TAG, "Error writing telegram config: ${e.message}")
        }
    }
    
    // retriesLeft: the watchdog resolves the APK path (and may wait out a stale lock) before
    // spawning, so a first look can precede the daemon.
    private fun verifyTelegramDaemonRunning(callback: LaunchCallback, retriesLeft: Int = 1) {
        // Same bar as the pre-launch probe: a daemon with no live watchdog owner is not a
        // successful launch, and a recorded stop explains an absent daemon.
        adbShellExecutor.execute(
            // The probe ends in `; true`: "not up yet" must reach onSuccess("") for the retry.
            command = telegramVerifyProbe(),
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.contains("MACHINE_STOP:")) {
                        val reason = output.substringAfter("MACHINE_STOP:").trim()
                        logManager.info(TAG, "Telegram launch held by a system stop: $reason")
                        callback.onError(strings.getString(R.string.daemon_err_stopped_by_system, reason))
                    } else if (output.contains("USER_STOP")) {
                        logManager.info(TAG, "Telegram launch superseded by a user stop")
                        callback.onError(strings.getString(R.string.daemon_err_stopped_by_user))
                    } else if (output.trim().isNotEmpty()) {
                        val parts = output.trim().split(Regex("\\s+"))
                        val pid = parts.getOrNull(0) ?: "?"
                        val uid = parts.getOrNull(1) ?: "?"

                        logManager.info(TAG, "TelegramBotDaemon running with PID: $pid, UID: $uid")
                        callback.onLog("TelegramBotDaemon running with PID: $pid")
                        callback.onLaunched()
                    } else if (retriesLeft > 0) {
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            verifyTelegramDaemonRunning(callback, retriesLeft - 1)
                        }, 3000)
                    } else {
                        // Check logs
                        adbShellExecutor.execute(
                            command = "cat $TELEGRAM_DAEMON_LOG 2>/dev/null | tail -30",
                            callback = object : AdbShellExecutor.ShellCallback {
                                override fun onSuccess(logContent: String) {
                                    if (logContent.trim().isNotEmpty()) {
                                        logManager.error(TAG, "TelegramBotDaemon failed. Log: $logContent")
                                        callback.onError(strings.getString(R.string.daemon_err_failed_log, "TelegramBotDaemon", logContent))
                                    } else {
                                        callback.onError(strings.getString(R.string.daemon_err_not_found_no_log, "TelegramBotDaemon"))
                                    }
                                }
                                
                                override fun onError(error: String) {
                                    callback.onError(strings.getString(R.string.daemon_err_not_found, "TelegramBotDaemon"))
                                }
                            }
                        )
                    }
                }
                
                override fun onError(error: String) {
                    // The probe ends in `; true`, so this is the transport, not the bot: look again.
                    if (retriesLeft > 0) {
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            verifyTelegramDaemonRunning(callback, retriesLeft - 1)
                        }, 3000)
                    } else {
                        callback.onError(strings.getString(R.string.daemon_err_verify_failed, "TelegramBotDaemon", error))
                    }
                }
            }
        )
    }
    
    /**
     * Stop the Telegram Bot daemon.
     */
    fun stopTelegramDaemon(callback: LaunchCallback) {
        logManager.info(TAG, "Stopping TelegramBotDaemon...")
        callback.onLog("Stopping TelegramBotDaemon...")

        // Release the launch guard: an in-flight launch aborts on the sentinel below, and a
        // Start pressed after this stop must do real work instead of inheriting its guard.
        synchronized(telegramLaunchJoiners) { telegramLaunchStartedAt = 0L }

        // Plant disable sentinel + chmod 666 + rm watchdog script BEFORE
        // pkill, so any orphan watchdog gates out on its next iteration.
        // Lock-rm AFTER pkill with settle to avoid lockfile resurrection.
        // Routed through executeScript (tmpfile) so toybox `pkill -f
        // 'telegram_bot_daemon'` can't self-match the calling shell.
        // Also rm the greeting throttle stamp — when user toggles the
        // daemon back ON, the next start should greet immediately rather
        // than gate on the prior session's stamp. Throttle is for
        // crash-loop spam, not user intent.
        adbShellExecutor.executeScript(
            scriptBody =
                "echo \"disabled by ui at \$(date)\" > /data/local/tmp/telegram_bot_daemon.disabled\n" +
                "chmod 666 /data/local/tmp/telegram_bot_daemon.disabled 2>/dev/null\n" +
                "rm -f /data/local/tmp/start_telegram.sh 2>/dev/null\n" +
                // Kill watchdog shells too. The sentinel-gate on next loop
                // would also stop them, but an explicit kill ensures the
                // daemon doesn't get respawned in the ~5–10 s window
                // between this stop and the watchdog's next iteration.
                psAwkKillLine("start_telegram.sh") +
                psAwkKillLine("telegram_bot_daemon") +
                "sleep 1\n" +
                "rm -f /data/local/tmp/telegram_bot_daemon.lock 2>/dev/null\n" +
                "rm -f /data/local/tmp/.tg_last_greeted 2>/dev/null\n" +
                "echo done\n",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "TelegramBotDaemon stopped")
                    callback.onLog("TelegramBotDaemon stopped")
                    callback.onLaunched()
                }

                override fun onError(error: String) {
                    // The script ends in `echo done`, so this means it never ran.
                    logManager.error(TAG, "TelegramBotDaemon stop failed: $error")
                    callback.onError(error)
                }
            }
        )
    }
    
    /**
     * Launch the proxy daemon via ADB shell.
     * Provides HTTP proxy on port 8118 and manages global proxy settings.
     */
    fun launchProxyDaemon(callback: LaunchCallback) {
        logManager.info(TAG, "Launching ProxyDaemon...")
        callback.onLog("Launching ProxyDaemon...")
        
        callback.onLog("Cleaning up old processes...")
        
        // Kill old processes using PID-based approach
        killProcessesByPattern(listOf(PROXY_DAEMON_PROCESS, "sing-box")) {
            // Clean up old config files via ADB
            adbShellExecutor.execute(
                command = "rm -f /data/local/tmp/singbox_config.json /data/local/tmp/start_singbox.sh 2>/dev/null; echo done",
                callback = object : AdbShellExecutor.ShellCallback {
                    override fun onSuccess(output: String) {
                        // Copy sing-box to /data/system/ via privileged shell (UID 1000)
                        // UID 1000 can read /data/local/tmp AND write to /data/system/
                        callback.onLog("Copying sing-box via privileged shell...")
                        copySingboxViaPrivilegedShell(callback) {
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                launchProxyDaemonInternal(callback)
                            }, 500)
                        }
                    }
                    
                    override fun onError(error: String) {
                        copySingboxViaPrivilegedShell(callback) {
                            launchProxyDaemonInternal(callback)
                        }
                    }
                }
            )
        }
    }
    
    /**
     * Copy sing-box binary to /data/local/tmp/ where daemon can access it.
     * The binary is stored as libsingbox.so in the APK's native library directory.
     */
    private fun copySingboxViaPrivilegedShell(callback: LaunchCallback, onComplete: () -> Unit) {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val srcPath = "$nativeLibDir/libsingbox.so"
        val destPath = com.overdrive.app.util.ScratchRoot.path("sing-box")
        
        logManager.info(TAG, "Installing sing-box from $srcPath to $destPath")
        callback.onLog("Installing sing-box binary...")
        
        // First check if already installed and executable
        adbShellExecutor.execute(
            command = "test -x $destPath && echo yes || echo no",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim() == "yes") {
                        logManager.info(TAG, "sing-box already installed")
                        callback.onLog("sing-box ready")
                        onComplete()
                    } else {
                        // Copy from native lib dir
                        adbShellExecutor.execute(
                            command = "cp $srcPath $destPath && chmod 755 $destPath && ls -la $destPath",
                            callback = object : AdbShellExecutor.ShellCallback {
                                override fun onSuccess(copyOutput: String) {
                                    logManager.info(TAG, "sing-box installed: $copyOutput")
                                    callback.onLog("sing-box installed")
                                    onComplete()
                                }
                                
                                override fun onError(error: String) {
                                    logManager.error(TAG, "Failed to install sing-box: $error")
                                    callback.onLog("⚠ sing-box install failed: $error")
                                    // Continue anyway - proxy daemon might work without sing-box
                                    onComplete()
                                }
                            }
                        )
                    }
                }
                
                override fun onError(error: String) {
                    // Try to install anyway
                    adbShellExecutor.execute(
                        command = "cp $srcPath $destPath && chmod 755 $destPath",
                        callback = object : AdbShellExecutor.ShellCallback {
                            override fun onSuccess(copyOutput: String) {
                                logManager.info(TAG, "sing-box installed")
                                callback.onLog("sing-box installed")
                                onComplete()
                            }
                            
                            override fun onError(copyError: String) {
                                logManager.error(TAG, "Failed to install sing-box: $copyError")
                                callback.onLog("⚠ sing-box install failed")
                                onComplete()
                            }
                        }
                    )
                }
            }
        )
    }
    
    /**
     * Kill processes matching patterns. Uses ps+awk+kill (not pkill -f)
     * because adbShellExecutor.execute wraps body in `sh -c "<cmd>"`
     * whose argv contains the literal pattern — pkill -f would
     * SIGKILL the calling shell and drop the trailing `sleep 1; echo done`
     * → onSuccess never fires → caller's onComplete only fires via
     * onError after AdbShellExecutor's read-side fails.
     *
     * Routed through executeScript (tmpfile) so the calling shell's
     * argv is just `sh /tmp/<script>`, no pattern self-match.
     */
    private fun killProcessesByPattern(patterns: List<String>, onComplete: () -> Unit) {
        if (patterns.isEmpty()) {
            onComplete()
            return
        }

        // Build a script body that ps+greps each pattern, excluding our PID.
        val killBody = buildString {
            append("MY_PID=\$\$\n")
            for (p in patterns) {
                append("ps -A -o PID,ARGS | grep -F '$p' | grep -v grep ")
                append("| awk '{print \$1}' | while read pid; do ")
                append("if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done\n")
            }
            append("sleep 1\n")
            append("echo done\n")
        }
        adbShellExecutor.executeScript(
            scriptBody = killBody,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    onComplete()
                }

                override fun onError(error: String) {
                    onComplete()
                }
            }
        )
    }
    
    private fun launchProxyDaemonInternal(callback: LaunchCallback) {
        val apkPath = context.applicationInfo.sourceDir
        val proxyArgs = getProxyArgs()
        
        val innerCmd = buildString {
            append("CLASSPATH=$apkPath ")
            append("app_process ")
            append(proxyArgs)
            append("/system/bin ")
            append("--nice-name=$PROXY_DAEMON_PROCESS ")
            append("com.overdrive.app.daemon.GlobalProxyDaemon")
        }
        
        logManager.debug(TAG, "Executing: nohup sh -c '$innerCmd' > $PROXY_DAEMON_LOG 2>&1 &")
        callback.onLog("Executing daemon launch command...")
        
        // Check if privileged shell is available via ADB (more reliable than direct socket)
        if (USE_PRIVILEGED_SHELL_FOR_PROXY) {
            callback.onLog("Checking privileged shell availability...")
            
            // Use ADB to check if port 1234 is open
            adbShellExecutor.execute(
                command = "echo 'id' | nc localhost 1234 2>/dev/null | head -1",
                callback = object : AdbShellExecutor.ShellCallback {
                    override fun onSuccess(output: String) {
                        if (output.contains("uid=")) {
                            logManager.warn(TAG, "Shell available but not UID 1000: $output")
                            callback.onLog("Shell not UID 1000, using ADB shell...")
                            val adbCmd = "nohup sh -c '$innerCmd' > $PROXY_DAEMON_LOG 2>&1 &"
                            launchProxyDaemonViaAdb(adbCmd, callback)
                        } else {
                            logManager.info(TAG, "Privileged shell not available, using ADB shell")
                            callback.onLog("Privileged shell not available, using ADB shell...")
                            val adbCmd = "nohup sh -c '$innerCmd' > $PROXY_DAEMON_LOG 2>&1 &"
                            launchProxyDaemonViaAdb(adbCmd, callback)
                        }
                    }
                    
                    override fun onError(error: String) {
                        logManager.info(TAG, "Privileged shell check failed: $error, using ADB shell")
                        callback.onLog("Using ADB shell...")
                        val adbCmd = "nohup sh -c '$innerCmd' > $PROXY_DAEMON_LOG 2>&1 &"
                        launchProxyDaemonViaAdb(adbCmd, callback)
                    }
                }
            )
        } else {
            val adbCmd = "nohup sh -c '$innerCmd' > $PROXY_DAEMON_LOG 2>&1 &"
            launchProxyDaemonViaAdb(adbCmd, callback)
        }
    }
    
    private fun launchProxyDaemonViaAdb(cmd: String, callback: LaunchCallback) {
        adbShellExecutor.execute(
            command = cmd,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "ProxyDaemon launch command sent via ADB")
                    callback.onLog("Launch command sent, verifying...")
                    
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        verifyDaemonRunning(PROXY_DAEMON_PROCESS, "ProxyDaemon", PROXY_DAEMON_LOG, callback)
                    }, 2000)
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "Failed to launch ProxyDaemon: $error")
                    callback.onError(strings.getString(R.string.cloudflared_error_spawn_failed, error))
                }
            }
        )
    }
    
    /**
     * Stop the proxy daemon and clear proxy settings.
     */
    fun stopProxyDaemon(callback: LaunchCallback) {
        logManager.info(TAG, "Stopping ProxyDaemon...")
        callback.onLog("Stopping ProxyDaemon...")

        // Routed through executeScript (tmpfile) so the calling shell's
        // argv is `sh /tmp/<script>` — no pkill -f self-match. The
        // previous `sh -c "pkill -9 -f '$PROXY_DAEMON_PROCESS'; …"` form
        // had `sentry_proxy` and `sing-box` in the wrapper's argv;
        // toybox pkill -f would SIGKILL the calling shell before the
        // `settings delete` block ran. Functionally users saw "proxy
        // stopped" but global_http_proxy settings persisted.
        val script = buildString {
            append("MY_PID=\$\$\n")
            append("ps -A -o PID,ARGS | grep -F '$PROXY_DAEMON_PROCESS' | grep -v grep ")
            append("| awk '{print \$1}' | while read pid; do ")
            append("if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done\n")
            append("ps -A -o PID,ARGS | grep -F 'sing-box' | grep -v grep ")
            append("| awk '{print \$1}' | while read pid; do ")
            append("if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done\n")
            append("settings delete global http_proxy 2>/dev/null\n")
            append("settings put global global_http_proxy_host '' 2>/dev/null\n")
            append("settings put global global_http_proxy_port '' 2>/dev/null\n")
            append("settings delete global global_http_proxy_exclusion_list 2>/dev/null\n")
            append("echo done\n")
        }

        adbShellExecutor.executeScript(
            scriptBody = script,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "ProxyDaemon stopped and settings cleared")
                    callback.onLog("ProxyDaemon stopped and settings cleared")
                    callback.onLaunched()
                }
                
                override fun onError(error: String) {
                    // pkill returns non-zero if no process found - that's OK
                    logManager.info(TAG, "ProxyDaemon stopped (may have been already stopped)")
                    callback.onLog("ProxyDaemon stopped")
                    callback.onLaunched()
                }
            }
        )
    }
    
    /**
     * Kill a daemon process by name.
     * Detects the UID of the running process and uses the appropriate shell:
     * - UID 1000 processes need to be killed via privileged shell
     * - UID 2000 processes can be killed via ADB shell
     */
    fun killDaemon(processName: String, callback: LaunchCallback) {
        logManager.info(TAG, "Killing daemon: $processName")
        callback.onLog("Checking $processName UID...")
        
        // First, detect the UID of the running process
        adbShellExecutor.execute(
            command = "ps -A -o UID,PID,ARGS | grep '$processName' | grep -v grep | head -1",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    if (output.trim().isEmpty()) {
                        logManager.info(TAG, "$processName not running")
                        callback.onLog("$processName not running")
                        callback.onLaunched()
                        return
                    }
                    
                    // Parse UID from output (format: "UID PID ARGS...")
                    val parts = output.trim().split(Regex("\\s+"))
                    val uid = parts.getOrNull(0)?.toIntOrNull() ?: 2000
                    val pid = parts.getOrNull(1) ?: "?"
                    
                    logManager.info(TAG, "$processName running as UID $uid (PID $pid)")
                    callback.onLog("$processName running as UID $uid (PID $pid)")
                    
                    if (uid == 1000) {
                        // Process running as system - need privileged shell to kill
                        callback.onLog("Using privileged shell to kill UID 1000 process...")
                        killDaemonViaPrivilegedShell(processName, callback)
                    } else {
                        // Process running as shell or other - ADB can kill it
                        callback.onLog("Using ADB shell to kill process...")
                        killDaemonViaAdb(processName, callback)
                    }
                }
                
                override fun onError(error: String) {
                    // Can't detect UID, try both methods
                    logManager.warn(TAG, "Could not detect UID, trying both kill methods")
                    callback.onLog("Could not detect UID, trying both methods...")
                    killDaemonViaBothShells(processName, callback)
                }
            }
        )
    }
    
    /**
     * Kill daemon via privileged shell (for UID 1000 processes).
     */
    private fun killDaemonViaPrivilegedShell(processName: String, callback: LaunchCallback) {
        val killCmd = if (processName == CAMERA_DAEMON_PROCESS) {
            // Hard kill the whole cam_daemon family FIRST — single pkill on the
            // Privileged-shell path runs as UID 1000 via nc localhost:1234.
            // The privileged-shell daemon does its own `sh -c` of whatever
            // we send, so the toybox `pkill -f 'cam_daemon'` self-match
            // priv-shell wraps the received string in its own `sh -c`,
            // so a literal pkill -f pattern would self-match on that
            // side too. Use ps+awk+kill: the priv-shell's argv will
            // contain the variable assignment text but the kill
            // operates on a PID list, so $$ filtering correctly
            // excludes the priv-shell's PID.
            "rm -f /data/local/tmp/start_cam_daemon.sh 2>/dev/null; " +
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F cam_daemon | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
            "sleep 1; rm -f /data/local/tmp/camera_daemon.lock " +
            "$CAMERA_WATCHDOG_PID_FILE 2>/dev/null; " +
            "rm -rf $CAMERA_WATCHDOG_LOCK_PATH 2>/dev/null"
        } else {
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F '$processName' | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done"
        }
        val escapedCmd = killCmd.replace("'", "'\\''")
        val ncCmd = "echo '$escapedCmd' | nc localhost 1234"

        // Route via executeScript: the ncCmd string contains the daemon
        // pattern literally. If we used a plain `sh -c "<ncCmd>"`, the
        // calling ADB shell would self-match its own pkill before the
        // pipe to nc completes. Tmpfile form keeps the calling shell's
        // argv free of the pattern.
        adbShellExecutor.executeScript(
            scriptBody = "$ncCmd\n",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "$processName killed via privileged shell")
                    callback.onLog("$processName stopped (via privileged shell)")
                    callback.onLaunched()
                }

                override fun onError(error: String) {
                    logManager.warn(TAG, "Privileged shell kill failed: $error, trying ADB")
                    killDaemonViaAdb(processName, callback)
                }
            }
        )
    }
    
    /**
     * Kill daemon via ADB shell (for UID 2000 processes).
     */
    private fun killDaemonViaAdb(processName: String, callback: LaunchCallback) {
        // For cam/acc-sentry/zrok we route through executeScript so toybox
        // `pkill -f '<pattern>'` can't self-match the calling shell's argv
        // (which would otherwise contain the literal pattern). Order:
        //   1. Sentinel + chmod (defense; only on user-initiated kills).
        //   2. rm watchdog script.
        //   3. pkill cascade.
        //   4. settle + rm lock file (post-pkill so the daemon can't
        //      resurrect the lock between rm and kill).
        val isCamOrAccOrZrok =
            processName == ACC_SENTRY_DAEMON_PROCESS ||
            processName == CAMERA_DAEMON_PROCESS ||
            processName == ZROK_PROCESS

        if (!isCamOrAccOrZrok) {
            // Other daemons (sentry_daemon, telegram_bot_daemon,
            // sentry_proxy, cloudflared, sing-box, tailscaled). Was
            // previously a `sh -c "pkill -9 -f '$processName'; killall -9
            // $processName; echo done"`, but the wrapper's argv contained
            // the literal `processName` → toybox pkill -f SIGKILLed the
            // calling shell, dropping `killall` and `echo done`. The
            // callback then only fired via `onError` after the
            // AdbShellExecutor read-side timed out (~5 s per daemon).
            // AppUpdater.stopAllDaemons step-2 iterated over 7 daemons
            // → up to 35 s wasted on every app-process update.
            //
            // Routed through executeScript (tmpfile) → calling shell argv
            // is `sh /tmp/<script>`, no self-match. ps+awk+kill belt-and-
            // braces in case the daemon was launched without --nice-name
            // and only matches `killall` by comm.
            val script = buildString {
                append("MY_PID=\$\$\n")
                append("ps -A -o PID,ARGS | grep -F '$processName' | grep -v grep ")
                append("| awk '{print \$1}' | while read pid; do ")
                append("if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done\n")
                append("killall -9 $processName 2>/dev/null\n")
                append("echo done\n")
            }
            adbShellExecutor.executeScript(
                scriptBody = script,
                callback = object : AdbShellExecutor.ShellCallback {
                    override fun onSuccess(output: String) {
                        logManager.info(TAG, "$processName stopped via ADB")
                        callback.onLog("$processName stopped"); callback.onLaunched()
                    }
                    override fun onError(error: String) {
                        logManager.info(TAG, "$processName stopped (or was not running)")
                        callback.onLog("$processName stopped"); callback.onLaunched()
                    }
                }
            )
            return
        }

        val killScript = when (processName) {
            ACC_SENTRY_DAEMON_PROCESS ->
                "[ -f /data/local/tmp/acc_sentry_daemon.disabled ] || " +
                "echo \"disabled by killDaemon at \$(date)\" > /data/local/tmp/acc_sentry_daemon.disabled\n" +
                "chmod 666 /data/local/tmp/acc_sentry_daemon.disabled 2>/dev/null\n" +
                "rm -f /data/local/tmp/start_acc_sentry.sh 2>/dev/null\n" +
                psAwkKillLine("acc_sentry") +
                "sleep 1\n" +
                "rm -f /data/local/tmp/acc_sentry_daemon.lock " +
                "$ACC_SENTRY_WATCHDOG_PID_FILE 2>/dev/null\n" +
                "rm -rf $ACC_SENTRY_WATCHDOG_LOCK_PATH 2>/dev/null\n" +
                "echo done\n"
            CAMERA_DAEMON_PROCESS ->
                // No sentinel here — this generic kill path is non-user-initiated
                // (e.g. mutual exclusion). cam_daemon's user stops live in
                // CameraDaemonController which DOES plant the sentinel.
                "rm -f /data/local/tmp/start_cam_daemon.sh 2>/dev/null\n" +
                psAwkKillLine("cam_daemon") +
                "killall -9 $processName 2>/dev/null\n" +
                "sleep 1\n" +
                "rm -f /data/local/tmp/camera_daemon.lock " +
                "$CAMERA_WATCHDOG_PID_FILE 2>/dev/null\n" +
                "rm -rf $CAMERA_WATCHDOG_LOCK_PATH 2>/dev/null\n" +
                "echo done\n"
            else -> // ZROK_PROCESS
                "[ -f /data/local/tmp/zrok.disabled ] || " +
                "echo \"disabled by killDaemon at \$(date)\" > /data/local/tmp/zrok.disabled\n" +
                "chmod 666 /data/local/tmp/zrok.disabled 2>/dev/null\n" +
                "rm -f /data/local/tmp/start_zrok.sh 2>/dev/null\n" +
                psAwkKillLine("zrok") +
                "killall -9 $processName 2>/dev/null\n" +
                "echo done\n"
        }

        adbShellExecutor.executeScript(
            scriptBody = killScript,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "$processName stopped via ADB script")
                    callback.onLog("$processName stopped")
                    callback.onLaunched()
                }
                override fun onError(error: String) {
                    logManager.info(TAG, "$processName stopped (or was not running): $error")
                    callback.onLog("$processName stopped")
                    callback.onLaunched()
                }
            }
        )
    }
    
    /**
     * Kill daemon via both shells (when UID is unknown).
     */
    private fun killDaemonViaBothShells(processName: String, callback: LaunchCallback) {
        // Privileged-shell path — priv daemon wraps the received string in
        // its own `sh -c`. ps+awk+kill keeps the priv-shell alive (PID
        // exclusion via $$) so the trailing lock-rm runs.
        val privKillCmd = if (processName == CAMERA_DAEMON_PROCESS) {
            "rm -f /data/local/tmp/start_cam_daemon.sh 2>/dev/null; " +
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F cam_daemon | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
            "sleep 1; rm -f /data/local/tmp/camera_daemon.lock " +
            "$CAMERA_WATCHDOG_PID_FILE 2>/dev/null; " +
            "rm -rf $CAMERA_WATCHDOG_LOCK_PATH 2>/dev/null"
        } else {
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F '$processName' | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done"
        }
        val escapedCmd = privKillCmd.replace("'", "'\\''")
        val ncCmd = "echo '$escapedCmd' | nc localhost 1234 2>/dev/null"

        // ADB path — runs through the outer executeScript at the bottom,
        // so the tmpfile wrapper insulates the calling shell from
        // self-match. Within the script body, ps+awk+kill is still
        // safer (avoids an unnecessary 137 exit on the inner sh that
        // runs the script body).
        val adbKillCmd = if (processName == ACC_SENTRY_DAEMON_PROCESS) {
            "[ -f /data/local/tmp/acc_sentry_daemon.disabled ] || " +
            "echo \"disabled by killDaemon at \$(date)\" > /data/local/tmp/acc_sentry_daemon.disabled; " +
            "chmod 666 /data/local/tmp/acc_sentry_daemon.disabled 2>/dev/null; " +
            "rm -f /data/local/tmp/start_acc_sentry.sh 2>/dev/null; " +
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F acc_sentry | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
            "sleep 1; " +
            "rm -f /data/local/tmp/acc_sentry_daemon.lock " +
            "$ACC_SENTRY_WATCHDOG_PID_FILE 2>/dev/null; " +
            "rm -rf $ACC_SENTRY_WATCHDOG_LOCK_PATH 2>/dev/null"
        } else if (processName == CAMERA_DAEMON_PROCESS) {
            "rm -f /data/local/tmp/start_cam_daemon.sh 2>/dev/null; " +
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F cam_daemon | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
            "killall -9 $processName 2>/dev/null; " +
            "sleep 1; " +
            "rm -f /data/local/tmp/camera_daemon.lock " +
            "$CAMERA_WATCHDOG_PID_FILE 2>/dev/null; " +
            "rm -rf $CAMERA_WATCHDOG_LOCK_PATH 2>/dev/null"
        } else if (processName == ZROK_PROCESS) {
            "[ -f /data/local/tmp/zrok.disabled ] || " +
            "echo \"disabled by killDaemon at \$(date)\" > /data/local/tmp/zrok.disabled; " +
            "chmod 666 /data/local/tmp/zrok.disabled 2>/dev/null; " +
            "rm -f /data/local/tmp/start_zrok.sh 2>/dev/null; " +
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F zrok | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
            "killall -9 $processName 2>/dev/null"
        } else {
            "MY_PID=\$\$; ps -A -o PID,ARGS | grep -F '$processName' | grep -v grep " +
            "| awk '{print \$1}' | while read pid; do " +
            "if [ \"\$pid\" != \"\$MY_PID\" ]; then kill -9 \$pid 2>/dev/null; fi; done; " +
            "killall -9 $processName 2>/dev/null"
        }
        
        // Both the nc command (which contains the priv kill payload) and
        // the adbKillCmd contain the daemon pattern literally. Sending them
        // as a `sh -c "ncCmd; adbKillCmd"` payload would let the calling
        // shell self-match its own pkill. Route through executeScript
        // (tmpfile + sh path) so the calling shell's argv is just `sh
        // <tmpPath>` and pkill cannot self-match.
        adbShellExecutor.executeScript(
            scriptBody = "$ncCmd\n$adbKillCmd\necho done\n",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    logManager.info(TAG, "$processName stopped (tried both shells)")
                    callback.onLog("$processName stopped")
                    callback.onLaunched()
                }

                override fun onError(error: String) {
                    logManager.info(TAG, "$processName stopped (or was not running)")
                    callback.onLog("$processName stopped")
                    callback.onLaunched()
                }
            }
        )
    }
    
    /**
     * ONE `ps -A` snapshot for the whole daemon set, matched in-process.
     *
     * The per-daemon [isDaemonRunning] probe costs a full `/proc` walk and an adb
     * shell session, all serialized on a process-wide lock (historically doubled
     * by AdbShellExecutor's per-command `echo ok` liveness probe, since removed
     * entirely after the vendor-adbd abort incident). Probing N daemons
     * individually therefore costs N adb sessions + N `/proc` walks per tick. `adbd` is a shared SYSTEM service,
     * so that load is stolen from the whole head unit, not just from us.
     *
     * This takes a single snapshot and lets the caller test every daemon against
     * it, cutting the health check to 2 adb sessions + 1 `/proc` walk per tick.
     *
     * `-o S,ARGS` is explicit rather than strictly required. The state column lets
     * [processAliveIn] reject zombies left briefly behind by SIGKILL. Bare `ps -A` on toybox
     * prints the NAME column, which is argv[0] (basename, width 27 — and unbounded
     * when stdout is not a tty), NOT the 15-char kernel `comm` (that is the separate
     * CMD field). Verified on-device: `ps -A -o ...,NAME` printed
     * "acc_sentry_daemon" (17 chars) and "com.overdrive.app" (17 chars) in full, so
     * long names are not truncated and bare `ps -A` would in fact have worked.
     * We pass `-o S,ARGS` anyway so the column set is pinned by us and cannot drift
     * with a vendor's default-field list.
     *
     * @param callback receives the raw `ps -A -o S,ARGS` output, or null if the probe
     *   failed (callers must treat null as "unknown", never as "dead").
     */
    fun snapshotProcessTable(callback: (String?) -> Unit) {
        adbShellExecutor.execute(
            command = "ps -A -o S,ARGS",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) { callback(output) }
                override fun onError(error: String) { callback(null) }
            }
        )
    }

    /**
     * Tests one daemon against a [snapshotProcessTable] (`ps -A -o S,ARGS`) result.
     * Semantics match the old per-daemon `ps -A | grep <name> | grep -v grep`.
     *
     * Deliberately NO watchdog-script exclusion. It looks like the supervising
     * shells (`sh /data/local/tmp/start_cam_daemon.sh`) could false-positive a dead
     * daemon as alive, but no watchdog FILENAME actually contains a full
     * DaemonType.processName: start_cam_daemon.sh lacks the `byd_` of
     * "byd_cam_daemon"; start_acc_sentry.sh lacks `_daemon`; start_telegram.sh is not
     * "telegram_bot_daemon"; start_singbox.sh is not "sing-box" (hyphen). The one
     * that would match — start_zrok.sh vs "zrok" — is moot because ZROK is routed off
     * this snapshot path entirely (see DaemonStartupManager.runHealthCheck, which
     * checks the actual share and watchdog together via ZrokLauncher.isTunnelManaged).
     * A `.sh` filter therefore excludes nothing real while being the only
     * false-NEGATIVE vector here: any daemon whose argv ever contained ".sh" would
     * read DEAD forever and be relaunched every tick.
     *
     * SENTRY needs the bespoke rule the launch path documents (`grep -w` +
     * `grep -v acc_`): "sentry_daemon" is a substring of "acc_sentry_daemon", so
     * without the exclusion a running ACC-Sentry would mask a dead Sentry daemon.
     */
    fun processAliveIn(snapshot: String, processName: String): Boolean {
        return processAliveInSnapshot(snapshot, processName)
    }

    /**
     * Check if a daemon is running.
     * Uses the same state-aware process snapshot as the periodic health check.
     */
    fun isDaemonRunning(processName: String, callback: (Boolean) -> Unit) {
        adbShellExecutor.execute(
            command = "ps -A -o S,ARGS",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    callback(processAliveInSnapshot(output, processName))
                }
                
                override fun onError(error: String) {
                    callback(false)
                }
            }
        )
    }
    
    /**
     * Get process uptime in human-readable format.
     * Returns null if process is not running.
     * 
     * Uses ps with grep to find the actual daemon process,
     * sorting by uptime to get the longest-running match (the actual daemon).
     */
    fun getProcessUptime(processName: String, callback: (String?) -> Unit) {
        // Use ps to find process and get its etime
        // Sort by etime descending to get the longest-running process (the actual daemon, not shell commands)
        adbShellExecutor.execute(
            command = "ps -eo etime,args 2>/dev/null | grep '$processName' | grep -v grep | grep -v pgrep | sort -t: -k1 -rn | head -1 | awk '{print \$1}' | tr -d ' '",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    val etime = output.trim()
                    if (etime.isNotEmpty() && etime.contains(":")) {
                        callback(formatUptime(etime))
                    } else {
                        callback(null)
                    }
                }
                
                override fun onError(error: String) {
                    callback(null)
                }
            }
        )
    }
    
    /** Short minute mark. English stays glued ("15m"); Hebrew is "דק׳". */
    private fun minuteMark(): String = compactMark(com.overdrive.app.R.string.unit_minute_compact, "m")

    /** Short hour mark. English stays glued ("2h"); Hebrew is "שע׳". */
    private fun hourMark(): String = compactMark(com.overdrive.app.R.string.unit_hour_compact, "h")

    /** Short second mark. English stays glued ("30s"); Hebrew is "שנ׳". */
    private fun secondMark(): String = compactMark(com.overdrive.app.R.string.unit_second_compact, "s")

    private fun compactMark(resId: Int, ascii: String): String {
        val unit = context.getString(resId)
        return if (unit == ascii) ascii else " $unit"
    }

    /**
     * Format elapsed time from ps output (e.g., "01:23:45" or "1-02:03:04") to human readable.
     * Input formats:
     * - MM:SS (e.g., "00:30", "16:49")
     * - HH:MM:SS (e.g., "01:23:45")
     * - DD-HH:MM:SS (e.g., "1-02:03:04")
     */
    private fun formatUptime(etime: String): String {
        return try {
            // Check if it contains a day separator
            if (etime.contains("-")) {
                // DD-HH:MM:SS format
                val dayParts = etime.split("-")
                val days = dayParts[0].toInt()
                val timeParts = dayParts[1].split(":")
                val hours = timeParts[0].toInt()
                val mins = timeParts[1].toInt()
                
                return when {
                    days > 0 -> "${days}d ${hours}${hourMark()}"
                    hours > 0 -> "${hours}${hourMark()} ${mins}${minuteMark()}"
                    else -> "${mins}${minuteMark()}"
                }
            }
            
            // Time only format
            val parts = etime.split(":")
            when (parts.size) {
                2 -> { // MM:SS
                    val mins = parts[0].toInt()
                    val secs = parts[1].toInt()
                    when {
                        mins > 0 -> "${mins}${minuteMark()} ${secs}${secondMark()}"
                        secs > 0 -> "${secs}${secondMark()}"
                        else -> "just started"
                    }
                }
                3 -> { // HH:MM:SS
                    val hours = parts[0].toInt()
                    val mins = parts[1].toInt()
                    val secs = parts[2].toInt()
                    when {
                        hours > 0 -> "${hours}${hourMark()} ${mins}${minuteMark()}"
                        mins > 0 -> "${mins}${minuteMark()} ${secs}${secondMark()}"
                        else -> "${secs}${secondMark()}"
                    }
                }
                else -> etime
            }
        } catch (e: Exception) {
            etime
        }
    }
    
    /**
     * Data class for subprocess info.
     */
    data class ProcessInfo(
        val name: String,
        val pid: Int,
        val uptime: String
    )
    
    /**
     * Get list of subprocesses for a daemon with their PIDs and uptimes.
     */
    fun getSubprocesses(processPatterns: List<String>, callback: (List<ProcessInfo>) -> Unit) {
        if (processPatterns.isEmpty()) {
            callback(emptyList())
            return
        }
        
        // Build grep pattern for all processes
        val grepPattern = processPatterns.joinToString("\\|")
        
        // Get PID, elapsed time, and command for matching processes
        adbShellExecutor.execute(
            command = "ps -eo pid,etime,args 2>/dev/null | grep -E '${processPatterns.joinToString("|")}' | grep -v grep",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    val processes = mutableListOf<ProcessInfo>()
                    output.lines().forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            // Parse: PID ETIME COMMAND...
                            val parts = trimmed.split(Regex("\\s+"), limit = 3)
                            if (parts.size >= 3) {
                                try {
                                    val pid = parts[0].toInt()
                                    val etime = formatUptime(parts[1])
                                    val cmd = parts[2]
                                    // Extract process name from command
                                    val name = extractProcessName(cmd, processPatterns)
                                    processes.add(ProcessInfo(name, pid, etime))
                                } catch (e: Exception) {
                                    // Skip malformed lines
                                }
                            }
                        }
                    }
                    callback(processes)
                }
                
                override fun onError(error: String) {
                    callback(emptyList())
                }
            }
        )
    }

    /** One [ProcessSnapshot] for a whole status tick; null when the probe failed. */
    fun processSnapshot(callback: (ProcessSnapshot?) -> Unit) {
        adbShellExecutor.execute(
            command = ProcessSnapshot.COMMAND,
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) { callback(ProcessSnapshot.parse(output)) }
                override fun onError(error: String) { callback(null) }
            }
        )
    }

    /** [getProcessUptime] read from a shared snapshot. */
    fun getProcessUptime(snapshot: ProcessSnapshot, processName: String): String? =
        snapshot.uptimeOf(processName)?.takeIf { it.contains(":") }?.let { formatUptime(it) }

    /** [getSubprocesses] read from a shared snapshot. */
    fun getSubprocesses(snapshot: ProcessSnapshot, processPatterns: List<String>): List<ProcessInfo> =
        if (processPatterns.isEmpty()) emptyList()
        else snapshot.matching(processPatterns).map { row ->
            ProcessInfo(extractProcessName(row.args, processPatterns), row.pid, formatUptime(row.etime))
        }

    private fun extractProcessName(cmd: String, patterns: List<String>): String {
        // Try to match against known patterns and return friendly name
        for (pattern in patterns) {
            if (cmd.contains(pattern)) {
                return when {
                    pattern.contains("byd_cam_daemon") -> "Camera Daemon"
                    pattern.contains("sentry_daemon") -> "Sentry Daemon"
                    pattern.contains("sing-box") -> "Sing-box"
                    pattern.contains("cloudflared") -> "Cloudflared"
                    pattern.contains("ffmpeg") -> "FFmpeg"
                    pattern.contains("mediamtx") -> "MediaMTX"
                    else -> pattern.take(20)
                }
            }
        }
        // Fallback: extract binary name from path
        return cmd.split("/").lastOrNull()?.split(" ")?.firstOrNull() ?: cmd.take(20)
    }
    
    // ==================== HELPER METHODS ====================
    
    private fun verifyDaemonRunning(
        processName: String,
        daemonName: String,
        logPath: String,
        callback: LaunchCallback
    ) {
        isDaemonRunning(processName) { running ->
            if (running) {
                logManager.info(TAG, "$daemonName running")
                callback.onLog("$daemonName running")
                callback.onLaunched()
            } else {
                checkDaemonLog(logPath, daemonName, callback)
            }
        }
    }
    
    private fun checkDaemonLog(logPath: String, daemonName: String, callback: LaunchCallback) {
        adbShellExecutor.execute(
            command = "cat $logPath 2>/dev/null | tail -30",
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(logContent: String) {
                    if (logContent.trim().isNotEmpty()) {
                        logManager.error(TAG, "$daemonName failed to start. Log: $logContent")
                        callback.onError(strings.getString(R.string.daemon_err_failed_to_start_log, daemonName, logContent))
                    } else {
                        // Check if log file exists at all
                        adbShellExecutor.execute(
                            command = "ls -la $logPath 2>&1; echo '---'; dmesg | tail -10 2>/dev/null",
                            callback = object : AdbShellExecutor.ShellCallback {
                                override fun onSuccess(debugOutput: String) {
                                    logManager.error(TAG, "$daemonName process not found. Debug: $debugOutput")
                                    callback.onError(strings.getString(R.string.daemon_err_process_not_found_debug, daemonName, debugOutput))
                                }
                                
                                override fun onError(error: String) {
                                    logManager.error(TAG, "$daemonName process not found and no log output")
                                    callback.onError(strings.getString(R.string.daemon_err_process_not_found, daemonName))
                                }
                            }
                        )
                    }
                }
                
                override fun onError(error: String) {
                    logManager.error(TAG, "$daemonName process not found and couldn't read log: $error")
                    callback.onError(strings.getString(R.string.daemon_err_process_not_found, daemonName))
                }
            }
        )
    }
    
    private fun grantBodyworkPermissions(callback: LaunchCallback, onComplete: () -> Unit) {
        val packageName = "com.overdrive.app"
        val permissions = listOf(
            "android.permission.BYDAUTO_BODYWORK_COMMON",
            "android.permission.BYDAUTO_BODYWORK_GET",
            "android.permission.BYDAUTO_BODYWORK_SET"
        )
        
        logManager.debug(TAG, "Granting bodywork permissions...")
        
        val commands = permissions.map { "pm grant ${com.overdrive.app.util.ShellUser.flag()} $packageName $it 2>/dev/null || true" }
        
        executeCommandSequence(commands, 0) {
            logManager.info(TAG, "Bodywork permissions granted")
            onComplete()
        }
    }
    
    private fun executeCommandSequence(commands: List<String>, index: Int, onComplete: () -> Unit) {
        if (index >= commands.size) {
            onComplete()
            return
        }
        
        adbShellExecutor.execute(
            command = commands[index],
            callback = object : AdbShellExecutor.ShellCallback {
                override fun onSuccess(output: String) {
                    executeCommandSequence(commands, index + 1, onComplete)
                }
                
                override fun onError(error: String) {
                    executeCommandSequence(commands, index + 1, onComplete)
                }
            }
        )
    }
}

package com.overdrive.app.server;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONObject;

/**
 * Who may send which command to the surveillance IPC port (127.0.0.1:19877), by the UID owning the
 * peer socket ({@link PeerUid}):
 * <ul>
 *   <li>the main app ({@link OverDriveApps#isMainApp}): every command;</li>
 *   <li>the shell UID: only the commands OverDrive's own shell daemons send (the ACC sentry and the
 *       Telegram bot). The shell UID is also adb shell and every tunnel helper, so of those, the ones
 *       that install software, change the update channel, export settings or logs, arm or disarm the
 *       sentry from Telegram, or read where the car is parked also need a session JWT in
 *       {@code "jwt"} (verified with AuthManager.validateJwt, the check EXPORT_CONFIG already makes;
 *       the bot sends one), and SET_CONFIG only the ACC sentry's keys;</li>
 *   <li>any other UID, or one that cannot be read: nothing.</li>
 * </ul>
 */
final class IpcCallerPolicy {

    enum Caller { MAIN_APP, SHELL, REFUSED }

    /** Commands OverDrive's shell daemons send (AccSentryDaemon, TelegramBotDaemon's handlers). */
    static final Set<String> SHELL_COMMANDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            // AccSentryDaemon: the surveillance state at ACC edges, its status, battery notices.
            "SET_CONFIG", "STATUS", "POWER_NOTICE",
            // TelegramBotDaemon: /start, /stop, /status, /where, /update, /backup, /log, and a feature's own
            // commands (TelegramCommands).
            "START", "STOP", "PARKING_STATUS",
            "CHECK_UPDATE", "LIST_VERSIONS", "SET_CHANNEL", "INSTALL_UPDATE",
            "EXPORT_CONFIG", "UPLOAD_LOG", "FEATURE_COMMAND")));

    /**
     * Of {@link #SHELL_COMMANDS}, those a shell caller may send only with a valid session JWT: all the
     * Telegram bot's but its read-only update checks and STATUS (the ACC sentry's STATUS, POWER_NOTICE
     * and SET_CONFIG keys need none: arming at ACC off must not depend on a session).
     */
    static final Set<String> SHELL_COMMANDS_NEEDING_SESSION = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "INSTALL_UPDATE", "SET_CHANNEL", "EXPORT_CONFIG", "UPLOAD_LOG", "START", "STOP", "PARKING_STATUS",
            "FEATURE_COMMAND")));

    /** The SET_CONFIG keys AccSentryDaemon sends; any other key needs the main app. */
    static final Set<String> SHELL_SET_CONFIG_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "enabled", "stopSurveillance", "accOff", "accEdgeElapsedMs", "heldStateReplay")));

    /** Verifies a session JWT; AuthManager.validateJwt in the daemon. */
    interface Sessions {
        boolean valid(String jwt);
    }

    private static volatile Sessions sessions = jwt -> jwt != null && !jwt.isEmpty()
            && com.overdrive.app.auth.AuthManager.validateJwt(jwt).valid;

    private IpcCallerPolicy() {}

    static Caller callerOf(int uid) {
        if (uid == PeerUid.UNKNOWN) return Caller.REFUSED;
        if (OverDriveApps.isMainApp(uid)) return Caller.MAIN_APP;
        if (uid == OverDriveApps.SHELL_UID) return Caller.SHELL;
        return Caller.REFUSED;
    }

    /** Null when {@code caller} may send {@code request}'s command, else why not. */
    static String refusal(Caller caller, String command, JSONObject request) {
        if (caller == Caller.MAIN_APP) return null;
        if (caller != Caller.SHELL) return "not OverDrive's app";
        if (!SHELL_COMMANDS.contains(command)) return "not a command OverDrive's daemons send";
        if (SHELL_COMMANDS_NEEDING_SESSION.contains(command)) {
            String jwt = request != null ? request.optString("jwt", "") : "";
            boolean valid;
            try {
                valid = sessions.valid(jwt);
            } catch (Throwable unavailable) {
                valid = false;
            }
            if (!valid) return "needs a session";
        }
        if ("SET_CONFIG".equals(command)) {
            JSONObject config = request != null ? request.optJSONObject("config") : null;
            if (config != null) {
                Iterator<String> keys = config.keys();
                while (keys.hasNext()) {
                    if (!SHELL_SET_CONFIG_KEYS.contains(keys.next())) return "SET_CONFIG key needs the app";
                }
            }
        }
        return null;
    }

    /** Tests: a session check in place of AuthManager's; null restores it. */
    static void setSessionsForTest(Sessions test) {
        sessions = test != null ? test : jwt -> jwt != null && !jwt.isEmpty()
                && com.overdrive.app.auth.AuthManager.validateJwt(jwt).valid;
    }

    // Refusals logged once a minute per UID and reason.
    private static final ConcurrentHashMap<String, Long> LOGGED_AT = new ConcurrentHashMap<>();

    /** Whether to log this refusal now: the first in a minute for its UID and reason. */
    static boolean logNow(int uid, String what, long nowMs) {
        String key = uid + "/" + what;
        Long last = LOGGED_AT.get(key);
        if (last != null && nowMs - last >= 0 && nowMs - last < 60_000L) return false;
        if (LOGGED_AT.size() > 128) LOGGED_AT.clear();
        LOGGED_AT.put(key, nowMs);
        return true;
    }
}

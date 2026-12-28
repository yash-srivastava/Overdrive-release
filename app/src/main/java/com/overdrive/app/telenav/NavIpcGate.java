package com.overdrive.app.telenav;

import com.overdrive.app.server.OverDriveApps;
import com.overdrive.app.server.PeerUid;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who may talk to the app-process listener on 127.0.0.1:19882 ({@link TelenavIpcServer}), by the
 * Linux UID owning the peer socket ({@link PeerUid}). This app (in any Android user) and the
 * OverDrive Launcher signed like it are trusted as they are. The shell UID is the camera daemon but
 * also adb shell and tunnel helpers, and a UID that cannot be read could be anyone: those requests
 * must carry a short-lived token the daemon signs with the device secret (AuthManager), bound to the
 * exact request. Every other UID is refused. The daemon also sends only to a port OverDrive's app
 * listens on ({@link NavIpcClient}). Pure JVM.
 */
final class NavIpcGate {

    enum Caller { OWN, TOKEN, REFUSED }

    /** Token subjects: this prefix and the request's SHA-256, so a token fits one request only. */
    static final String TOKEN_PREFIX = "nav-ipc|";
    static final long TOKEN_TTL_SEC = 60L;

    private static final int PER_USER_RANGE = 100000;
    private static final int FIRST_APPLICATION_UID = 10000;
    private static final int ROOT_UID = 0;
    private static final int SYSTEM_UID = 1000; // android.os.Process.SYSTEM_UID
    private static final long VERDICT_TTL_MS = 60_000L;
    // Local addresses a connect to 127.0.0.1 reaches, as the socket tables print them: 127.0.0.1 and
    // 0.0.0.0 (tcp), ::ffff:127.0.0.1 (tcp6). Not [::]: one that can sit beside ours is IPv6-only and
    // never gets 127.0.0.1 (a dual-stack one can't share the port with ours). 127.0.0.2 or ::1 neither.
    private static final java.util.Set<String> LOOPBACK_V4_TARGETS = new java.util.HashSet<String>(
            java.util.Arrays.asList("0100007F", "00000000", "0000000000000000FFFF00000100007F"));

    /** The package service, as this app sees it. */
    interface Packages {
        /** The packages of {@code uid}, or null. */
        String[] packagesFor(int uid);

        /** Whether {@code uid} is signed with this app's certificate. */
        boolean signedLikeThisApp(int uid);
    }

    /** Checks a daemon token; AuthManager in the app. */
    interface Tokens {
        boolean valid(String subject, String token);
    }

    private static final ConcurrentHashMap<Integer, long[]> LAUNCHER_VERDICTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Long> LOGGED_AT = new ConcurrentHashMap<>();

    private NavIpcGate() {}

    /**
     * How a peer with {@code uid} is treated by the listener of the app running as {@code myUid}. The
     * daemon runs as the shell UID, or as root or system on some head units: those need the token.
     */
    static Caller callerOf(int uid, int myUid, Packages packages, long nowMs) {
        if (uid == PeerUid.UNKNOWN || uid == OverDriveApps.SHELL_UID || uid == ROOT_UID || uid == SYSTEM_UID) {
            return Caller.TOKEN;
        }
        if (uid < FIRST_APPLICATION_UID || myUid < FIRST_APPLICATION_UID) return Caller.REFUSED;
        if (uid % PER_USER_RANGE == myUid % PER_USER_RANGE) return Caller.OWN;
        long[] cached = LAUNCHER_VERDICTS.get(uid);
        if (cached != null && nowMs - cached[1] >= 0 && nowMs - cached[1] < VERDICT_TTL_MS) {
            return cached[0] == 1 ? Caller.OWN : Caller.REFUSED;
        }
        boolean launcher = isLauncher(uid, packages);
        if (LAUNCHER_VERDICTS.size() > 64) LAUNCHER_VERDICTS.clear();
        LAUNCHER_VERDICTS.put(uid, new long[] {launcher ? 1 : 0, nowMs});
        return launcher ? Caller.OWN : Caller.REFUSED;
    }

    private static boolean isLauncher(int uid, Packages packages) {
        if (packages == null) return false;
        try {
            String[] names = packages.packagesFor(uid);
            if (names == null) return false;
            boolean named = false;
            for (String name : names) named |= OverDriveApps.LAUNCHER.equals(name);
            return named && packages.signedLikeThisApp(uid);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** The token subject for one request: the prefix and the base64url SHA-256 of its exact text. */
    static String subjectFor(String request) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((request == null ? "" : request).getBytes(StandardCharsets.UTF_8));
            return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The line the daemon sends: {@code {"auth": token, "body": request}}. */
    static String wrap(String request, String token) {
        try {
            return new JSONObject().put("auth", token).put("body", request).toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * The request a caller's line carries, or null when this caller may not send it. Its own app may
     * send a plain request or a wrapped one; a token caller only a wrapped one whose token is valid for
     * exactly that request.
     */
    static JSONObject requestOf(Caller caller, String line, Tokens tokens) throws JSONException {
        if (caller == null || caller == Caller.REFUSED) return null;
        if (line == null || line.isEmpty()) return caller == Caller.OWN ? new JSONObject() : null;
        JSONObject outer = new JSONObject(line);
        Object body = outer.opt("body");
        Object auth = outer.opt("auth");
        boolean wrapped = body instanceof String;
        if (caller == Caller.OWN) return wrapped ? new JSONObject((String) body) : outer;
        if (!wrapped || !(auth instanceof String) || tokens == null) return null;
        String request = (String) body;
        boolean ok;
        try {
            ok = tokens.valid(subjectFor(request), (String) auth);
        } catch (RuntimeException unavailable) {
            ok = false;
        }
        return ok ? new JSONObject(request) : null;
    }

    /**
     * The UIDs of the listening rows in a /proc/net/tcp or tcp6 table that a connect to
     * 127.0.0.1:{@code port} reaches.
     */
    static List<Integer> listenUids(String table, int port) {
        List<Integer> out = new ArrayList<Integer>();
        if (table == null) return out;
        String[] lines = table.split("\n");
        // sl, local, remote, st, tx:rx, tr:when, retrnsmt, uid, ...; the first line is the header
        for (int i = 1; i < lines.length; i++) {
            String[] col = lines[i].trim().split("\\s+");
            if (col.length < 8 || !"0A".equals(col[3])) continue;
            int colon = col[1].lastIndexOf(':');
            if (colon < 0) continue;
            String address = col[1].substring(0, colon).toUpperCase(java.util.Locale.ROOT);
            if (!LOOPBACK_V4_TARGETS.contains(address)) continue;
            try {
                if (Integer.parseInt(col[1].substring(colon + 1), 16) != port) continue;
                out.add(Integer.parseInt(col[7]));
            } catch (NumberFormatException malformed) {
                // not a row
            }
        }
        return out;
    }

    /** Whether to log about {@code key} now: the first time in a minute. */
    static boolean logNow(int key, long nowMs) {
        Long last = LOGGED_AT.get(key);
        if (last != null && nowMs - last >= 0 && nowMs - last < 60_000L) return false;
        if (LOGGED_AT.size() > 128) LOGGED_AT.clear();
        LOGGED_AT.put(key, nowMs);
        return true;
    }

    /** Tests: forgets cached launcher verdicts and log times. */
    static void resetForTest() {
        LAUNCHER_VERDICTS.clear();
        LOGGED_AT.clear();
    }
}

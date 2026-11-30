package com.overdrive.app.byd.cloud;

import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONObject;

import java.util.Collections;

/**
 * BYD allows one active login per account (#1600). When the official app signs in, OverDrive's
 * session is revoked and every cloud call answers {@code code=1002} ("account accessed on another
 * device"). Signing in again on our own would log the phone app out, and the two would keep
 * kicking each other off, so OverDrive stops using the cloud until the user signs in again.
 *
 * <p>The state is kept in memory and in {@code bydCloud.signedOutElsewhereAt}, so a daemon restart
 * doesn't sign in silently either. Only an explicit user sign-in ({@link #clear}) ends it.
 */
public final class CloudSignOutState {

    /** BYD cloud: "account accessed on another device". */
    public static final String CODE_SIGNED_OUT_ELSEWHERE = "1002";
    static final String KEY = "signedOutElsewhereAt";

    private static final DaemonLogger logger = DaemonLogger.getInstance("CloudSignOut");
    private static volatile long signedOutAtMs = -1L; // -1 = not read from config yet

    /** Test hook: no config read/write. */
    static volatile boolean persist = true;

    private CloudSignOutState() {}

    /** True for a 1002 answer on an endpoint other than the login itself. */
    public static boolean isSignedOutAnswer(String endpoint, String code) {
        return CODE_SIGNED_OUT_ELSEWHERE.equals(code)
                && endpoint != null && !endpoint.contains("/login");
    }

    public static boolean isSignedOutElsewhere() {
        return signedOutAt() > 0L;
    }

    public static long signedOutAt() {
        long v = signedOutAtMs;
        if (v < 0L) {
            v = 0L;
            if (persist) {
                try {
                    JSONObject cloud = UnifiedConfigManager.loadConfig().optJSONObject("bydCloud");
                    if (cloud != null) v = Math.max(0L, cloud.optLong(KEY, 0L));
                } catch (Throwable ignored) {
                    // unreadable config: not signed out
                }
            }
            signedOutAtMs = v;
        }
        return v;
    }

    private static volatile String lastEndpoint;

    /** Whether the latest 1002 came from a command's result poll (the command may have run). */
    public static boolean lastAnswerWasResultPoll() {
        String e = lastEndpoint;
        return e != null && e.contains("Result");
    }

    /** Records the revoked session. Idempotent. */
    public static void noteSignedOutElsewhere(String endpoint) {
        lastEndpoint = endpoint;
        if (isSignedOutElsewhere()) return;
        long now = System.currentTimeMillis();
        signedOutAtMs = now;
        logger.warn("BYD cloud session revoked (code 1002 on " + endpoint + "): another device signed in"
                + " with this account. Not signing in again until the user does.");
        write(now);
    }

    /** The user chose to sign in again (setup or "Sign in again"). */
    public static void clear() {
        boolean was = isSignedOutElsewhere();
        signedOutAtMs = 0L;
        if (was) {
            logger.info("BYD cloud: user is signing in again");
            write(0L);
        }
    }

    private static void write(long value) {
        if (!persist) return;
        try {
            UnifiedConfigManager.updateValues("bydCloud", Collections.singletonMap(KEY, value));
        } catch (Throwable t) {
            logger.warn("Could not persist " + KEY + ": " + t.getMessage());
        }
    }

    /** Test hook. */
    static void resetForTest(long value) {
        signedOutAtMs = value;
        lastEndpoint = null;
    }
}

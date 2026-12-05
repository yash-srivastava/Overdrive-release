package com.overdrive.app.remoteaccess;

import android.os.Build;

import org.json.JSONObject;

import java.util.Locale;

/**
 * #1860: opt-in experiment that runs the BYD100F-style keyfob path on D50F head units (Seal D50F,
 * AU/NZ Atto 3 Evo; Android 13). Nothing about D50F's CAN 384 frames or key search is known, so
 * the experiment is detection-only for locking (the daemon never sends a lock from the key alone)
 * and logs what it sees to the camera daemon log, once per state change.
 */
public final class KeyFobD50fExperiment {
    /** Raw CAN 384 callback buffers logged per receiver generation; later ones only on a mask change. */
    static final int RAW_FRAME_LOG_LIMIT = 12;
    public static final String LOG_PREFIX = "KeyFob D50F experiment: ";

    private KeyFobD50fExperiment() {}

    /** True on D50F head units ({@code Build.MODEL} like {@code D50F_LC}). */
    public static boolean isD50f() {
        return isD50fModel(Build.MODEL);
    }

    static boolean isD50fModel(String model) {
        return model != null && model.trim().toUpperCase(Locale.US).startsWith("D50F");
    }

    /** The saved opt-in, on D50F only. Reads the settings only on a D50F head unit. */
    public static boolean active() {
        return isD50f() && RemoteAccessSettings.keyFobD50fExperiment(RemoteAccessSettings.read());
    }

    /** {@link #active()} for a given model and settings object. */
    static boolean active(String model, JSONObject settings) {
        return isD50fModel(model) && RemoteAccessSettings.keyFobD50fExperiment(settings);
    }

    /** The platform gate of {@link KeyFobAccessMonitor#nativePlatform()}, spelled out for tests. */
    static boolean admits(int sdk, boolean byd100f, String model, JSONObject settings) {
        return sdk == 29 || byd100f || active(model, settings);
    }

    /** Whether the shell daemon owns the CAN 384 receiver and the key search. */
    static boolean daemonOwned(boolean byd100f, String model, JSONObject settings) {
        return byd100f || active(model, settings);
    }

    /** Looks a class up by name; {@link ClassNotFoundException} when this process cannot see it. */
    interface ClassLookup {
        Class<?> find(String name) throws ClassNotFoundException;
    }

    /**
     * Vehicle SDK classes for the platform probe. A miss attaches the SDK to this process once and
     * retries; while it keeps missing, the attach (a framework directory scan) runs at most once per
     * {@link #RETRY_MS}, since the UI asks for the probe on every status poll.
     */
    static final class SdkClasses {
        static final long RETRY_MS = 30_000L;
        private final java.util.function.BooleanSupplier attach;
        private boolean failed;
        private long failedAtMs;

        SdkClasses(java.util.function.BooleanSupplier attach) { this.attach = attach; }

        Class<?> resolve(String name, ClassLookup lookup, long nowMs) throws ClassNotFoundException {
            try {
                return lookup.find(name);
            } catch (ClassNotFoundException missing) {
                synchronized (this) {
                    if (failed && nowMs - failedAtMs < RETRY_MS) throw missing;
                    try { attach.getAsBoolean(); } catch (Throwable ignored) { }
                    try {
                        Class<?> found = lookup.find(name);
                        failed = false;
                        return found;
                    } catch (ClassNotFoundException still) {
                        failed = true;
                        failedAtMs = nowMs;
                        throw still;
                    }
                }
            }
        }
    }

    static String hex(byte[] frame) {
        if (frame == null) return "null";
        StringBuilder out = new StringBuilder(frame.length * 2);
        for (int i = 0; i < Math.min(frame.length, 64); i++)
            out.append(String.format(Locale.US, "%02x", frame[i] & 255));
        if (frame.length > 64) out.append("...");
        return out.toString();
    }

    /** A short log-safe code for a failure: class name plus a word-only message. */
    static String failureCode(Throwable failure) {
        if (failure == null) return "none";
        String message = failure.getMessage();
        String detail = message != null && message.matches("[A-Za-z0-9_.$]{1,80}") ? ":" + message : "";
        return failure.getClass().getSimpleName() + detail;
    }

    /** Raw frame log of one receiver generation: the first frames, then decoded mask changes only. */
    static final class FrameLog {
        private final long generation;
        private int frames;
        private int lastMask = Integer.MIN_VALUE;

        FrameLog(long generation) { this.generation = generation; }

        /** The line to log for this callback buffer, or null when it is not logged. */
        synchronized String line(byte[] frame, int mask) {
            frames++;
            boolean changed = mask != -2 && mask != lastMask;
            if (mask != -2) lastMask = mask;
            String body = "generation=" + generation + " frame=" + frames
                    + " length=" + (frame == null ? -1 : frame.length)
                    + " layout=" + KeyFobCanDecoder.layout(frame) + " mask=" + mask
                    + " meaning=" + meaning(mask) + " hex=" + hex(frame);
            if (frames <= RAW_FRAME_LOG_LIMIT) {
                return LOG_PREFIX + "raw " + body + (frames == RAW_FRAME_LOG_LIMIT
                        ? " (limit reached; later frames are logged only when the CAN 384 mask changes)" : "");
            }
            return changed ? LOG_PREFIX + "mask change " + body : null;
        }
    }

    static String meaning(int mask) {
        switch (mask) {
            case -2: return "unrelated";
            case -1: return "unknown_layout";
            case 0: return "no_key_event";
            case 4: return "key_away";
            case 8: return "key_detected";
            default: return "unknown_event";
        }
    }

    /** Remembers the last logged state; true when the given state differs from it. */
    public static final class ChangeLog {
        private String last;

        public synchronized boolean changed(String state) {
            if (state.equals(last)) return false;
            last = state;
            return true;
        }
    }

    /** The receiver lease answer, without its frames or timestamps. */
    public static String receiverState(boolean wanted, boolean allowed, JSONObject receiver) {
        return "receiver wanted=" + wanted + " allowed=" + allowed
                + " active=" + receiver.optBoolean("active") + " registered=" + receiver.optBoolean("registered")
                + " tableRegistered=" + receiver.optBoolean("tableRegistered")
                + " reason=" + receiver.optString("reason") + " generation=" + receiver.optLong("generation", -1L);
    }

    /** The key search answer, without timestamps or ids. */
    public static String searchState(boolean wanted, boolean allowed, JSONObject search) {
        JSONObject runtime = search == null ? null : search.optJSONObject("runtime");
        if (runtime == null) return "key search wanted=" + wanted + " allowed=" + allowed + " started=false";
        return "key search wanted=" + wanted + " allowed=" + allowed
                + " active=" + runtime.optBoolean("active") + " requestAccepted=" + runtime.opt("requestAccepted")
                + " returnCode=" + runtime.opt("requestReturnCode") + " state=" + runtime.optString("state")
                + " status=" + runtime.optString("status") + " reason=" + runtime.optString("reason")
                + " progressObserved=" + runtime.opt("progressObserved")
                + " lastCallbackRaw=" + runtime.opt("lastCallbackRaw")
                + " keyModule=" + runtime.optString("keyModule", "single")
                + " cleanupFailure=" + search.optBoolean("cleanupFailure");
    }

    /** The app worker's state from a fob observation envelope. */
    public static String appState(JSONObject envelope) {
        JSONObject runtime = envelope.optJSONObject("runtime");
        JSONObject scope = envelope.optJSONObject("scope");
        JSONObject experiment = runtime == null ? null : runtime.optJSONObject("d50fExperiment");
        return "app path=" + (experiment == null ? "not_reported" : experiment.optString("path"))
                + " platform=" + (experiment == null ? "unknown" : experiment.optString("platform"))
                + " reason=" + (runtime == null ? "unknown" : runtime.optString("reason"))
                + " registered=" + (runtime != null && runtime.optBoolean("registered"))
                + " tableRegistered=" + (runtime != null && runtime.optBoolean("tableRegistered"))
                + " power=" + (scope == null ? -1 : scope.optInt("power", -1))
                + " driverLock=" + (scope == null ? -1 : scope.optInt("driverLock", -1))
                + " rawMask=" + envelope.optInt("rawMask", -1);
    }
}

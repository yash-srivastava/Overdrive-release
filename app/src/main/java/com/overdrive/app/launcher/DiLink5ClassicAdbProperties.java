package com.overdrive.app.launcher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The BYD properties that switch on classic (non-TLS) wireless ADB on port 5555, and the
 * write/verify sequence the DiLink 5 recovery runs through the head unit's settings property
 * service.
 *
 * <p>The two {@code wiress} keys (BYD's spelling) are the ones BYD's own developer-tools
 * wireless-ADB switch writes; the two port keys are the standard adbd TCP port properties.
 * Sequence: read the config keys of the chosen {@link Scope}, write each one whose value differs,
 * then pulse the trigger (on → off → on, or a plain rising edge when it is not on), settle, and
 * read everything back. Only an exact read-back counts as {@link Status#VERIFIED}. Once the
 * trigger's off write has been attempted, the trigger is always put back on, also when a later
 * step throws.
 *
 * <p>Pure logic with no Android imports: the Binder calls arrive through {@link Properties}, so
 * the sequence is unit-tested on a plain JVM.
 */
public final class DiLink5ClassicAdbProperties {

    /** BYD wireless-ADB switch (persists across reboots). */
    public static final String WIRELESS_SWITCH = "persist.sys.adb.wiress.enable";
    public static final String WIRELESS_SWITCH_ON = "true";
    /** adbd TCP port read at adbd start: persistent and volatile copy. */
    public static final String PERSIST_TCP_PORT = "persist.adb.tcp.port";
    public static final String SERVICE_TCP_PORT = "service.adb.tcp.port";
    public static final String TCP_PORT = "5555";
    /** BYD wireless-ADB trigger; its rising edge (re)starts the classic listener. Volatile. */
    public static final String TRIGGER = "sys.connect.adb.wiress";
    public static final String TRIGGER_ON = "1";
    public static final String TRIGGER_OFF = "0";

    /** Pause between the trigger's off and on writes. */
    static final long TRIGGER_OFF_SETTLE_MS = 1_000L;
    /** Pause after the trigger's on write before the read-back. */
    static final long TRIGGER_ON_SETTLE_MS = 2_500L;

    /** Which config keys a run writes. The trigger is pulsed in both scopes. */
    public enum Scope {
        /** Only properties that reset at reboot: the volatile port. For automatic recovery. */
        VOLATILE,
        /** Also BYD's wireless switch and the persistent port, which survive a reboot. Owner-confirmed only. */
        PERSISTENT
    }

    private static final Map<String, String> VOLATILE_CONFIG;
    private static final Map<String, String> PERSISTENT_CONFIG;

    static {
        Map<String, String> volatileConfig = new LinkedHashMap<>();
        volatileConfig.put(SERVICE_TCP_PORT, TCP_PORT);
        VOLATILE_CONFIG = Collections.unmodifiableMap(volatileConfig);

        Map<String, String> persistentConfig = new LinkedHashMap<>();
        persistentConfig.put(WIRELESS_SWITCH, WIRELESS_SWITCH_ON);
        persistentConfig.put(PERSIST_TCP_PORT, TCP_PORT);
        persistentConfig.put(SERVICE_TCP_PORT, TCP_PORT);
        PERSISTENT_CONFIG = Collections.unmodifiableMap(persistentConfig);
    }

    /** Config keys in write order, with their wanted values. The trigger is not in this map. */
    static Map<String, String> config(Scope scope) {
        return scope == Scope.PERSISTENT ? PERSISTENT_CONFIG : VOLATILE_CONFIG;
    }

    /** Short labels used in result details (the StageResult detail is length-capped). */
    private static String label(String key) {
        switch (key) {
            case WIRELESS_SWITCH: return "wireless";
            case PERSIST_TCP_PORT: return "persistPort";
            case SERVICE_TCP_PORT: return "servicePort";
            case TRIGGER: return "trigger";
            default: return key;
        }
    }

    private DiLink5ClassicAdbProperties() {}

    /** Property access through the vendor service. {@code get} may return null when unreadable. */
    public interface Properties {
        String get(String key) throws Exception;

        void set(String key, String value) throws Exception;
    }

    /** Interruptible pause. */
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    public enum Status {
        /** Every property of the scope read back with the wanted value after the pulse. */
        VERIFIED,
        /** The pulse ran, but at least one property did not read back as wanted. */
        NOT_VERIFIED,
        /** The service did not take the trigger's off write; the trigger was left on, no pulse. */
        TRIGGER_STUCK
    }

    /** Result of {@link #apply}: a status, the keys written, and a short loggable detail. */
    public static final class Outcome {
        public final Status status;
        public final List<String> written;
        public final String detail;

        Outcome(Status status, List<String> written, String detail) {
            this.status = status;
            this.written = Collections.unmodifiableList(new ArrayList<>(written));
            this.detail = detail;
        }
    }

    /**
     * Runs the sequence for {@code scope}. Exceptions from {@code props} or {@code sleeper}
     * propagate to the caller (which maps them to its own outcome); before they do, a trigger this
     * call may have switched off is switched back on, best effort.
     */
    public static Outcome apply(Properties props, Sleeper sleeper, Scope scope) throws Exception {
        List<String> written = new ArrayList<>();
        for (Map.Entry<String, String> wanted : config(scope).entrySet()) {
            if (!wanted.getValue().equals(props.get(wanted.getKey()))) {
                props.set(wanted.getKey(), wanted.getValue());
                written.add(wanted.getKey());
            }
        }

        boolean restoreTrigger = false;
        try {
            if (TRIGGER_ON.equals(props.get(TRIGGER))) {
                // Armed before the call: an off write that lands but loses its reply still gets
                // undone. At worst this rewrites "1" over an unchanged "1".
                restoreTrigger = true;
                props.set(TRIGGER, TRIGGER_OFF);
                written.add(TRIGGER);
                if (!TRIGGER_OFF.equals(props.get(TRIGGER))) {
                    props.set(TRIGGER, TRIGGER_ON);
                    restoreTrigger = false;
                    return new Outcome(Status.TRIGGER_STUCK, written,
                            "trigger off not taken" + writtenSuffix(written));
                }
                sleeper.sleep(TRIGGER_OFF_SETTLE_MS);
            } else {
                written.add(TRIGGER);
            }
            props.set(TRIGGER, TRIGGER_ON);
            restoreTrigger = false;
        } finally {
            if (restoreTrigger) {
                try {
                    props.set(TRIGGER, TRIGGER_ON);
                } catch (Throwable ignored) {
                    // Best effort; the original failure is what the caller reports.
                }
            }
        }

        sleeper.sleep(TRIGGER_ON_SETTLE_MS);
        StringBuilder mismatches = new StringBuilder();
        for (Map.Entry<String, String> wanted : expected(scope).entrySet()) {
            String actual = props.get(wanted.getKey());
            if (!wanted.getValue().equals(actual)) {
                mismatches.append(' ').append(label(wanted.getKey())).append("='")
                        .append(actual == null ? "?" : clip(actual)).append('\'');
            }
        }
        if (mismatches.length() == 0) {
            return new Outcome(Status.VERIFIED, written, "verified" + writtenSuffix(written));
        }
        return new Outcome(Status.NOT_VERIFIED, written, "not verified:" + mismatches);
    }

    /** Every property of {@code scope} with its wanted value, config keys first, trigger last. */
    static Map<String, String> expected(Scope scope) {
        Map<String, String> all = new LinkedHashMap<>(config(scope));
        all.put(TRIGGER, TRIGGER_ON);
        return all;
    }

    private static String writtenSuffix(List<String> written) {
        StringBuilder out = new StringBuilder(" wrote");
        for (String key : written) {
            out.append(' ').append(label(key));
        }
        return out.toString();
    }

    private static String clip(String value) {
        return value.length() > 12 ? value.substring(0, 12) : value;
    }
}

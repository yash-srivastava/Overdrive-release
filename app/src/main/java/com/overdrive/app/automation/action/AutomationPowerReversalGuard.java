package com.overdrive.app.automation.action;

/**
 * Stops automations from switching the car on and off in turn, e.g. a rule that powers on when the
 * phone is Near and another that powers off when it is Away, with the phone at the edge of both.
 * An automatic power-on is held back for {@link #WINDOW_MS} after a different automatic run switched
 * the car off. Switching off is never held back (off and locked is the safe end state), and runs
 * started by hand (Run now, key mappings, the launcher) are never held back or counted.
 */
final class AutomationPowerReversalGuard {
    static final long WINDOW_MS = 60_000L;
    static final String POWER_ON = "/api/vehicle/power-on";
    static final String POWER_OFF = "/api/vehicle/power-off";

    private static Long offExecution;
    private static long offAtMs;

    private AutomationPowerReversalGuard() {}

    /**
     * How long ago a different automatic run switched the car off, when that holds back this power-on,
     * or -1 when the request may run. {@code execution} is the automatic run's token, null by hand.
     */
    static synchronized long heldForMs(String path, Long execution, long nowMs) {
        if (execution == null || offExecution == null || !is(path, POWER_ON)) return -1;
        if (execution.equals(offExecution)) return -1;
        long since = nowMs - offAtMs;
        return since >= 0 && since < WINDOW_MS ? since : -1;
    }

    /** Note a finished request; only a successful automatic power-off is remembered. */
    static synchronized void ran(String path, Long execution, boolean succeeded, long nowMs) {
        if (execution == null || !succeeded || !is(path, POWER_OFF)) return;
        offExecution = execution;
        offAtMs = nowMs;
    }

    static synchronized void clear() {
        offExecution = null;
        offAtMs = 0;
    }

    private static boolean is(String path, String route) {
        return path != null && (path.equals(route) || path.startsWith(route + "?"));
    }
}

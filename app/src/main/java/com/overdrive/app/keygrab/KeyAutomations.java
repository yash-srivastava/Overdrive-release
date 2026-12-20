package com.overdrive.app.keygrab;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.action.MediaKeyAction;
import com.overdrive.app.logging.DaemonLogger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Steering-key automations, evaluated in the grab loop before the key bindings.
 *
 * <p>On a key's DOWN, {@link Automations#matchKeyNow} picks the first automatic automation
 * with a "Steering-wheel key" trigger for that key whose conditions hold now. When one
 * matches, the DOWN is consumed, its top-level "Media key to app" actions run here on
 * the key thread (with the pressed key), and its other actions run in order on a separate
 * single-thread executor through {@link Automations#runKeyActions}. The keycode is remembered
 * so its REPEATs and its UP are consumed too. When none matches, the key goes on to the
 * bindings / app bridge unchanged.
 */
final class KeyAutomations {

    private static final DaemonLogger log = DaemonLogger.getInstance("KeyGrab");

    /** Keycode whose DOWN an automation consumed → that automation's label, until its UP. */
    private static final Map<Integer, String> held = new HashMap<>();

    /** Longest a key waits for its automation check (the key loop drops keys older than 300 ms). */
    static final long MATCH_DEADLINE_MS = 200;
    private static final ExecutorService MATCHER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "KeyAutomationMatch");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService runner = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "KeyAutomation");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean warm;

    private KeyAutomations() {}

    /**
     * Loads the automation engine off the key loop (its class init reads the saved automations
     * from disk), so the first key press does not pay for it. Called from the config thread.
     */
    static void warmUp() {
        if (warm) return;
        try {
            Automations.isDisabled();
            warm = true;
        } catch (Throwable t) {
            log.warn("key automations: engine not available yet: " + t);
        }
    }

    /**
     * A top-level "Navigate" (uiNav) action with target home or back, run inline by sending
     * KEYCODE_HOME / KEYCODE_BACK through the uinput clone: a few milliseconds, where the action's
     * own path (a shell input keyevent) took 1.5-3 s (2026-11-24: Home 3 s after the press).
     * False when it is another action, or the key layout has no raw code for that key; the
     * action then runs the ordinary way.
     */
    private static boolean injectNav(AutomationAction a, StringBuilder inline) {
        if (!"uiNav".equals(a.getType())) return false;
        Object target = a.getVariables().get("target");
        int key = "home".equals(target) ? android.view.KeyEvent.KEYCODE_HOME
                : "back".equals(target) ? android.view.KeyEvent.KEYCODE_BACK : -1;
        if (key < 0) return false;
        long s0 = System.nanoTime();
        if (!KeyGrabDaemon.injectAndroidKey(key)) return false;
        inline.append("; ").append(target).append(" injected ")
                .append((System.nanoTime() - s0) / 1_000_000).append("ms");
        return true;
    }

    /**
     * True when an enabled automation has a steering-key trigger for this key (conditions not
     * checked), so the daemon asks about the key instead of passing it. Microseconds; key loop.
     */
    static boolean hasTrigger(int code) {
        if (!warm) return false;
        try {
            return Automations.hasKeyTrigger(code);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Handles one key event. Returns a log text when an automation consumed it, or null when
     * the key should go on to the bindings. Runs on the key loop.
     */
    static String handle(int code, int value) {
        if (value == 0) {
            String label;
            synchronized (held) { label = held.remove(code); }
            return label == null ? null : "key=" + code + " UP consumed (automation " + label + ")";
        }
        if (value == 2) {
            String label;
            synchronized (held) { label = held.get(code); }
            return label == null ? null : "key=" + code + " REPEAT consumed (automation " + label + ")";
        }

        long t0 = System.nanoTime();
        Automations.KeyMatch m;
        java.util.concurrent.Future<Automations.KeyMatch> f = MATCHER.submit(() -> Automations.matchKeyNow(code));
        try {
            m = f.get(MATCH_DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException slow) {
            // A condition read is stuck (seen: 650 ms). Hold the key no longer: it goes on to the
            // bindings as if no automation matched, and the late result is thrown away.
            f.cancel(true);
            log.warn("key=" + code + " DOWN: automation check over " + MATCH_DEADLINE_MS + " ms, key goes on");
            return null;
        } catch (Throwable t) {
            log.warn("key=" + code + " DOWN: automation match failed, pass: " + t);
            return null;
        }
        if (m == null) return null;                 // no automation for this key
        if (m.automation == null) {
            log.info("key=" + code + " DOWN: no automation matched (" + m.detail + ", "
                    + m.micros / 1000 + "ms) -> bindings");
            return null;
        }

        String label = m.label();
        synchronized (held) { held.put(code, label); }

        List<AutomationAction> rest = new ArrayList<>();
        StringBuilder inline = new StringBuilder();
        for (AutomationAction a : m.automation.getActions()) {
            if (MediaKeyAction.isMediaKey(a)) {
                long s0 = System.nanoTime();
                String r;
                try {
                    r = MediaKeyAction.sendNow(a, code);
                } catch (Throwable t) {
                    r = "failed: " + t;
                }
                inline.append("; ").append(r).append(' ')
                        .append((System.nanoTime() - s0) / 1_000_000).append("ms");
            } else if (injectNav(a, inline)) {
                // done inline: Home/Back sent through the uinput clone
            } else if (com.overdrive.app.automation.action.AppCommandAction.isAppCommand(a)) {
                inline.append("; ").append(com.overdrive.app.automation.action.AppCommandAction.sendNow(a));
            } else if (com.overdrive.app.automation.action.CarKeyAction.isCarKey(a)) {
                // Only the clone press runs here; its input keyevent fallback waits up to 5 s, so it goes
                // to the automation runner with the other actions.
                String pressed = com.overdrive.app.automation.action.CarKeyAction.pressThroughCloneNow(a);
                if (pressed != null) inline.append("; ").append(pressed);
                else rest.add(a);
            } else {
                rest.add(a);
            }
        }
        final String id = m.id;
        final com.overdrive.app.automation.Automation automation = m.automation;
        try {
            runner.execute(() -> {
                MediaKeyAction.KEY_CONTEXT.set(code);
                try {
                    Automations.runKeyActions(id, automation, rest);
                } catch (Throwable t) {
                    log.warn("key automation " + label + " actions failed: " + t);
                } finally {
                    MediaKeyAction.KEY_CONTEXT.remove();
                }
            });
        } catch (Throwable t) {
            log.warn("key automation " + label + ": could not start other actions: " + t);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        return "key=" + code + " DOWN consumed by automation " + label + " (" + m.detail
                + ", match " + m.micros / 1000 + "ms, total " + ms + "ms" + inline
                + (rest.isEmpty() ? "" : "; " + rest.size() + " other action(s) queued") + ")";
    }
}

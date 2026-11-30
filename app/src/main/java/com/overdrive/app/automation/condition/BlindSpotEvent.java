package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.logging.DaemonLogger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Publishes blind-spot, rear-cross-traffic, and door-open warning families as
 * distinct per-side automation states, and blind spot on either side, which is all a car
 * that doesn't report the side (DiLink 3.0's BSD state) can say.
 *
 * <p><b>What this is not.</b> This is the OEM's radar warning — "is there a
 * vehicle beside me right now" — not the side-camera blind-spot overlay. The two
 * are unrelated: the overlay is a video feature in the app process, this is a
 * daemon-side vehicle signal.
 *
 * <p><b>Belt and braces, because the raw signal is a pulse.</b> The HAL reports
 * these warnings as momentary events, not as a level that stays asserted for the
 * duration of the hazard. Two paths therefore feed the same state:
 * <ul>
 *   <li><b>Instant</b> — the ADAS {@code onDataEventChanged} callback calls
 *       {@link #onAlert} the moment a warning arrives. This is what makes the
 *       trigger feel immediate.</li>
 *   <li><b>Poll</b> — a fast self-gated poll reads the same registers, covering
 *       trims where the filtered event registration isn't honoured. Without it a
 *       firmware that never delivers the event would silently never fire.</li>
 * </ul>
 *
 * <p><b>Alert hold.</b> A pulse can't be published raw: "on" would be followed by
 * "off" on the very next tick, so a rule would see a strobe rather than a
 * warning. Any alert therefore holds "on" for {@link #ALERT_HOLD_MS}, and only a
 * genuinely quiet window publishes "off". The hold is refreshed by every new
 * alert, so a sustained hazard stays "on" throughout.
 *
 * <p><b>Zero cost unless a blind-spot automation exists.</b> The fallback task is absent
 * while neither side is referenced. The instant callback also returns before touching state
 * when its side has no enabled reference.
 */
public final class BlindSpotEvent {
    private static final DaemonLogger logger = DaemonLogger.getInstance("Automations");

    // A blind-spot hazard is a fast-moving situation, so sample at the same rate
    // as the other safety-relevant inputs. Only paid while a blind-spot
    // automation exists (see poll()).
    private static final long POLL_MS = 250L;
    private static final ConditionalPoller poller = new ConditionalPoller(
            "blind spot",
            POLL_MS,
            BlindSpotEvent::referenced,
            BlindSpotEvent::sample);

    // How long an alert holds "on" after the last warning. Must exceed the poll
    // interval by a wide margin so the hold spans several ticks; a few seconds
    // also matches how long the hazard itself realistically persists (a
    // overtaking vehicle clearing the blind spot). Too short strobes the event,
    // too long lags the "clear" edge.
    private static final long ALERT_HOLD_MS = 4000L;

    // Per-side clock of the last observed alert. 0 = never alerted.
    private static final AtomicLong lastLeftAlertMs = new AtomicLong(0);
    private static final AtomicLong lastRightAlertMs = new AtomicLong(0);
    // either side: a side alarm, or the BSD state on a car that doesn't say which side
    private static final AtomicLong lastAnyAlertMs = new AtomicLong(0);
    private static final AtomicLong lastRctaLeftAlertMs = new AtomicLong(0);
    private static final AtomicLong lastRctaRightAlertMs = new AtomicLong(0);
    private static final AtomicLong lastDowLeftAlertMs = new AtomicLong(0);
    private static final AtomicLong lastDowRightAlertMs = new AtomicLong(0);
    // Whether each side is currently published as "on", so the hold expiry only
    // publishes the "off" edge once instead of every tick.
    private static final AtomicBoolean leftOn = new AtomicBoolean(false);
    private static final AtomicBoolean rightOn = new AtomicBoolean(false);
    private static final AtomicBoolean anyOn = new AtomicBoolean(false);
    private static final AtomicBoolean rctaLeftOn = new AtomicBoolean(false);
    private static final AtomicBoolean rctaRightOn = new AtomicBoolean(false);
    private static final AtomicBoolean dowLeftOn = new AtomicBoolean(false);
    private static final AtomicBoolean dowRightOn = new AtomicBoolean(false);
    // A side located during the BSD state's current warning: while the state keeps warning without naming
    // it, that side is unknown rather than clear, so it stays on (see keptSide). Guarded by the class lock.
    private static final class Keep {
        boolean on;
        int quiet;     // reads in a row without the warning
        long seenMs;   // the last read or event for this side

        void end() {
            on = false;
            quiet = 0;
        }
    }
    private static final Keep leftKeep = new Keep();
    private static final Keep rightKeep = new Keep();
    // More than two polls from one successful read's end to the next one's start, with a poll's slack:
    // nothing shows the state kept warning in between.
    private static final long KEEP_GAP_MS = 3 * POLL_MS;
    // When the last successful read started and returned (wall clock); a failed read shows nothing. Guarded by
    // the class lock.
    private static long lastReadStartMs;
    private static long lastReadEndMs;
    // Whether a readable value has ever been seen. Until then nothing is
    // published: an unreadable sensor must not assert "clear", and the automation
    // layer ignores the first transition out of an unseeded state, so seeding an
    // explicit "off" is what makes the FIRST real alert fire.
    private static final AtomicBoolean seeded = new AtomicBoolean(false);
    // whether the last tick kept the automation states current; the first that does so again is a
    // baseline, not an edge (the widget can keep the poll running while automations are off)
    private static volatile boolean statesLive = false;

    // Last radar blind-spot alert per side for the glass widgets (elapsedRealtime, so a wall-clock
    // correction can't hold a zone lit), stamped whether or not any automation references the signal.
    private static final AtomicLong widgetLeftMs = new AtomicLong(0);
    private static final AtomicLong widgetRightMs = new AtomicLong(0);
    // the BSD state's warning, side unknown: a level, so it needs only to outlast a summary poll
    private static final AtomicLong widgetAnyMs = new AtomicLong(0);
    private static final long ANY_HOLD_MS = 2000L;

    private BlindSpotEvent() {}

    /** 1 while a blind-spot alert on that side is inside the hold window, else 0. */
    public static int widgetLevel(boolean left) {
        return widgetLevel(left, android.os.SystemClock.elapsedRealtime());
    }

    static int widgetLevel(boolean left, long nowMs) {
        long at = (left ? widgetLeftMs : widgetRightMs).get();
        return at > 0 && nowMs - at < ALERT_HOLD_MS ? 1 : 0;
    }

    /** 1 while the car reports a vehicle in a blind spot without saying which side, else 0. */
    public static int widgetLevelAny() {
        return widgetLevelAny(android.os.SystemClock.elapsedRealtime());
    }

    static int widgetLevelAny(long nowMs) {
        long at = widgetAnyMs.get();
        return at > 0 && nowMs - at < ANY_HOLD_MS ? 1 : 0;
    }

    /**
     * The glass widgets' power graphic shows blind-spot zones: widgets on, the zones on, and the
     * power widget listed. While it does, the radar is polled even with no automation, so a vehicle
     * that stays beside us keeps its zone lit (the event path only delivers edges).
     */
    private static boolean widgetWanted() {
        try {
            org.json.JSONObject g = com.overdrive.app.config.UnifiedConfigManager.loadConfig().optJSONObject("glassWidgets");
            if (g == null || !g.optBoolean("enabled", false) || !g.optBoolean("showBlindSpot", true)) return false;
            org.json.JSONArray w = g.optJSONArray("widgets");
            if (w == null) return true; // the default list includes power
            for (int i = 0; i < w.length(); i++) if ("power".equals(w.optString(i))) return true;
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void stampWidget(int packed, String via) {
        stampWidget(packed, via, android.os.SystemClock.elapsedRealtime());
    }

    // Beside a named side the BSD state still stamps "any": the side the read does not name is unknown.
    static void stampWidget(int packed, String via, long now) {
        // the field log notes a zone lighting, not every tick that keeps it lit
        if ((packed & com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT) != 0) {
            if (widgetLevel(true, now) == 0) com.overdrive.app.byd.AdasDiag.zone(true, via);
            widgetLeftMs.set(now);
        }
        if ((packed & com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT) != 0) {
            if (widgetLevel(false, now) == 0) com.overdrive.app.byd.AdasDiag.zone(false, via);
            widgetRightMs.set(now);
        }
        if ((packed & com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT) != 0) {
            if (widgetLevelAny(now) == 0) com.overdrive.app.byd.AdasDiag.zoneAny(via);
            widgetAnyMs.set(now);
        }
    }

    private static boolean referenced() {
        return widgetWanted() || automationReferenced()
                || com.overdrive.app.proximity.ProximityBlindSpotMonitor.wantsPoll();
    }

    private static boolean automationReferenced() {
        return Automations.isEventReferenced(BydEvent.BLIND_SPOT_LEFT)
                || Automations.isEventReferenced(BydEvent.BLIND_SPOT_RIGHT)
                || Automations.isEventReferenced(BydEvent.BLIND_SPOT_ANY)
                || Automations.isEventReferenced(BydEvent.REAR_CROSS_TRAFFIC_LEFT)
                || Automations.isEventReferenced(BydEvent.REAR_CROSS_TRAFFIC_RIGHT)
                || Automations.isEventReferenced(BydEvent.DOOR_OPEN_WARNING_LEFT)
                || Automations.isEventReferenced(BydEvent.DOOR_OPEN_WARNING_RIGHT);
    }

    public static void refresh() {
        poller.refresh();
        try {
            boolean widget = widgetWanted();
            com.overdrive.app.byd.AdasDiag.state("Blind-spot poll", referenced()
                    ? "on (" + (widget ? "power widget"
                            : automationReferenced() ? "automations only" : "proximity recording") + ")"
                    : "off (no power widget with blind-spot zones, no blind-spot automation)");
        } catch (Throwable ignored) { }
    }

    /**
     * Instant entry point, called from the ADAS event callback when a warning for
     * one side arrives. Cheap and non-blocking: it stamps the hold clock and
     * publishes "on" — no SDK read, no scheduling.
     */
    public static void onAlert(boolean left) {
        onAlert(left
                ? com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT
                : com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT);
    }

    public static void onAlert(int warningBit) {
        try {
            EventData key;
            AtomicLong lastAlert;
            AtomicBoolean on;
            switch (warningBit) {
                case com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT:
                    key = BydEvent.BLIND_SPOT_LEFT;
                    lastAlert = lastLeftAlertMs;
                    on = leftOn;
                    break;
                case com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT:
                    key = BydEvent.BLIND_SPOT_RIGHT;
                    lastAlert = lastRightAlertMs;
                    on = rightOn;
                    break;
                case com.overdrive.app.byd.BydDataCollector.RCTA_LEFT_BIT:
                    key = BydEvent.REAR_CROSS_TRAFFIC_LEFT;
                    lastAlert = lastRctaLeftAlertMs;
                    on = rctaLeftOn;
                    break;
                case com.overdrive.app.byd.BydDataCollector.RCTA_RIGHT_BIT:
                    key = BydEvent.REAR_CROSS_TRAFFIC_RIGHT;
                    lastAlert = lastRctaRightAlertMs;
                    on = rctaRightOn;
                    break;
                case com.overdrive.app.byd.BydDataCollector.DOW_LEFT_BIT:
                    key = BydEvent.DOOR_OPEN_WARNING_LEFT;
                    lastAlert = lastDowLeftAlertMs;
                    on = dowLeftOn;
                    break;
                case com.overdrive.app.byd.BydDataCollector.DOW_RIGHT_BIT:
                    key = BydEvent.DOOR_OPEN_WARNING_RIGHT;
                    lastAlert = lastDowRightAlertMs;
                    on = dowRightOn;
                    break;
                default:
                    return;
            }
            stampWidget(warningBit, "event");
            com.overdrive.app.proximity.ProximityBlindSpotMonitor.onAlertEvent(warningBit);
            long now = System.currentTimeMillis();
            // a side's alarm is also an either-side alert
            boolean side = warningBit == com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT
                    || warningBit == com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT;
            if (side) eventLocated(warningBit == com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT, now);
            if (side && Automations.isEventReferenced(BydEvent.BLIND_SPOT_ANY)) {
                lastAnyAlertMs.set(now);
                publish(BydEvent.BLIND_SPOT_ANY, anyOn, true);
            }
            if (!Automations.isEventReferenced(key)) return;
            // publish() seeds the baseline itself, which matters when an alert beats
            // the poll to it: the automation layer ignores a transition out of an
            // unseeded state, so publishing "on" with nothing stored would silently
            // swallow the very first alert — the event that matters most.
            lastAlert.set(now);
            publish(key, on, true);
        } catch (Throwable t) {
            logger.error("Failed to handle ADAS warning alert", t);
        }
    }

    /**
     * Publish the "clear" baseline once, so the state map holds a known previous
     * value before any alert edge.
     *
     * <p>Synchronized, not a bare CAS. A CAS only guarantees that one thread
     * publishes — it does NOT stop a second thread from racing ahead and
     * publishing "on" while the seeding thread is still between its CAS and its
     * update. That interleaving stores "on" against a null previous value, which
     * the automation layer discards as seeding, so the first genuine alert would
     * be silently swallowed and then followed by a phantom "off". Holding the lock
     * across the publish makes the seed atomic with respect to the alert paths,
     * which both call this first.
     */
    private static synchronized void seedIfNeeded() {
        if (seeded.compareAndSet(false, true)) {
            // Published INSIDE the lock, unlike an alert edge. This is what
            // establishes the ordering: a thread that wants to publish "on" must
            // take the same monitor, so it cannot get there until these two
            // updates have landed. It happens once per process and touches only an
            // in-memory map, so the brief hold is not a stall risk.
            Automations.update(BydEvent.BLIND_SPOT_LEFT, "off");
            Automations.update(BydEvent.BLIND_SPOT_RIGHT, "off");
            Automations.update(BydEvent.BLIND_SPOT_ANY, "off");
            Automations.update(BydEvent.REAR_CROSS_TRAFFIC_LEFT, "off");
            Automations.update(BydEvent.REAR_CROSS_TRAFFIC_RIGHT, "off");
            Automations.update(BydEvent.DOOR_OPEN_WARNING_LEFT, "off");
            Automations.update(BydEvent.DOOR_OPEN_WARNING_RIGHT, "off");
        }
    }

    /**
     * Release a held "on" once its window has elapsed, without reading the SDK.
     * Safety net for the instant path, which publishes the alert edge but relies
     * on a timer for the clear edge.
     */
    private static void expireHolds() {
        expireHolds(System.currentTimeMillis());
    }

    private static void expireHolds(long now) {
        if (!leftOn.get() && !rightOn.get() && !anyOn.get()
                && !rctaLeftOn.get() && !rctaRightOn.get()
                && !dowLeftOn.get() && !dowRightOn.get()) {
            return;
        }
        reconcile(BydEvent.BLIND_SPOT_LEFT, false, lastLeftAlertMs, leftOn, now);
        reconcile(BydEvent.BLIND_SPOT_RIGHT, false, lastRightAlertMs, rightOn, now);
        reconcile(BydEvent.BLIND_SPOT_ANY, false, lastAnyAlertMs, anyOn, now);
        reconcile(BydEvent.REAR_CROSS_TRAFFIC_LEFT, false,
                lastRctaLeftAlertMs, rctaLeftOn, now);
        reconcile(BydEvent.REAR_CROSS_TRAFFIC_RIGHT, false,
                lastRctaRightAlertMs, rctaRightOn, now);
        reconcile(BydEvent.DOOR_OPEN_WARNING_LEFT, false,
                lastDowLeftAlertMs, dowLeftOn, now);
        reconcile(BydEvent.DOOR_OPEN_WARNING_RIGHT, false,
                lastDowRightAlertMs, dowRightOn, now);
    }

    /**
     * A read that started at {@code startMs} and failed: an unknown read for each side's keep, then the holds run
     * out as usual. It does not count as a read for the gap check.
     */
    static void failedRead(long startMs) {
        noWarning(leftKeep, false, startMs);
        noWarning(rightKeep, false, startMs);
        expireHolds(startMs);
    }

    /**
     * Read the live warning registers and reconcile both sides against the hold.
     * Re-guards on {@code isDisabled} so a race that disables the last automation
     * mid-tick is a no-op.
     */
    /**
     * Read the warning registers NOW and publish, for the editor's live-value hints. The poll below
     * only samples while an enabled rule references the signal, so in the editor blindSpot had no
     * publisher and read "not reported yet on this car". Store-only while nothing is enabled
     * (Automations.update forces {@code fire = false}), so it cannot raise a false alert.
     */
    public static void seedForEditor() {
        try { sample(); } catch (Throwable ignored) { /* best-effort hint */ }
    }

    private static void sample() {
        // Seed-aware like the other samplers: with nothing enabled this returned before publishing,
        // so blindSpot read "not reported yet on this car" in the editor. Storing is not firing —
        // Automations.update forces fire=false while disabled.
        boolean widget = widgetWanted();
        boolean record = com.overdrive.app.proximity.ProximityBlindSpotMonitor.wantsPoll();
        if (!widget && !record && Automations.isDisabled() && !Automations.editorSeedActive()) { statesStopped(); return; }
        // the widget's zones show only while driving: with the car off it alone reads nothing
        if (!Automations.editorSeedActive() && !automationReferenced()
                && !com.overdrive.app.byd.BydDataCollector.getInstance().isAccOn()) {
            statesStopped();
            expireHolds();
            return;
        }
        int packed;
        // stamped when it starts, so a read that stalls in the HAL opens no gap
        long startedMs = System.currentTimeMillis();
        try {
            packed = com.overdrive.app.byd.BydDataCollector.getInstance().readAdasWarningsNow();
        } catch (Throwable t) {
            // ADAS device unreachable this tick. Do NOT just return: if a side is
            // currently held "on", nothing else would ever release it and the
            // state would read "occupied" forever. Expire the hold instead, so an
            // unreadable sensor decays to "clear" rather than latching.
            failedRead(startedMs);
            return;
        }
        long endedMs = System.currentTimeMillis();
        // -1 = unavailable. Same reasoning as above — never publish a fresh state
        // from a non-reading, but still let an outstanding hold expire.
        if (packed < 0) {
            failedRead(startedMs);
            return;
        }
        if (widget) stampWidget(packed, "poll");
        if (record) com.overdrive.app.proximity.ProximityBlindSpotMonitor.onPollSample(packed);
        // the widget alone keeps the poll running; the automation states below still need automations on
        if (Automations.isDisabled() && !Automations.editorSeedActive()) { statesStopped(); return; }
        boolean baseline = !statesLive;
        // a read after a pause is a baseline: nothing shows the state kept warning across it
        if (baseline) endKeeps();
        statesLive = true;
        final int bits = packed;
        if (baseline) Automations.runSilentSeed(() -> applyStates(bits, startedMs, endedMs));
        else applyStates(bits, startedMs, endedMs);
    }

    /** A read that took no time, at wall-clock {@code now}. */
    static void applyStates(int packed, long now) {
        applyStates(packed, now, now);
    }

    /**
     * One warnings read that started at {@code now} and returned at {@code endMs} (wall clock). Either side also
     * counts a named side, so an either-side rule fires whether the car names the side (CAN on DiLink 3) or not
     * (BSD state). A located side stays on while the BSD state keeps warning ({@link #keptSide}).
     */
    static void applyStates(int packed, long now, long endMs) {
        seedIfNeeded();
        boolean unsided = (packed & com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT) != 0;
        // the BSD state answered without warning: it is quiet, so a keep ends at once
        boolean idle = !unsided && (packed & com.overdrive.app.byd.BydDataCollector.BS_AGGREGATE_KNOWN_BIT) != 0;
        readStarted(now, endMs);
        reconcile(BydEvent.BLIND_SPOT_LEFT,
                keptSide(leftKeep, (packed & com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT) != 0, unsided, idle, now),
                lastLeftAlertMs, leftOn, now);
        reconcile(BydEvent.BLIND_SPOT_RIGHT,
                keptSide(rightKeep, (packed & com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT) != 0, unsided, idle, now),
                lastRightAlertMs, rightOn, now);
        reconcile(BydEvent.BLIND_SPOT_ANY,
                (packed & (com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT
                        | com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT
                        | com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT)) != 0,
                lastAnyAlertMs, anyOn, now);
        reconcile(BydEvent.REAR_CROSS_TRAFFIC_LEFT,
                (packed & com.overdrive.app.byd.BydDataCollector.RCTA_LEFT_BIT) != 0,
                lastRctaLeftAlertMs, rctaLeftOn, now);
        reconcile(BydEvent.REAR_CROSS_TRAFFIC_RIGHT,
                (packed & com.overdrive.app.byd.BydDataCollector.RCTA_RIGHT_BIT) != 0,
                lastRctaRightAlertMs, rctaRightOn, now);
        reconcile(BydEvent.DOOR_OPEN_WARNING_LEFT,
                (packed & com.overdrive.app.byd.BydDataCollector.DOW_LEFT_BIT) != 0,
                lastDowLeftAlertMs, dowLeftOn, now);
        reconcile(BydEvent.DOOR_OPEN_WARNING_RIGHT,
                (packed & com.overdrive.app.byd.BydDataCollector.DOW_RIGHT_BIT) != 0,
                lastDowRightAlertMs, dowRightOn, now);
    }

    /**
     * Apply the hold to one side and publish only on a real edge.
     * {@code alerting} is whether the radar is warning for this side right now.
     */
    private static void reconcile(EventData key, boolean alerting,
                                  AtomicLong lastAlert, AtomicBoolean on, long now) {
        if (alerting) {
            lastAlert.set(now);
            publish(key, on, true);
            return;
        }
        if (!on.get()) return;                       // already clear — nothing to do
        long since = lastAlert.get();
        // Still inside the hold window → keep "on" so a pulsed warning doesn't
        // flicker. Only a quiet window publishes the "off" edge.
        if (since != 0 && (now - since) < ALERT_HOLD_MS) return;
        publish(key, on, false);
    }

    /**
     * Flip one side's published state, if it isn't already there.
     *
     * <p>The whole method is serialised, and the {@link Automations#update} call is
     * INSIDE the lock on purpose. The {@code on} flag is what suppresses duplicate
     * edges, so it must never disagree with the state map. Committing the flag
     * under the lock but delivering outside it lets two writer threads — the poller
     * and the HAL callback — commit in monitor order yet deliver in wall-clock
     * order: the flag then says "on" while the map says "off", and because the flag
     * is what gates publishing, every subsequent real alert is suppressed by the
     * very flag that failed to deliver. Keeping them together is the only way the
     * pair stays coherent.
     *
     * <p>Holding the monitor across the call is safe and bounded: it is taken
     * nowhere else, nothing reachable from {@code update} re-enters this class, and
     * the work it does is an in-memory map write plus condition evaluation — actions
     * are dispatched to a worker thread, never run inline. So the HAL callback
     * thread is not exposed to action latency.
     */
    private static synchronized void publish(EventData key, AtomicBoolean on, boolean value) {
        if (Automations.isDisabled()) {
            // With automations off, update() drops the write. Clearing our flags
            // rather than leaving them asserting a state we failed to publish is
            // what keeps the pair coherent: the next enabled tick re-seeds from a
            // known baseline instead of suppressing the first alert after re-enable.
            resetState();
            return;
        }
        // Reentrant: seeds (and publishes the baseline) if this is the first
        // activity, so an alert can never precede the baseline.
        seedIfNeeded();
        if (on.get() == value) return;   // already there — no edge to publish
        on.set(value);
        Automations.update(key, value ? "on" : "off");
    }

    /**
     * Whether a side alerts in this read: the read names it, or it was located and the BSD state, which does not
     * say which side it means, still warns. "Off" then means clear or gone (see {@link #noWarning}).
     */
    private static synchronized boolean keptSide(Keep k, boolean named, boolean unsided, boolean idle, long now) {
        if (named || (unsided && k.on)) {
            keep(k, now);
            return true;
        }
        noWarning(k, idle, now);
        return false;
    }

    private static synchronized void keep(Keep k, long now) {
        k.on = true;
        k.quiet = 0;
        k.seenMs = now;
    }

    /**
     * A read without the warning. A known quiet BSD state ends the keep at once; an unknown or failed read may be
     * a gap in the readings, so only the second in a row does. A read that started before this side's last read
     * or event is older evidence and changes nothing.
     */
    private static synchronized void noWarning(Keep k, boolean idle, long now) {
        if (now < k.seenMs) return;
        if (k.on && (idle || ++k.quiet >= 2)) k.end();
        k.seenMs = now;
    }

    /**
     * Ends the keeps when this read started more than two polls after the last successful read returned, or more
     * than a poll before that read started, which means the clock stepped back; either way nothing shows the state
     * kept warning. The editor's read can overlap a poll's, so the step compares starts, never a start with an end.
     */
    private static synchronized void readStarted(long startMs, long endMs) {
        if (lastReadEndMs != 0 && (startMs - lastReadEndMs > KEEP_GAP_MS || lastReadStartMs - startMs > POLL_MS)) {
            endKeeps();
        }
        lastReadStartMs = startMs;
        lastReadEndMs = endMs;
    }

    /** An instant event located a side at {@code now}. */
    static void eventLocated(boolean left, long now) {
        keep(left ? leftKeep : rightKeep, now);
    }

    private static synchronized void endKeeps() {
        leftKeep.end();
        rightKeep.end();
    }

    /** The poll stopped keeping the states current; its next read is a baseline. */
    static void statesStopped() {
        statesLive = false;
        endKeeps();
    }

    /** Drop all published state, so the next activity re-seeds from scratch. */
    private static synchronized void resetState() {
        seeded.set(false);
        endKeeps();
        leftOn.set(false);
        rightOn.set(false);
        anyOn.set(false);
        rctaLeftOn.set(false);
        rctaRightOn.set(false);
        dowLeftOn.set(false);
        dowRightOn.set(false);
        lastLeftAlertMs.set(0);
        lastRightAlertMs.set(0);
        lastAnyAlertMs.set(0);
        lastRctaLeftAlertMs.set(0);
        lastRctaRightAlertMs.set(0);
        lastDowLeftAlertMs.set(0);
        lastDowRightAlertMs.set(0);
    }
}

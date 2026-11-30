package com.overdrive.app.automation.condition;

import static com.overdrive.app.byd.BydDataCollector.BS_AGGREGATE_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_ANY_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_LEFT_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_RIGHT_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.BS_SIDES_KNOWN_BIT;
import static com.overdrive.app.byd.BydDataCollector.DOW_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.DOW_RIGHT_BIT;
import static com.overdrive.app.byd.BydDataCollector.FORWARD_COLLISION_BIT;
import static com.overdrive.app.byd.BydDataCollector.RCTA_LEFT_BIT;
import static com.overdrive.app.byd.BydDataCollector.RCTA_RIGHT_BIT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.action.SetVariableAction;
import com.overdrive.app.automation.value.Value;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * DiLink 3 used to report a blind-spot vehicle only through the BSD state (BS_ANY_BIT). With fresh
 * CAN levels the same warnings read also names the side, alone or beside BS_ANY_BIT. Saved
 * either-side rules must keep firing, and per-side rules must fire for the side the car names.
 * Beside BS_ANY_BIT a side the read does not name is unknown: either side stays on for it, and its
 * own rule does not run. A side once located stays on while the BSD state keeps warning, so its
 * "off" edge means clear or gone: a read where the BSD state answered quiet ends that at once, one
 * unknown or failed read does not but two in a row do, as do a gap of more than two polls, a clock
 * step back by more than a poll and a stopped poll. Reads are stamped when they start, and a step is
 * judged between starts, so the editor's read overlapping a poll's is none.
 */
public class BlindSpotSidesAutomationTest {
    private static final String[] SIDES = {"left", "right", "any"};
    private static final int[] NOISE = {
            0,
            RCTA_LEFT_BIT | DOW_RIGHT_BIT | FORWARD_COLLISION_BIT,
            RCTA_RIGHT_BIT | DOW_LEFT_BIT,
            BS_SIDES_KNOWN_BIT | BS_LEFT_KNOWN_BIT | BS_RIGHT_KNOWN_BIT | BS_AGGREGATE_KNOWN_BIT,
    };

    // Wall-clock times an hour ahead: the daemon poller expires holds against the real clock and
    // keeps one stamped in the future, so it cannot clear a state these tests just published.
    private static long clock = System.currentTimeMillis() + 3_600_000L;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final List<String> automationIds = new ArrayList<>();

    @BeforeClass
    public static void logToStdout() {
        com.overdrive.app.logging.DaemonLogger.Config cfg =
                new com.overdrive.app.logging.DaemonLogger.Config();
        cfg.enableConsoleLog = false;
        cfg.enableFileLog = false;
        cfg.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(cfg);
    }

    @After
    public void cleanup() {
        if (!automationIds.isEmpty()) clear();
        for (String id : automationIds) Automations.deleteAutomation(id);
    }

    @Test
    public void savedRulesNameTheirSideOrEitherSide() throws Exception {
        EventCondition blindSpot = new Conditions().getCondition("blindSpot");
        assertEquals(BydEvent.BLIND_SPOT_LEFT, blindSpot.eventData(signal("left")));
        assertEquals(BydEvent.BLIND_SPOT_RIGHT, blindSpot.eventData(signal("right")));
        assertEquals(BydEvent.BLIND_SPOT_ANY, blindSpot.eventData(signal("any")));
        // Every saved rule names its side; anything else does not load.
        assertNull(blindSpot.eventData(new JSONObject().put("type", "blindSpot").put("variables", new JSONObject())));
        assertNull(blindSpot.eventData(signal("both")));
    }

    @Test
    public void everyWarningPublishesItsNamedSidesAndEitherSide() throws Exception {
        enableAutomations();
        for (int sides = 0; sides < 8; sides++) {
            for (int noise : NOISE) {
                int packed = (sides & 1) * BS_LEFT_BIT | (sides >> 1 & 1) * BS_RIGHT_BIT
                        | (sides >> 2 & 1) * BS_ANY_BIT | noise;
                clear();
                BlindSpotEvent.applyStates(packed, clock += 1);
                String where = "packed 0x" + Integer.toHexString(packed);
                assertEquals(where, onOff(packed, BS_LEFT_BIT), state(BydEvent.BLIND_SPOT_LEFT));
                assertEquals(where, onOff(packed, BS_RIGHT_BIT), state(BydEvent.BLIND_SPOT_RIGHT));
                assertEquals(where, sides != 0 ? "on" : "off", state(BydEvent.BLIND_SPOT_ANY));
                // The other warning families never borrow a blind-spot bit, nor lend one.
                assertEquals(where, onOff(packed, RCTA_LEFT_BIT), state(BydEvent.REAR_CROSS_TRAFFIC_LEFT));
                assertEquals(where, onOff(packed, RCTA_RIGHT_BIT), state(BydEvent.REAR_CROSS_TRAFFIC_RIGHT));
                assertEquals(where, onOff(packed, DOW_LEFT_BIT), state(BydEvent.DOOR_OPEN_WARNING_LEFT));
                assertEquals(where, onOff(packed, DOW_RIGHT_BIT), state(BydEvent.DOOR_OPEN_WARNING_RIGHT));
            }
        }
    }

    @Test
    public void savedRulesFireForDiLink3WarningsWithAndWithoutCanSides() throws Exception {
        for (String side : SIDES) register(rule(side));
        // packed warnings read -> the sides whose saved rules must run
        Object[][] cases = {
                {BS_ANY_BIT, "any"},                                       // no CAN: the BSD state alone, as before
                {BS_ANY_BIT | BS_LEFT_BIT, "left any"},                    // CAN locates the left; the right is unknown
                {BS_ANY_BIT | BS_RIGHT_BIT, "right any"},
                {BS_LEFT_BIT, "left any"},                                 // CAN warns before the state turns
                {BS_RIGHT_BIT, "right any"},
                {BS_ANY_BIT | BS_LEFT_BIT | BS_RIGHT_BIT, "left right any"},
        };
        for (Object[] c : cases) {
            int packed = (Integer) c[0];
            String expected = (String) c[1];
            clear();
            for (String side : SIDES) Automations.update(probe(side), "reset");
            BlindSpotEvent.applyStates(packed, clock += 1);
            String where = "packed 0x" + Integer.toHexString(packed);
            for (String side : SIDES) {
                if (expected.contains(side)) assertEquals(where + " " + side, "fired", await(side, 5_000));
            }
            Thread.sleep(400);
            for (String side : SIDES) {
                if (!expected.contains(side)) {
                    assertTrue(where + " must not run the " + side + " rule", !"fired".equals(text(probe(side))));
                }
            }
        }
    }

    @Test
    public void aLocatedSideStaysOnWhileTheStateKeepsWarningThenHoldsAsUsual() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_ANY_BIT | BS_LEFT_BIT, t);
        assertEquals("on", state(BydEvent.BLIND_SPOT_LEFT));
        // CAN stops naming the side while the BSD state still reads occupied: unknown, not clear.
        for (long dt = 250; dt <= 10_000; dt += 250) {
            BlindSpotEvent.applyStates(BS_ANY_BIT, t + dt);
            assertEquals("+" + dt, "on", state(BydEvent.BLIND_SPOT_LEFT));
            assertEquals("+" + dt, "off", state(BydEvent.BLIND_SPOT_RIGHT));
        }
        // The state goes quiet: the usual 4 s hold from the last warning, then off.
        BlindSpotEvent.applyStates(0, t + 10_250);
        BlindSpotEvent.applyStates(0, t + 13_999);
        assertEquals("on", state(BydEvent.BLIND_SPOT_LEFT));
        BlindSpotEvent.applyStates(0, t + 14_000);
        assertEquals("off", state(BydEvent.BLIND_SPOT_LEFT));
        assertEquals("off", state(BydEvent.BLIND_SPOT_ANY));
    }

    @Test
    public void aSideLocatedBeforeTheStateTurnsIsKeptByIt() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        // CAN names the right side before the BSD state reads occupied, then stops naming it.
        BlindSpotEvent.applyStates(BS_RIGHT_BIT, t);
        for (long dt = 250; dt <= 6_000; dt += 250) {
            BlindSpotEvent.applyStates(BS_ANY_BIT, t + dt);
            assertEquals("+" + dt, "on", state(BydEvent.BLIND_SPOT_RIGHT));
        }
        BlindSpotEvent.applyStates(0, t + 10_000);
        assertEquals("off", state(BydEvent.BLIND_SPOT_RIGHT));
    }

    @Test
    public void aSideNeverLocatedOrLocatedWithoutTheStateTurnsOffAfterItsHold() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        // The BSD state alone never turns a side on (DiLink 3 without CAN, as before).
        for (long dt = 0; dt <= 6_000; dt += 250) BlindSpotEvent.applyStates(BS_ANY_BIT, t + dt);
        assertEquals("off", state(BydEvent.BLIND_SPOT_LEFT));
        assertEquals("off", state(BydEvent.BLIND_SPOT_RIGHT));
        assertEquals("on", state(BydEvent.BLIND_SPOT_ANY));
        BlindSpotEvent.applyStates(0, t + 10_000);
        assertEquals("off", state(BydEvent.BLIND_SPOT_ANY));
        // A side named without the BSD state's warning keeps today's 4 s hold.
        t = clock += 20_000;
        BlindSpotEvent.applyStates(BS_LEFT_BIT, t);
        BlindSpotEvent.applyStates(0, t + 3_999);
        assertEquals("on", state(BydEvent.BLIND_SPOT_LEFT));
        BlindSpotEvent.applyStates(0, t + 4_000);
        assertEquals("off", state(BydEvent.BLIND_SPOT_LEFT));
    }

    @Test
    public void oneReadWithoutTheWarningKeepsTheSideAndTwoInARowEndIt() throws Exception {
        enableAutomations();
        // each read without the warning is unknown (the state read nothing) or failed outright
        for (boolean[] gaps : new boolean[][]{{false, false}, {true, true}, {false, true}}) {
            clear();
            long t = clock += 1;
            BlindSpotEvent.applyStates(BS_ANY_BIT | BS_LEFT_BIT, t);
            quiet(t + 250, gaps[0]);
            for (long dt = 500; dt <= 6_000; dt += 250) {
                BlindSpotEvent.applyStates(BS_ANY_BIT, t + dt);
                assertEquals("one gap +" + dt, "on", state(BydEvent.BLIND_SPOT_LEFT));
            }
            // Two in a row end it: a later warning, here a vehicle on the right, does not revive the left.
            quiet(t + 6_250, gaps[0]);
            quiet(t + 6_500, gaps[1]);
            for (long dt = 6_750; dt <= 12_000; dt += 250) {
                BlindSpotEvent.applyStates(BS_ANY_BIT | BS_RIGHT_BIT, t + dt);
                assertEquals("two gaps +" + dt, dt < 10_000 ? "on" : "off", state(BydEvent.BLIND_SPOT_LEFT));
                assertEquals("two gaps +" + dt, "on", state(BydEvent.BLIND_SPOT_RIGHT));
            }
        }
    }

    @Test
    public void moreThanTwoPollsWithoutAReadOrAStoppedPollEndTheKeep() throws Exception {
        enableAutomations();
        // Slow reads every 500 ms still keep it.
        clear();
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_ANY_BIT | BS_LEFT_BIT, t);
        for (long dt = 500; dt <= 6_000; dt += 500) BlindSpotEvent.applyStates(BS_ANY_BIT, t + dt);
        assertEquals("on", state(BydEvent.BLIND_SPOT_LEFT));
        for (int pause = 0; pause < 2; pause++) {
            clear();
            t = clock += 1;
            BlindSpotEvent.applyStates(BS_ANY_BIT | BS_LEFT_BIT, t);
            // No read for 800 ms, or the poll stopped keeping the states current: no proof the state kept warning.
            long resume = pause == 0 ? t + 800 : t + 250;
            if (pause == 1) BlindSpotEvent.statesStopped();
            for (long at = resume; at <= t + 8_000; at += 250) {
                BlindSpotEvent.applyStates(BS_ANY_BIT, at);
                assertEquals("pause " + pause + " +" + (at - t), at - t < 4_000 ? "on" : "off",
                        state(BydEvent.BLIND_SPOT_LEFT));
            }
        }
    }

    @Test
    public void aKnownQuietStateEndsTheKeepAtOnce() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT | BS_LEFT_BIT, t);
        // The BSD state answers idle once: the warning has ended, so a new one on the right does not keep the left.
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT, t + 250);
        for (long dt = 500; dt <= 8_000; dt += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT | BS_RIGHT_BIT, t + dt);
            assertEquals("+" + dt, dt < 4_000 ? "on" : "off", state(BydEvent.BLIND_SPOT_LEFT));
        }
    }

    @Test
    public void aReadStallingInTheHalOpensNoGap() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT | BS_LEFT_BIT, t, t + 20);
        // It starts on time and returns a second later; the next poll starts 250 ms after that.
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, t + 270, t + 1_270);
        for (long at = t + 1_520; at <= t + 8_000; at += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, at, at + 20);
            assertEquals("+" + (at - t), "on", state(BydEvent.BLIND_SPOT_LEFT));
        }
    }

    @Test
    public void aClockStepBackOfMoreThanAPollIsAGap() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT | BS_LEFT_BIT, t);
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, t + 250);
        // 100 ms back is within a poll: still kept.
        for (long at = t + 150; at <= t + 2_000; at += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, at);
            assertEquals("+" + (at - t), "on", state(BydEvent.BLIND_SPOT_LEFT));
        }
        // A second back ends the keep; the left then holds 4 s from its last kept read (t + 1900).
        for (long at = t + 900; at <= t + 8_000; at += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, at);
            assertEquals("+" + (at - t), at < t + 5_900 ? "on" : "off", state(BydEvent.BLIND_SPOT_LEFT));
        }
    }

    @Test
    public void overlappingSlowReadsAreNoClockStep() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT | BS_LEFT_BIT, t);
        // The editor's read (HTTP thread) starts while a slow poll read is in flight, and both return late.
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, t + 250, t + 1_500);
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, t + 700, t + 1_600);
        // They can also return out of order: here the read started 150 ms later returns first.
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, t + 1_850, t + 1_900);
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, t + 1_700, t + 2_400);
        for (long at = t + 2_650; at <= t + 8_000; at += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, at, at + 20);
            assertEquals("+" + (at - t), "on", state(BydEvent.BLIND_SPOT_LEFT));
        }
    }

    @Test
    public void aReadThatStartedBeforeAnEventCannotEndItsKeep() throws Exception {
        enableAutomations();
        clear();
        long t = clock += 1;
        // A read starts and stalls; an event locates the left meanwhile; the read then returns a quiet state.
        BlindSpotEvent.eventLocated(true, t + 100);
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT, t, t + 1_000);
        for (long at = t + 1_250; at <= t + 6_000; at += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, at);
            assertEquals("+" + (at - t), "on", state(BydEvent.BLIND_SPOT_LEFT));
        }
        // A quiet read that started after the event ends it at once.
        clear();
        t = clock += 1;
        BlindSpotEvent.eventLocated(true, t + 100);
        BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT, t + 200);
        for (long at = t + 450; at <= t + 6_000; at += 250) {
            BlindSpotEvent.applyStates(BS_AGGREGATE_KNOWN_BIT | BS_ANY_BIT, at);
            assertEquals("+" + (at - t), "off", state(BydEvent.BLIND_SPOT_LEFT));
        }
    }

    @Test
    public void aSavedLeftOffRuleWaitsUntilTheStateStopsWarning() throws Exception {
        register(rule("left", "off"));
        clear();
        Automations.update(probe("left_off"), "reset");
        long t = clock += 1;
        BlindSpotEvent.applyStates(BS_ANY_BIT | BS_LEFT_BIT, t);
        for (long dt = 250; dt <= 8_000; dt += 250) BlindSpotEvent.applyStates(BS_ANY_BIT, t + dt);
        BlindSpotEvent.applyStates(0, t + 8_250);
        Thread.sleep(400);
        assertTrue("left off must wait for the state", !"fired".equals(text(probe("left_off"))));
        BlindSpotEvent.applyStates(0, t + 12_000);
        assertEquals("fired", await("left_off", 5_000));
    }

    /** One read without the warning: the state read nothing, or the read failed. */
    private static void quiet(long at, boolean failed) {
        if (failed) BlindSpotEvent.failedRead(at); else BlindSpotEvent.applyStates(0, at);
    }

    /** Any enabled rule lets the states publish; callState has no poller in a JVM run. */
    private void enableAutomations() throws Exception {
        register(new JSONObject()
                .put("triggers", new JSONArray().put(new JSONObject().put("type", "callState").put("variables", new JSONObject())))
                .put("conditions", new JSONArray())
                .put("delay", 0)
                .put("actions", new JSONArray().put(setVariable("bsPublish_" + run)))
                .put("disabled", false));
    }

    /** A read with no warning, after every hold has run out; a minute past any read a test made. */
    private static void clear() {
        BlindSpotEvent.applyStates(0, clock += 60_000);
    }

    private void register(JSONObject json) {
        String id = UUID.randomUUID().toString();
        assertTrue("the automation must parse and register", Automations.updateAutomation(id, json));
        automationIds.add(id);
    }

    /** "When the blind spot on [side] turns on, set the probe", as the editor saves it. */
    private JSONObject rule(String side) throws Exception {
        return rule(side, "on");
    }

    /** The probe is [side] for an "on" rule, else [side]_[value]. */
    private JSONObject rule(String side, String value) throws Exception {
        return new JSONObject()
                .put("triggers", new JSONArray().put(signal(side)))
                .put("conditions", new JSONArray().put(signal(side).put("comparator", "eq").put("value", value)))
                .put("delay", 0)
                .put("actions", new JSONArray().put(setVariable(probeName("on".equals(value) ? side : side + "_" + value))))
                .put("name", "blind spot " + side + " " + value)
                .put("disabled", false);
    }

    private static JSONObject signal(String side) throws Exception {
        return new JSONObject().put("type", "blindSpot").put("variables", new JSONObject().put("side", side));
    }

    private static JSONObject setVariable(String name) throws Exception {
        return new JSONObject().put("type", "setVariable")
                .put("variables", new JSONObject().put("name", name).put("value", "fired"));
    }

    private String probeName(String side) {
        return "bsProbe_" + side + "_" + run;
    }

    private EventData probe(String side) {
        return SetVariableAction.variableEvent(probeName(side));
    }

    private String await(String side, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if ("fired".equals(text(probe(side)))) return "fired";
            Thread.sleep(20);
        }
        return text(probe(side));
    }

    private static String onOff(int packed, int bit) {
        return (packed & bit) != 0 ? "on" : "off";
    }

    private static String state(EventData key) {
        return text(key);
    }

    private static String text(EventData key) {
        Value v = Automations.getStateValue(key);
        return v == null ? null : v.toString();
    }
}

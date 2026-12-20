package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

/**
 * The order of every control flow: an agent request, then the owner's lock gate, then the car. The fakes log
 * gate questions and car ACTIONS (not reads), so a log shows exactly what ran and in what order.
 */
public class ControlToolsFlowTest {

    private final List<String> log = new ArrayList<>();
    private final FakeGates gates = new FakeGates(log);
    private final FakeCar car = new FakeCar(log);
    private final McpToolResult lockedOut = McpToolResult.error(McpErrors.STEPUP_REQUIRED, "locked out");

    // ── set_climate ──

    @Test
    public void carOnClimateStartAsksThePowerOnGateBeforeAnyCommand() throws Exception {
        car.awake = true;
        car.ac = 0;
        McpToolResult r = ControlFlows.climate(true, 24, null, gates, car);
        assertFalse(r.isError());
        assertEquals(Arrays.asList("gate powerOn " + ControlLogic.WHAT_CLIMATE_START,
                "runSteps [climate/mode=auto, climate/temperature=24]"), log);
    }

    @Test
    public void aClosedPowerOnGateStopsTheClimateStartBeforeTheCar() throws Exception {
        car.awake = true;
        gates.powerOn = lockedOut;
        McpToolResult r = ControlFlows.climate(true, 24, 2, gates, car);
        assertSame(lockedOut, r);
        assertEquals("climate on, 24 °C, fan 2", r.auditSummary());
        assertEquals(Collections.singletonList("gate powerOn " + ControlLogic.WHAT_CLIMATE_START), log);
    }

    @Test
    public void carOffClimateStartAsksTheGateAsARemoteStartThenRunsTheShortcutRoute() throws Exception {
        car.awake = false;
        McpToolResult r = ControlFlows.climate(true, null, null, gates, car);
        assertFalse(r.isError());
        assertEquals(Arrays.asList("gate powerOn starting the climate remotely",
                "remoteStart temp=22 minutes=20 fan=null"), log);

        log.clear();
        gates.powerOn = lockedOut;
        assertSame(lockedOut, ControlFlows.climate(true, 20, null, gates, car));
        assertEquals(Collections.singletonList("gate powerOn starting the climate remotely"), log);
    }

    @Test
    public void switchingClimateOffAndChangingTheFanNeverAskTheGate() throws Exception {
        car.awake = true;
        car.ac = 1;
        gates.powerOn = lockedOut;
        assertFalse(ControlFlows.climate(false, null, null, gates, car).isError());
        assertFalse(ControlFlows.climate(true, null, 4, gates, car).isError());
        assertEquals(Arrays.asList("runSteps [climate/mode=off]", "runSteps [climate/fan_mode=4]"), log);
    }

    @Test
    public void aRemoteStartHeldAfterSwitchOffIsBusyAndSendsNothing() throws Exception {
        car.awake = false;
        car.holdOffMs = 41_500L;
        McpToolResult r = ControlFlows.climate(true, 21, null, gates, car);
        assertEquals(McpErrors.BUSY, r.errorCode());
        assertEquals(42, r.structured().getJSONObject("error").getJSONObject("details").getInt("retryAfterSec"));
        assertEquals(Collections.singletonList("gate powerOn starting the climate remotely"), log);
    }

    @Test
    public void theRoutersOwnLockCheckStillAnswersStepUp() throws Exception {
        car.awake = true;
        car.ac = 0;
        car.stepOutcome = Outcome.NOT_SUPPORTED;
        gates.powerOnAfterFirst = lockedOut;
        McpToolResult r = ControlFlows.climate(true, null, null, gates, car);
        assertEquals(McpErrors.STEPUP_REQUIRED, r.errorCode());
    }

    @Test
    public void climateArgumentsTheCarCantDoAreInvalidBeforeTheGate() throws Exception {
        car.awake = false;
        assertEquals(McpErrors.INVALID_ARGUMENT, ControlFlows.climate(true, 32, null, gates, car).errorCode());
        assertEquals(McpErrors.INVALID_ARGUMENT, ControlFlows.climate(false, 22, null, gates, car).errorCode());
        assertTrue(log.isEmpty());
    }

    // ── other controls ──

    @Test
    public void chargeLimitSeatsAndWheelNeverAskTheLock() throws Exception {
        gates.powerOn = lockedOut;
        gates.bundle = lockedOut;
        assertFalse(ControlFlows.chargeLimit(80, car).isError());
        assertFalse(ControlFlows.seat(true, "driver", 2, car).isError());
        assertFalse(ControlFlows.seat(false, "passenger", 3, car).isError());
        assertFalse(ControlFlows.steering(true, car).isError());
        assertEquals(Arrays.asList("setChargeLimit 80", "setSeat heat 1 seat_heat_driver=high 2",
                "setSeat vent 2 seat_vent_passenger=high 2", "setSteering steering_heat=on"), log);
    }

    @Test
    public void unverifiedChargeLimitAndMissingEquipmentAreNotSupportedWithoutACommand() throws Exception {
        car.chargeVerified = false;
        assertEquals(McpErrors.NOT_SUPPORTED, ControlFlows.chargeLimit(80, car).errorCode());
        car.supported = false;
        assertEquals(McpErrors.NOT_SUPPORTED, ControlFlows.seat(true, "driver", 1, car).errorCode());
        assertEquals(McpErrors.NOT_SUPPORTED, ControlFlows.steering(false, car).errorCode());
        car.chargeVerified = true;
        car.chargeMin = 70;
        car.chargeMax = 100;
        assertEquals(McpErrors.INVALID_ARGUMENT, ControlFlows.chargeLimit(60, car).errorCode());
        assertTrue(log.isEmpty());
    }

    @Test
    public void setSentryArmIsUngatedAndDisarmAsksTheBundleGateFirst() throws Exception {
        car.sentryState = json("enabled", true, "armed", true, "state", "armed");
        assertFalse(ControlFlows.sentry(true, gates, car).isError());
        assertEquals(Collections.singletonList("setSentry true"), log);

        log.clear();
        car.sentryState = json("enabled", false, "armed", false, "state", "off");
        assertFalse(ControlFlows.sentry(false, gates, car).isError());
        assertEquals(Arrays.asList("gate bundle turning Sentry off", "setSentry false"), log);

        log.clear();
        gates.bundle = lockedOut;
        assertSame(lockedOut, ControlFlows.sentry(false, gates, car));
        assertEquals(Collections.singletonList("gate bundle turning Sentry off"), log);
    }

    @Test
    public void sentryOnButNotArmedSaysWhyInsteadOfArmed() throws Exception {
        car.sentryState = json("enabled", true, "armed", false, "state", "car_on",
                "notArmedReason", "The car is switched on. Sentry watches only while it is switched off.");
        McpToolResult r = ControlFlows.sentry(true, gates, car);
        assertFalse(r.isError());
        assertFalse(r.structured().getBoolean("armedNow"));
        assertTrue(r.structured().getString("message").startsWith("Sentry is on but not armed: The car is"));
    }

    @Test
    public void aFanLevelDuringOurRemoteStartSendsNothingAndAsksNoGate() throws Exception {
        car.awake = false;
        car.remoteActive = true;
        gates.powerOn = lockedOut;
        McpToolResult r = ControlFlows.climate(true, null, 3, gates, car);
        assertFalse(r.isError());
        assertEquals("remote_start", r.structured().getString("mode"));
        assertTrue(r.structured().getBoolean("alreadyOn"));
        assertTrue(r.structured().has("note"));
        assertTrue(log.isEmpty());
    }

    @Test
    public void runAutomationAsksTheBundleGateBeforeAnything() throws Exception {
        car.automations.add(new ControlLogic.AutomationEntry("a1", "Morning warm-up", "manual"));
        McpToolResult r = ControlFlows.automation(null, "morning WARM-UP", "tok1", gates, car);
        assertFalse(r.isError());
        assertEquals("a1", r.structured().getJSONObject("automation").getString("id"));
        assertEquals(Arrays.asList("gate bundle running an automation", "runAutomation a1"), log);
        assertEquals("the run is re-checked against this agent's own token", "tok1", car.lastToken);
        assertTrue(r.structured().getBoolean("started"));
        assertFalse(r.structured().getBoolean("queued"));
        assertEquals("run automation “Morning warm-up”", r.auditSummary());

        log.clear();
        gates.bundle = lockedOut;
        assertSame(lockedOut, ControlFlows.automation("a1", null, "tok1", gates, car));
        assertEquals(Collections.singletonList("gate bundle running an automation"), log);
    }

    @Test
    public void runAutomationRefusesAmbiguousDisabledForbiddenAndUnusableOnesWithoutRunning() throws Exception {
        car.automations.add(new ControlLogic.AutomationEntry("a1", "Warm up", "automatic"));
        car.automations.add(new ControlLogic.AutomationEntry("a2", "warm up", "automatic"));
        car.automations.add(new ControlLogic.AutomationEntry("off1", "Night", "disabled"));
        car.automations.add(new ControlLogic.AutomationEntry("bad1", "Open up", "automatic"));
        car.automations.add(new ControlLogic.AutomationEntry("we ird", "Odd id", "automatic"));

        McpToolResult ambiguous = ControlFlows.automation(null, "Warm up", "tok1", gates, car);
        assertEquals(McpErrors.INVALID_ARGUMENT, ambiguous.errorCode());
        assertEquals(2, ambiguous.structured().getJSONObject("error").getJSONObject("details")
                .getJSONArray("candidates").length());

        McpToolResult disabled = ControlFlows.automation("off1", null, "tok1", gates, car);
        assertEquals(McpErrors.NOT_SUPPORTED, disabled.errorCode());
        assertTrue(disabled.structured().getJSONObject("error").getString("message").contains("disabled"));

        car.refuse.put("bad1", "unlock");
        McpToolResult forbidden = ControlFlows.automation(null, "open up", "tok1", gates, car);
        assertEquals(McpErrors.NOT_SUPPORTED, forbidden.errorCode());
        assertEquals("unlock", forbidden.structured().getJSONObject("error").getJSONObject("details")
                .getString("action"));

        assertEquals(McpErrors.NOT_SUPPORTED,
                ControlFlows.automation(null, "Odd id", "tok1", gates, car).errorCode());
        assertEquals(McpErrors.NOT_FOUND,
                ControlFlows.automation(null, "Garage", "tok1", gates, car).errorCode());

        car.paused = true;
        assertEquals(McpErrors.CONTROL_DISABLED,
                ControlFlows.automation("a1", null, "tok1", gates, car).errorCode());
        for (String line : log) assertFalse(line, line.startsWith("runAutomation"));
    }

    @Test
    public void anAgentRunIsBusyBehindAnotherRunQueuedWhenNotStartedAndSkippedWhenTheCheckFails() throws Exception {
        car.automations.add(new ControlLogic.AutomationEntry("a1", "Warm up", "automatic"));

        car.start = new ControlLogic.AutomationStart("busy", null);
        McpToolResult busy = ControlFlows.automation("a1", null, "tok1", gates, car);
        assertEquals(McpErrors.BUSY, busy.errorCode());
        assertEquals(30, busy.structured().getJSONObject("error").getJSONObject("details").getInt("retryAfterSec"));

        car.start = new ControlLogic.AutomationStart("queued", null);
        McpToolResult queued = ControlFlows.automation("a1", null, "tok1", gates, car);
        assertFalse(queued.isError());
        assertTrue(queued.structured().getBoolean("queued"));
        assertFalse(queued.structured().getBoolean("started"));
        assertTrue(queued.structured().getString("message").contains("hasn't started yet"));
        assertEquals("run automation “Warm up” (queued)", queued.auditSummary());

        String[][] skips = {
            {ControlLogic.RUN_REFUSED_AGENT_ACCESS, McpErrors.CONTROL_DISABLED},
            {ControlLogic.RUN_REFUSED_TOKEN, McpErrors.SCOPE_DENIED},
            {ControlLogic.RUN_REFUSED_CONTROL, McpErrors.CONTROL_DISABLED},
            {ControlLogic.RUN_REFUSED_LOCK, McpErrors.STEPUP_REQUIRED},
            {ControlLogic.RUN_REFUSED_SERVICE, McpErrors.CONTROL_DISABLED},
            {ControlLogic.RUN_REFUSED_AUTOMATION, McpErrors.NOT_SUPPORTED},
            {"error", McpErrors.FAILED},
        };
        for (String[] skip : skips) {
            car.start = new ControlLogic.AutomationStart("skipped", skip[0]);
            McpToolResult r = ControlFlows.automation("a1", null, "tok1", gates, car);
            assertEquals(skip[0], skip[1], r.errorCode());
            assertTrue(skip[0], r.auditSummary().endsWith("(skipped)"));
        }
        car.start = new ControlLogic.AutomationStart("cancelled", "owner_run");
        McpToolResult cancelled = ControlFlows.automation("a1", null, "tok1", gates, car);
        assertEquals(McpErrors.FAILED, cancelled.errorCode());
        assertTrue(cancelled.structured().getJSONObject("error").getString("message")
                .contains("takes priority"));
        assertEquals("run automation “Warm up” (stopped for the owner's run)", cancelled.auditSummary());

        car.start = new ControlLogic.AutomationStart("started", null);
        assertTrue(ControlFlows.automation("a1", null, "tok1", gates, car).structured().getString("message")
                .contains(ControlLogic.OWNER_PRIORITY));

        car.start = null;
        assertEquals(McpErrors.INTERNAL, ControlFlows.automation("a1", null, "tok1", gates, car).errorCode());
    }

    @Test
    public void lockIsNeverGated() throws Exception {
        gates.powerOn = lockedOut;
        gates.bundle = lockedOut;
        McpToolResult r = ControlFlows.lock(car);
        assertFalse(r.isError());
        assertTrue(r.structured().getBoolean("locked"));
        assertEquals(Collections.singletonList("lock"), log);
    }

    @Test
    public void aStillRunningLockThatAlreadyReadsLockedIsLocked() throws Exception {
        car.ranOverride = ControlFlows.Ran.pending();
        McpToolResult locked = ControlFlows.lock(car);
        assertTrue(locked.structured().getBoolean("locked"));

        car.lockState = ControlLogic.DOOR_UNLOCKED;
        McpToolResult pending = ControlFlows.lock(car);
        assertFalse(pending.isError());
        assertTrue(pending.structured().getBoolean("pending"));
    }

    @Test
    public void aBusyWorkerIsBusyWithItsRetryHint() throws Exception {
        car.ranOverride = ControlFlows.Ran.busy(25);
        McpToolResult r = ControlFlows.steering(true, car);
        assertEquals(McpErrors.BUSY, r.errorCode());
        assertEquals(25, r.structured().getJSONObject("error").getJSONObject("details").getInt("retryAfterSec"));
        car.ranOverride = ControlFlows.Ran.failed(new IllegalStateException("boom"));
        McpToolResult failed = ControlFlows.steering(true, car);
        assertEquals(McpErrors.INTERNAL, failed.errorCode());
        assertFalse("no exception text to the agent",
                failed.structured().getJSONObject("error").getString("message").contains("boom"));
    }

    @Test
    public void nothingRunsOffAnAgentRequest() throws Exception {
        car.onRequest = false;
        assertEquals(McpErrors.INTERNAL, ControlFlows.climate(true, 22, null, gates, car).errorCode());
        assertEquals(McpErrors.INTERNAL, ControlFlows.chargeLimit(80, car).errorCode());
        assertEquals(McpErrors.INTERNAL, ControlFlows.seat(true, "driver", 1, car).errorCode());
        assertEquals(McpErrors.INTERNAL, ControlFlows.steering(true, car).errorCode());
        assertEquals(McpErrors.INTERNAL, ControlFlows.sentry(false, gates, car).errorCode());
        assertEquals(McpErrors.INTERNAL, ControlFlows.automation("a1", null, "tok1", gates, car).errorCode());
        assertEquals(McpErrors.INTERNAL, ControlFlows.lock(car).errorCode());
        assertTrue(log.isEmpty());
    }

    @Test
    public void carControlsWaitForVehicleData() throws Exception {
        car.ready = false;
        assertEquals(McpErrors.CAR_UNAVAILABLE, ControlFlows.climate(true, 22, null, gates, car).errorCode());
        assertEquals(McpErrors.CAR_UNAVAILABLE, ControlFlows.chargeLimit(80, car).errorCode());
        assertEquals(McpErrors.CAR_UNAVAILABLE, ControlFlows.seat(true, "driver", 1, car).errorCode());
        assertEquals(McpErrors.CAR_UNAVAILABLE, ControlFlows.steering(true, car).errorCode());
        assertTrue(log.isEmpty());
    }

    // ── fakes ──

    /** A JSON object from key/value pairs, without org.json's checked exception (for the fakes). */
    static JSONObject json(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
        return o;
    }

    static final class FakeGates implements ControlFlows.Gates {
        final List<String> log;
        McpToolResult powerOn;
        McpToolResult powerOnAfterFirst;
        McpToolResult bundle;
        private int powerOnAsked;

        FakeGates(List<String> log) {
            this.log = log;
        }

        @Override
        public McpToolResult powerOn(String what) {
            log.add("gate powerOn " + what);
            return powerOnAsked++ == 0 ? powerOn : powerOnAfterFirst != null ? powerOnAfterFirst : powerOn;
        }

        @Override
        public McpToolResult bundle(String what) {
            log.add("gate bundle " + what);
            return bundle;
        }
    }

    /** Reads answer from fields; actions append to the log and succeed unless told otherwise. */
    static final class FakeCar implements ControlFlows.ClimatePort, ControlFlows.ChargePort, ControlFlows.SeatPort,
            ControlFlows.SteeringPort, ControlFlows.SentryPort, ControlFlows.AutomationPort, ControlFlows.LockPort {
        final List<String> log;
        boolean onRequest = true;
        boolean ready = true;
        boolean awake = true;
        boolean remoteActive;
        boolean chargeVerified = true;
        boolean supported = true;
        boolean paused;
        JSONObject sentryState;
        int ac = 0;
        int chargeMin = ControlLogic.UNKNOWN;
        int chargeMax = ControlLogic.UNKNOWN;
        int lockState = ControlLogic.DOOR_LOCKED;
        long holdOffMs;
        Outcome stepOutcome = Outcome.SUCCESS;
        ControlFlows.Ran<?> ranOverride;
        final List<ControlLogic.AutomationEntry> automations = new ArrayList<>();
        final HashMap<String, String> refuse = new HashMap<>();
        ControlLogic.AutomationStart start = new ControlLogic.AutomationStart("started", null);
        String lastToken;

        FakeCar(List<String> log) {
            this.log = log;
        }

        @SuppressWarnings("unchecked")
        private <T> ControlFlows.Ran<T> ran(T value) {
            return ranOverride != null ? (ControlFlows.Ran<T>) ranOverride : ControlFlows.Ran.done(value);
        }

        private ControlLogic.StepOutcome outcome(ControlLogic.Step step) {
            return new ControlLogic.StepOutcome(step, null, stepOutcome, "local", null);
        }

        @Override public boolean onAgentRequest() { return onRequest; }
        @Override public boolean dataReady() { return ready; }
        @Override public boolean awake() { return awake; }
        @Override public int acPower() { return ac; }
        @Override public boolean remoteClimateActive() { return remoteActive; }
        @Override public long remoteStartHoldOffMs(int tempC) { return holdOffMs; }

        @Override
        public ControlFlows.Ran<ControlFlows.ClimateRun> runSteps(ControlLogic.ClimatePlan plan) {
            log.add("runSteps " + plan.steps);
            List<ControlLogic.StepOutcome> done = new ArrayList<>();
            int temp = ControlLogic.UNKNOWN;
            int fan = ControlLogic.UNKNOWN;
            for (ControlLogic.Step s : plan.steps) {
                done.add(outcome(s));
                if ("temperature".equals(s.sub)) temp = Integer.parseInt(s.payload);
                if ("fan_mode".equals(s.sub)) fan = Integer.parseInt(s.payload);
                if (stepOutcome != Outcome.SUCCESS) break;
            }
            return ran(new ControlFlows.ClimateRun(done,
                    new ControlLogic.ClimateReadback(plan.on ? 1 : 0, temp, temp, fan)));
        }

        @Override
        public ControlFlows.Ran<ControlFlows.RemoteRun> remoteStart(ControlLogic.ClimatePlan plan) {
            JSONObject body = ControlLogic.remoteStartBody(plan);
            log.add("remoteStart temp=" + body.optInt("temp") + " minutes=" + body.optInt("durationMinutes")
                    + " fan=" + (body.has("fanLevel") ? String.valueOf(body.optInt("fanLevel")) : "null"));
            return ran(new ControlFlows.RemoteRun(new ControlLogic.RouteReply(200,
                    json("success", true, "path", "local")), 1));
        }

        @Override public boolean chargeLimitVerified() { return chargeVerified; }
        @Override public int chargeLimitMin() { return chargeMin; }
        @Override public int chargeLimitMax() { return chargeMax; }

        @Override
        public ControlFlows.Ran<ControlFlows.ChargeRun> setChargeLimit(int percent) {
            log.add("setChargeLimit " + percent);
            ControlLogic.Step step = new ControlLogic.Step(ControlLogic.KEY_CHARGE_LIMIT, null,
                    String.valueOf(percent), false);
            return ran(new ControlFlows.ChargeRun(outcome(step), null, percent, 1));
        }

        @Override public boolean seatSupported(boolean heat, int position) { return supported; }

        @Override
        public ControlFlows.Ran<ControlFlows.SeatRun> setSeat(boolean heat, int position, ControlLogic.Step step,
                                                             int expectLevel) {
            log.add("setSeat " + (heat ? "heat " : "vent ") + position + " " + step + " " + expectLevel);
            return ran(new ControlFlows.SeatRun(outcome(step), expectLevel));
        }

        @Override public boolean steeringSupported() { return supported; }

        @Override
        public ControlFlows.Ran<ControlFlows.SteeringRun> setSteering(ControlLogic.Step step, boolean on) {
            log.add("setSteering " + step);
            return ran(new ControlFlows.SteeringRun(outcome(step), on ? 2 : 1));
        }

        @Override
        public ControlLogic.RouteReply setSentry(boolean armed) {
            log.add("setSentry " + armed);
            return new ControlLogic.RouteReply(200, json("success", true, "deferred", false));
        }

        @Override
        public JSONObject sentryState(boolean armed) {
            return sentryState;
        }
        @Override public boolean automationsPaused() { return paused; }
        @Override public List<ControlLogic.AutomationEntry> automations() { return automations; }

        @Override
        public ControlAutomationPolicy.Verdict policy(String id) {
            String bad = refuse.get(id);
            List<AutomationAction> actions = new ArrayList<>();
            actions.add(new AutomationAction(bad != null ? bad : "setAc", new HashMap<String, Object>()));
            return ControlAutomationPolicy.check(actions, null);
        }

        @Override
        public ControlLogic.AutomationStart runAutomation(String id, String tokenId) {
            log.add("runAutomation " + id);
            lastToken = tokenId;
            return start;
        }

        @Override
        public ControlFlows.Ran<ControlFlows.LockRun> lock() {
            log.add("lock");
            return ran(new ControlFlows.LockRun(new ControlLogic.RouteReply(200,
                    json("success", true, "outcome", "success", "path", "local")), lockState));
        }

        @Override public int lockState() { return lockState; }
    }
}

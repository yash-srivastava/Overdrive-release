package com.overdrive.app.mcp.tools;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpErrors;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.mqtt.MqttCommandRouter;

import org.json.JSONObject;

import java.util.List;

/**
 * What each control tool does, in order, against small ports: the live car ({@link ControlCar}) in
 * production, fakes in tests. Order is the safety property: an agent request first, then the
 * owner's lock gate, and only then anything that acts on the car. Pure Java.
 */
final class ControlFlows {

    private ControlFlows() {}

    static final String BUSY_MESSAGE = "Another control command is still running on the car.";

    /** The owner's Face ID / fingerprint lock, asked on the request thread (McpCallContext). Null = allowed. */
    interface Gates {
        McpToolResult powerOn(String what);

        McpToolResult bundle(String what);
    }

    /** A command run on the control worker: its value, or busy / pending (the deadline passed) / an error. */
    static final class Ran<T> {
        final T value;
        final boolean busy;
        final boolean pending;
        final long retryAfterSec;
        final Throwable error;

        private Ran(T value, boolean busy, boolean pending, long retryAfterSec, Throwable error) {
            this.value = value;
            this.busy = busy;
            this.pending = pending;
            this.retryAfterSec = retryAfterSec;
            this.error = error;
        }

        static <T> Ran<T> done(T value) {
            return new Ran<>(value, false, false, 0L, null);
        }

        static <T> Ran<T> busy(long retryAfterSec) {
            return new Ran<>(null, true, false, retryAfterSec, null);
        }

        static <T> Ran<T> pending() {
            return new Ran<>(null, false, true, 0L, null);
        }

        static <T> Ran<T> failed(Throwable error) {
            return new Ran<>(null, false, false, 0L, error);
        }
    }

    /** Null when the run produced a value; else the busy, pending or error answer. */
    private static McpToolResult notDone(Ran<?> ran, String whatSent, String audit) {
        if (ran.busy) return ControlLogic.busy(ran.retryAfterSec, BUSY_MESSAGE).audit(audit);
        if (ran.pending) return ControlLogic.pending(whatSent, audit);
        if (ran.error != null || ran.value == null) return ControlLogic.workerError().audit(audit);
        return null;
    }

    interface Request {
        /** On the {@code /mcp} request thread, with the remote caller's facts set. */
        boolean onAgentRequest();
    }

    interface CarState extends Request {
        /** The collector has vehicle data. */
        boolean dataReady();

        /** On, or occupied with ACC on (the router's "occupied or awake"). */
        boolean awake();
    }

    // ── set_climate ──────────────────────────────────────────────────────

    static final class ClimateRun {
        final List<ControlLogic.StepOutcome> done;
        final ControlLogic.ClimateReadback readback;

        ClimateRun(List<ControlLogic.StepOutcome> done, ControlLogic.ClimateReadback readback) {
            this.done = done;
            this.readback = readback;
        }
    }

    static final class RemoteRun {
        final ControlLogic.RouteReply reply;
        final int acPower;

        RemoteRun(ControlLogic.RouteReply reply, int acPower) {
            this.reply = reply;
            this.acPower = acPower;
        }
    }

    interface ClimatePort extends CarState {
        /** 1 on, 0 off, UNKNOWN. */
        int acPower();

        boolean remoteClimateActive();

        /** How long the router holds a remote start because the car was switched off moments ago; 0 = none. */
        long remoteStartHoldOffMs(int tempC);

        /** Worker: the plan's catalog steps in order (stopping at the first that fails), then a readback. */
        Ran<ClimateRun> runSteps(ControlLogic.ClimatePlan plan);

        /** Worker: the climate-preset route with {@link ControlLogic#remoteStartBody}, then a readback. */
        Ran<RemoteRun> remoteStart(ControlLogic.ClimatePlan plan);
    }

    static McpToolResult climate(boolean on, Integer tempC, Integer fan, Gates gates, ClimatePort car) {
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        if (!car.dataReady()) return ControlLogic.dataNotReady();
        boolean awake = car.awake();
        ControlLogic.ClimatePlan plan = ControlLogic.planClimate(on, tempC, fan, awake, car.acPower(),
                car.remoteClimateActive());
        if (plan.invalid != null) return McpToolResult.error(McpErrors.INVALID_ARGUMENT, plan.invalid);
        if (plan.kind == ControlLogic.ClimatePlan.ALREADY || plan.kind == ControlLogic.ClimatePlan.REMOTE_RUNNING) {
            return ControlLogic.climateAlready(plan);
        }
        String audit = ControlLogic.climateAudit(plan);
        if (plan.powerOnGate != null) {
            McpToolResult refused = gates.powerOn(plan.powerOnGate);
            if (refused != null) return refused.audit(audit);
        }
        if (plan.kind == ControlLogic.ClimatePlan.REMOTE_START) {
            long holdMs = car.remoteStartHoldOffMs(plan.tempC);
            if (holdMs > 0L) {
                return ControlLogic.busy((holdMs + 999L) / 1000L, "The car was switched off moments ago;"
                        + " a remote climate start now would be ignored.").audit(audit);
            }
            Ran<RemoteRun> ran = car.remoteStart(plan);
            McpToolResult problem = notDone(ran, "Remote climate start", audit);
            if (problem != null) return problem;
            return ControlLogic.remoteStartResult(plan, ran.value.reply, ran.value.acPower);
        }
        Ran<ClimateRun> ran = car.runSteps(plan);
        McpToolResult problem = notDone(ran, plan.on ? "Climate on" : "Climate off", audit);
        if (problem != null) return problem;
        McpToolResult result = ControlLogic.climateStepsResult(plan, ran.value.done, ran.value.readback, awake);
        // The router's own lock check answers NOT_SUPPORTED; if the lock covers it now, say so.
        if (result.isError() && McpErrors.NOT_SUPPORTED.equals(result.errorCode()) && plan.powerOnGate != null) {
            McpToolResult refused = gates.powerOn(plan.powerOnGate);
            if (refused != null) return refused.audit(audit);
        }
        return result;
    }

    // ── set_charge_limit ─────────────────────────────────────────────────

    static final class ChargeRun {
        final ControlLogic.StepOutcome set;
        /** Null when the limit was already on (or the set failed). */
        final ControlLogic.StepOutcome switchOn;
        final int readPercent;
        final int readEnabled;

        ChargeRun(ControlLogic.StepOutcome set, ControlLogic.StepOutcome switchOn, int readPercent,
                  int readEnabled) {
            this.set = set;
            this.switchOn = switchOn;
            this.readPercent = readPercent;
            this.readEnabled = readEnabled;
        }
    }

    interface ChargePort extends CarState {
        /** The verified charge-stop backend Home Assistant needs before it offers the control. */
        boolean chargeLimitVerified();

        /** The car's verified limits, or UNKNOWN. */
        int chargeLimitMin();

        int chargeLimitMax();

        /** Worker: catalog charge_cap_percent, then charge_cap_enabled=on when the limit reads off, then a readback. */
        Ran<ChargeRun> setChargeLimit(int percent);
    }

    static McpToolResult chargeLimit(int percent, ChargePort car) {
        String audit = "charge limit " + percent + " %";
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        if (!car.dataReady()) return ControlLogic.dataNotReady();
        if (!car.chargeLimitVerified()) {
            return ControlLogic.refusedError(MqttCommandRouter.REFUSED_CHARGE_CAP_UNVERIFIED).audit(audit);
        }
        String carProblem = ControlLogic.chargeLimitProblem(percent, car.chargeLimitMin(), car.chargeLimitMax());
        if (carProblem != null) return McpToolResult.error(McpErrors.INVALID_ARGUMENT, carProblem).audit(audit);
        boolean awake = car.awake();
        Ran<ChargeRun> ran = car.setChargeLimit(percent);
        McpToolResult problem = notDone(ran, "Charge limit " + percent + " %", audit);
        if (problem != null) return problem;
        ChargeRun run = ran.value;
        return ControlLogic.chargeLimitResult(percent, run.set, run.switchOn, run.readPercent, run.readEnabled, awake);
    }

    // ── set_seat_heating / set_seat_ventilation ──────────────────────────

    static final class SeatRun {
        final ControlLogic.StepOutcome outcome;
        /** The car's level after the change (0..3), or UNKNOWN. */
        final int readLevel;

        SeatRun(ControlLogic.StepOutcome outcome, int readLevel) {
            this.outcome = outcome;
            this.readLevel = readLevel;
        }
    }

    interface SeatPort extends CarState {
        /** False only when the car has said this seat lacks it. */
        boolean seatSupported(boolean heat, int position);

        /** Worker: the catalog step, then reads the seat until it shows {@code expectLevel} (bounded). */
        Ran<SeatRun> setSeat(boolean heat, int position, ControlLogic.Step step, int expectLevel);
    }

    static McpToolResult seat(boolean heat, String seat, int level, SeatPort car) {
        String option = ControlLogic.seatOption(level);
        String audit = seat + " seat " + (heat ? "heating " : "ventilation ") + option;
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        if (!car.dataReady()) return ControlLogic.dataNotReady();
        int position = ControlLogic.seatPosition(seat);
        if (!car.seatSupported(heat, position)) {
            return McpToolResult.error(McpErrors.NOT_SUPPORTED, "This car's " + seat + " seat has no "
                    + (heat ? "heating." : "ventilation.")).audit(audit);
        }
        boolean awake = car.awake();
        ControlLogic.Step step = new ControlLogic.Step(ControlLogic.seatKey(heat, seat), null, option, false);
        Ran<SeatRun> ran = car.setSeat(heat, position, step, ControlLogic.seatCarLevel(level));
        McpToolResult problem = notDone(ran, "Seat " + (heat ? "heating" : "ventilation"), audit);
        if (problem != null) return problem;
        return ControlLogic.seatResult(heat, seat, level, ran.value.outcome, ran.value.readLevel, awake);
    }

    // ── set_steering_wheel_heating ───────────────────────────────────────

    static final class SteeringRun {
        final ControlLogic.StepOutcome outcome;
        /** 2 on, 1 off, UNKNOWN. */
        final int readState;

        SteeringRun(ControlLogic.StepOutcome outcome, int readState) {
            this.outcome = outcome;
            this.readState = readState;
        }
    }

    interface SteeringPort extends CarState {
        /** False only when the car has said it has no heated wheel. */
        boolean steeringSupported();

        /** Worker: the catalog step, then reads the wheel until it shows the target (bounded). */
        Ran<SteeringRun> setSteering(ControlLogic.Step step, boolean on);
    }

    static McpToolResult steering(boolean on, SteeringPort car) {
        String audit = "steering wheel heating " + (on ? "on" : "off");
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        if (!car.dataReady()) return ControlLogic.dataNotReady();
        if (!car.steeringSupported()) {
            return McpToolResult.error(McpErrors.NOT_SUPPORTED, "This car has no steering wheel heating.")
                    .audit(audit);
        }
        boolean awake = car.awake();
        ControlLogic.Step step = new ControlLogic.Step(ControlLogic.KEY_STEERING_HEAT, null, on ? "on" : "off", false);
        Ran<SteeringRun> ran = car.setSteering(step, on);
        McpToolResult problem = notDone(ran, "Steering wheel heating", audit);
        if (problem != null) return problem;
        return ControlLogic.steeringResult(on, ran.value.outcome, ran.value.readState, awake);
    }

    // ── set_sentry ───────────────────────────────────────────────────────

    interface SentryPort extends Request {
        /** Request thread: POST /api/surveillance/enable or /disable through McpInternalApi. */
        ControlLogic.RouteReply setSentry(boolean armed) throws Exception;

        /**
         * get_sentry_status's state now (enabled, armed, state, notArmedReason), after a short bounded wait
         * while Sentry is still starting when {@code armed}; null when it can't be read.
         */
        JSONObject sentryState(boolean armed);
    }

    static McpToolResult sentry(boolean armed, Gates gates, SentryPort car) throws Exception {
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        if (!armed) {
            McpToolResult refused = gates.bundle(ControlLogic.WHAT_SENTRY_OFF);
            if (refused != null) return refused.audit("Sentry off");
        }
        ControlLogic.RouteReply reply = car.setSentry(armed);
        boolean saved = reply != null && reply.status >= 200 && reply.status <= 299 && reply.json != null
                && reply.json.optBoolean("success", false);
        return ControlLogic.sentryResult(armed, reply, saved ? car.sentryState(armed) : null);
    }

    // ── run_automation ───────────────────────────────────────────────────

    interface AutomationPort extends Request {
        boolean automationsPaused();

        List<ControlLogic.AutomationEntry> automations();

        ControlAutomationPolicy.Verdict policy(String id);

        /**
         * Run now for this agent's token: busy while another explicit run is queued or running, and checked
         * again on the automation runner right before it starts. {@code id} is a safe id.
         */
        ControlLogic.AutomationStart runAutomation(String id, String tokenId);
    }

    static McpToolResult automation(String id, String name, String tokenId, Gates gates, AutomationPort car)
            throws Exception {
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        McpToolResult refused = gates.bundle(ControlLogic.WHAT_AUTOMATION);
        if (refused != null) return refused.audit("run automation");
        if (car.automationsPaused()) return ControlLogic.automationPaused().audit("run automation");
        ControlLogic.Choice choice = ControlLogic.chooseAutomation(id, name, car.automations());
        if (choice.error != null) return choice.error.audit("run automation");
        ControlLogic.AutomationEntry a = choice.automation;
        if (!ControlAutomationPolicy.runnableMode(a.mode)) return ControlLogic.automationDisabled(a);
        ControlAutomationPolicy.Verdict verdict = car.policy(a.id);
        if (verdict == null || !verdict.allowed) {
            return ControlLogic.automationRefusedByPolicy(a,
                    verdict == null ? ControlAutomationPolicy.NO_STEP : verdict.offendingType);
        }
        if (!McpArgs.isSafeId(a.id)) return ControlLogic.automationIdUnusable(a);
        return ControlLogic.automationStartResult(a, car.runAutomation(a.id, tokenId));
    }

    // ── lock_car ─────────────────────────────────────────────────────────

    static final class LockRun {
        final ControlLogic.RouteReply reply;
        /** The car's own lock reading after the route: 1 unlocked, 2 locked, else unknown. */
        final int lockState;

        LockRun(ControlLogic.RouteReply reply, int lockState) {
            this.reply = reply;
            this.lockState = lockState;
        }
    }

    interface LockPort extends Request {
        /** Worker: POST /api/vehicle/lock, then the car's lock reading. Never gated: locking is the safe way. */
        Ran<LockRun> lock();

        /** The car's lock reading now (request thread, after a pending lock). */
        int lockState();
    }

    static McpToolResult lock(LockPort car) {
        if (!car.onAgentRequest()) return ControlLogic.notOnRequest();
        Ran<LockRun> ran = car.lock();
        if (ran.pending && car.lockState() == ControlLogic.DOOR_LOCKED) return ControlLogic.locked(null);
        McpToolResult problem = notDone(ran, "Lock", "lock");
        if (problem != null) return problem;
        return ControlLogic.lockResult(ran.value.reply, ran.value.lockState);
    }
}

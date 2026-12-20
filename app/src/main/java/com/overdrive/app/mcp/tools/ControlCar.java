package com.overdrive.app.mcp.tools;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpCallContext;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpStore;
import com.overdrive.app.mcp.McpToolResult;
import com.overdrive.app.mqtt.MqttCommandRouter;
import com.overdrive.app.server.AutomationApiHandler;
import com.overdrive.app.server.HttpServer;
import com.overdrive.app.server.McpInternalApi;
import com.overdrive.app.server.Messages;
import com.overdrive.app.server.StepUpGate;
import com.overdrive.app.server.VehicleControlApiHandler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * The live car behind {@link ControlFlows}: Home Assistant's catalog commands, the existing routes and
 * the collector's live reads. Nothing here decides; it only reads and runs what a flow asked for.
 */
final class ControlCar implements ControlFlows.ClimatePort, ControlFlows.ChargePort, ControlFlows.SeatPort,
        ControlFlows.SteeringPort, ControlFlows.SentryPort, ControlFlows.AutomationPort, ControlFlows.LockPort {

    static final ControlCar LIVE = new ControlCar();

    /** The routes the control tools reach through McpInternalApi (request thread). */
    private static final Set<String> ROUTES = ControlLogic.set(
            "POST " + ControlLogic.PATH_SENTRY_ON,
            "POST " + ControlLogic.PATH_SENTRY_OFF);

    /** How long a readback may take to show a write, and how often it is read. */
    private static final long READBACK_MS = 2_500L;
    private static final long READBACK_POLL_MS = 250L;
    /** How long an agent's automation run may take to start before the answer says it is queued. */
    private static final long AUTOMATION_START_WAIT_MS = 2_000L;
    /** How long Sentry may take to arm after it is switched on before the answer says it isn't armed. */
    private static final long SENTRY_SETTLE_MS = 3_000L;
    private static final long SENTRY_POLL_MS = 500L;

    private ControlCar() {}

    /** The owner's lock, as McpCallContext asks it on the request thread. */
    static ControlFlows.Gates gates(final McpCallContext ctx) {
        return new ControlFlows.Gates() {
            @Override
            public McpToolResult powerOn(String what) {
                return ctx.stepUpBlock(StepUpGate.POWER_ON, what);
            }

            @Override
            public McpToolResult bundle(String what) {
                return ctx.stepUpBundleBlock(what);
            }
        };
    }

    private static BydDataCollector collector() {
        return BydDataCollector.getInstance();
    }

    // ── Car state ────────────────────────────────────────────────────────

    @Override
    public boolean onAgentRequest() {
        return HttpServer.callerFacts() != null;
    }

    @Override
    public boolean dataReady() {
        return collector().isInitialized();
    }

    /** As the router's "occupied or awake": power level on, or ACC authoritatively on. */
    @Override
    public boolean awake() {
        BydVehicleData d = collector().getData();
        if (d != null && d.powerLevel != BydVehicleData.UNAVAILABLE && d.powerLevel >= 2) return true;
        try {
            return com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                    && com.overdrive.app.monitor.AccMonitor.isAccOn();
        } catch (Throwable t) {
            return false;
        }
    }

    // ── Climate ──────────────────────────────────────────────────────────

    @Override
    public int acPower() {
        int v = collector().readAcPowerNow();
        return v == 0 || v == 1 ? v : ControlLogic.UNKNOWN;
    }

    @Override
    public boolean remoteClimateActive() {
        return VehicleCommandRouter.getInstance().isRemoteClimateActive();
    }

    @Override
    public long remoteStartHoldOffMs(int tempC) {
        return VehicleCommandRouter.getInstance().climateWakeHoldOffMs(
                new VehicleCommandRouter.ClimateOnCommand(tempC, ControlLogic.REMOTE_MINUTES, true));
    }

    @Override
    public ControlFlows.Ran<ControlFlows.ClimateRun> runSteps(final ControlLogic.ClimatePlan plan) {
        return ControlRunner.run(() -> {
            List<ControlLogic.StepOutcome> done = new ArrayList<>();
            for (ControlLogic.Step step : plan.steps) {
                ControlLogic.StepOutcome outcome = catalog(step);
                done.add(outcome);
                if (!outcome.ok()) return new ControlFlows.ClimateRun(done, ControlLogic.ClimateReadback.none());
            }
            long deadline = System.nanoTime() + READBACK_MS * 1_000_000L;
            ControlLogic.ClimateReadback rb = readClimate();
            while (!ControlLogic.climateLanded(plan, rb) && System.nanoTime() < deadline) {
                Thread.sleep(READBACK_POLL_MS);
                rb = readClimate();
            }
            return new ControlFlows.ClimateRun(done, rb);
        });
    }

    /** The iPhone Shortcut's climate-preset route, run as it is (its own POWER_ON check refuses here too). */
    @Override
    public ControlFlows.Ran<ControlFlows.RemoteRun> remoteStart(ControlLogic.ClimatePlan plan) {
        final String body = ControlLogic.remoteStartBody(plan).toString();
        return ControlRunner.run(() -> new ControlFlows.RemoteRun(
                vehicleRoute(ControlLogic.PATH_REMOTE_CLIMATE, body), acPower()));
    }

    private static ControlLogic.ClimateReadback readClimate() {
        BydDataCollector c = collector();
        int ac = c.readAcPowerNow();
        int fan = c.readAcFanLevelNow();
        return new ControlLogic.ClimateReadback(ac == 0 || ac == 1 ? ac : ControlLogic.UNKNOWN,
                ControlLogic.setpointCelsius(c.readAcSetpointNow(BydDataCollector.AC_TEMP_AREA_DRIVER)),
                ControlLogic.setpointCelsius(c.readAcSetpointNow(BydDataCollector.AC_TEMP_AREA_PASSENGER)),
                fan >= 0 && fan <= ControlLogic.FAN_MAX ? fan : ControlLogic.UNKNOWN);
    }

    // ── Charge limit ─────────────────────────────────────────────────────

    @Override
    public boolean chargeLimitVerified() {
        return MqttCommandRouter.chargeCapBackendVerified();
    }

    @Override
    public int chargeLimitMin() {
        return collector().getChargeCapMinimumPercent();
    }

    @Override
    public int chargeLimitMax() {
        return collector().getChargeCapMaximumPercent();
    }

    @Override
    public ControlFlows.Ran<ControlFlows.ChargeRun> setChargeLimit(final int percent) {
        return ControlRunner.run(() -> {
            ControlLogic.StepOutcome set = catalog(new ControlLogic.Step(ControlLogic.KEY_CHARGE_LIMIT, null,
                    String.valueOf(percent), false));
            ControlLogic.StepOutcome switchOn = null;
            if (set.ok() && collector().getChargeCapEnabled() == 0) {
                switchOn = catalog(new ControlLogic.Step(ControlLogic.KEY_CHARGE_LIMIT_ON, null, "on", false));
            }
            BydDataCollector c = collector();
            int read = c.getChargeCapPercent();
            boolean verifiedBackend = Boolean.TRUE.equals(c.isChargeCapSupported());
            return new ControlFlows.ChargeRun(set, switchOn,
                    verifiedBackend && read >= ControlLogic.CHARGE_MIN && read <= ControlLogic.CHARGE_MAX
                            ? read : ControlLogic.UNKNOWN,
                    c.getChargeCapEnabled());
        });
    }

    // ── Seats and steering wheel ─────────────────────────────────────────

    @Override
    public boolean seatSupported(boolean heat, int position) {
        BydDataCollector c = collector();
        return !Boolean.FALSE.equals(heat ? c.getSeatHeatingSupport(position) : c.getSeatVentilationSupport(position));
    }

    @Override
    public ControlFlows.Ran<ControlFlows.SeatRun> setSeat(final boolean heat, final int position,
                                                         final ControlLogic.Step step, final int expectLevel) {
        return ControlRunner.run(() -> {
            ControlLogic.StepOutcome outcome = catalog(step);
            if (!outcome.ok()) return new ControlFlows.SeatRun(outcome, ControlLogic.UNKNOWN);
            return new ControlFlows.SeatRun(outcome,
                    readUntil(() -> collector().readSeatClimateNow(heat, position), expectLevel));
        });
    }

    @Override
    public boolean steeringSupported() {
        return !Boolean.FALSE.equals(collector().getSteeringWheelHeatSupport());
    }

    @Override
    public ControlFlows.Ran<ControlFlows.SteeringRun> setSteering(final ControlLogic.Step step, final boolean on) {
        return ControlRunner.run(() -> {
            ControlLogic.StepOutcome outcome = catalog(step);
            if (!outcome.ok()) return new ControlFlows.SteeringRun(outcome, ControlLogic.UNKNOWN);
            return new ControlFlows.SteeringRun(outcome,
                    readUntil(() -> collector().getSteeringWheelHeatingState(), on ? 2 : 1));
        });
    }

    // ── Sentry ───────────────────────────────────────────────────────────

    @Override
    public ControlLogic.RouteReply setSentry(boolean armed) throws Exception {
        return internalRoute(armed ? ControlLogic.PATH_SENTRY_ON : ControlLogic.PATH_SENTRY_OFF);
    }

    /** get_sentry_status's own state (safe zone, low battery, pipeline…), re-read while Sentry is starting. */
    @Override
    public JSONObject sentryState(boolean armed) {
        JSONObject state = readSentryState();
        long deadline = System.nanoTime() + SENTRY_SETTLE_MS * 1_000_000L;
        while (armed && ControlLogic.sentryStarting(state) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(SENTRY_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            state = readSentryState();
        }
        return state;
    }

    private static JSONObject readSentryState() {
        try {
            return ReadMap.sentryStatus(ReadSources.sentry(), java.time.ZoneId.systemDefault());
        } catch (Throwable t) {
            return null;
        }
    }

    // ── Automations ──────────────────────────────────────────────────────

    @Override
    public boolean automationsPaused() {
        return Automations.isServiceModeDisabled();
    }

    /** In English, as get_automations lists them, so a listed name always finds its automation. */
    @Override
    public List<ControlLogic.AutomationEntry> automations() {
        return Messages.withLocale("en", ControlCar::automationsHere);
    }

    private static List<ControlLogic.AutomationEntry> automationsHere() {
        JSONArray picker = Automations.listForPicker(null);
        JSONObject stored = Automations.toJson();
        List<ControlLogic.AutomationEntry> out = new ArrayList<>();
        for (int i = 0; i < picker.length(); i++) {
            JSONObject row = picker.optJSONObject(i);
            if (row == null) continue;
            String id = row.optString("id", "");
            if (id.isEmpty()) continue;
            // The name exactly as get_automations shows it, so a listed name and the candidates match.
            String raw = row.optString("name", "");
            String shown = ReadFormat.text(raw, ControlLogic.LISTED_NAME_MAX);
            out.add(new ControlLogic.AutomationEntry(id, shown != null ? shown : raw, raw,
                    ControlAutomationPolicy.modeOf(stored.optJSONObject(id))));
        }
        return out;
    }

    @Override
    public ControlAutomationPolicy.Verdict policy(String id) {
        return ControlAutomationPolicy.check(Automations.primaryActionsOf(id), ControlAutomationPolicy.LIVE_GROUPS);
    }

    @Override
    public ControlLogic.AutomationStart runAutomation(final String id, final String tokenId) {
        if (!McpArgs.isSafeId(id)) return null;
        // The automation as this run starts it, its pauses and steps so far (the runner's one thread only).
        final ControlAutomationPolicy.RunCheck check = new ControlAutomationPolicy.RunCheck(id);
        AutomationApiHandler.AgentRun run = AutomationApiHandler.runForAgent(id,
                () -> refusalAtStart(check, tokenId),
                step -> refusalAtStep(check, step, tokenId),
                AUTOMATION_START_WAIT_MS);
        return run == null ? null : new ControlLogic.AutomationStart(run.state, run.skippedBecause);
    }

    /** Right before an agent's run starts: the switches, then the automation as it is saved now. */
    private static String refusalAtStart(ControlAutomationPolicy.RunCheck check, String tokenId) {
        String now = refusalNow(tokenId);
        if (now != null) return now;
        return check.atStart() == null ? null : ControlLogic.RUN_REFUSED_AUTOMATION;
    }

    /**
     * Right before each of its steps runs: the switches, then whether the owner has edited, switched off or
     * deleted the automation since, then that step and the run's pauses and steps so far.
     */
    private static String refusalAtStep(ControlAutomationPolicy.RunCheck check, AutomationAction step,
                                        String tokenId) {
        String now = refusalNow(tokenId);
        if (now != null) return now;
        String refused = check.atStep(step);
        return refused == null ? null : ControlLogic.RUN_REFUSED_AUTOMATION + " (" + refused + ")";
    }

    /** Agent access, this token, "Allow vehicle control", the lock, a service visit, the automations pause. */
    private static String refusalNow(String tokenId) {
        return ControlLogic.agentRunRefusal(McpStore.isEnabled(), tokenHasControl(tokenId),
                McpStore.isControlAllowed(), StepUpGate.anyGated(), ServiceVisit.isHidden(),
                Automations.isServiceModeDisabled(), true);
    }

    /** The token is still live (not revoked or expired) and still has the control scope. */
    private static boolean tokenHasControl(String tokenId) {
        if (tokenId == null) return false;
        for (McpStore.TokenInfo t : McpStore.list(System.currentTimeMillis() / 1000L)) {
            if (tokenId.equals(t.id)) return t.scope == McpScope.CONTROL;
        }
        return false;
    }

    // ── Lock ─────────────────────────────────────────────────────────────

    @Override
    public ControlFlows.Ran<ControlFlows.LockRun> lock() {
        return ControlRunner.runLock(() -> new ControlFlows.LockRun(
                vehicleRoute(ControlLogic.PATH_LOCK, "{}"), collector().readDoorLockState()));
    }

    @Override
    public int lockState() {
        return collector().readDoorLockState();
    }

    // ── Plumbing ─────────────────────────────────────────────────────────

    /** One Home Assistant catalog command (only {@link ControlLogic#CATALOG_KEYS}), on this thread. */
    private static ControlLogic.StepOutcome catalog(ControlLogic.Step step) {
        if (!ControlLogic.CATALOG_KEYS.contains(step.key)) {
            return new ControlLogic.StepOutcome(step, MqttCommandRouter.REFUSED_SENSITIVE, null, null, null);
        }
        MqttCommandRouter.Direct d = MqttCommandRouter.runDirect(step.key, step.sub, step.payload);
        if (d.result == null) {
            return new ControlLogic.StepOutcome(step,
                    d.refused != null ? d.refused : MqttCommandRouter.REFUSED_INVALID, null, null, null);
        }
        return new ControlLogic.StepOutcome(step, null, d.result.outcome, d.result.pathString(), d.echoValue);
    }

    /**
     * A fixed {@code /api/vehicle} route run in-process on the control worker. McpInternalApi runs a
     * route on the request thread only; here the route's lock checks see the exemption carried over by
     * {@link ControlRunner}, which a remote agent never has.
     */
    private static ControlLogic.RouteReply vehicleRoute(String path, String body) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!VehicleControlApiHandler.handle("POST", path, body, out)) return null;
        return ControlLogic.parseHttp(out.toByteArray());
    }

    /** A route run through McpInternalApi on the request thread, so it sees the agent's own caller facts. */
    private static ControlLogic.RouteReply internalRoute(String path) throws Exception {
        McpInternalApi.Response r = McpInternalApi.call(ROUTES, "POST", path, "{}");
        return r == null ? null : new ControlLogic.RouteReply(r.status, r.json());
    }

    /** Reads until {@code read} shows {@code expect} or the readback window ends; the last reading. */
    private static int readUntil(IntSupplier read, int expect) throws InterruptedException {
        long deadline = System.nanoTime() + READBACK_MS * 1_000_000L;
        int value = read.getAsInt();
        while (value != expect && System.nanoTime() < deadline) {
            Thread.sleep(READBACK_POLL_MS);
            value = read.getAsInt();
        }
        return value;
    }
}

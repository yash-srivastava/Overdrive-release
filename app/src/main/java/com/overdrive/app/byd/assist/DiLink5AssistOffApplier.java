package com.overdrive.app.byd.assist;

import android.content.Context;
import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.byd.assist.DiLink5AssistOffGate.Control;
import com.overdrive.app.byd.assist.DiLink5AssistOffPlan.Action;
import com.overdrive.app.byd.assist.DiLink5AssistOffPlan.Motion;
import com.overdrive.app.byd.assist.DiLink5AssistOffStatus.State;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.config.ServiceVisit;
import com.overdrive.app.config.UnifiedConfigManager;
import com.overdrive.app.logging.DaemonLogger;

import java.io.File;
import java.util.EnumSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONObject;

/**
 * Opt-in DiLink 5 assist-off profile: turns explicitly selected driver-assistance features off
 * once per ignition cycle, from the app process (the DiLink 5 producer, where the DiPilot SDK
 * device is reachable).
 *
 * <p>Entry points are called by {@code BydDataCollector}: {@link #onAccOn} on the OFF→ON edge (after
 * the poll scheduler holds its new generation), {@link #onAccOff} on the ON→OFF edge, and
 * {@link #onProducerStarted} at the end of a successful producer start with ACC already on (boot
 * produces no edge). All three return immediately; the work runs on one daemon thread.
 *
 * <p>Invariants:
 * <ul>
 *   <li>Gate first, allocation-free: off DiLink 5 the call is one volatile read; with an
 *       unconfirmed model or nothing opted in it returns before scheduling anything, and no
 *       status is ever written.</li>
 *   <li>One run per ignition cycle. Every ACC edge bumps {@link #cycleGeneration}; a worker aborts
 *       as soon as its generation is no longer current, ACC reads off, or this process stops being
 *       the DiLink 5 producer ({@code diLink5DiPilotDeviceForAssistOff() == null}, e.g. a mode
 *       change mid-run), so a rapid OFF→ON ends the old run and starts a fresh one that waits for
 *       readiness again.</li>
 *   <li>Readiness before any write: the TS assist adapter manager is connected AND the DiPilot CPD
 *       getter reports a real state (1, 2 or 3) AND there is positive stationary evidence (not needed
 *       with the while-driving opt-in, see below). Polled every
 *       {@link #READINESS_POLL_MS} for up to {@link #READINESS_DEADLINE_MS}; never ready, or no
 *       stationary evidence by then → the cycle is skipped and logged.</li>
 *   <li>Stationary only, with positive evidence ({@link DiLink5AssistOffPlan#motion}): a known
 *       snapshot speed of at most {@link #STATIONARY_MAX_KMH}, or a known snapshot gear of P. An
 *       unknown speed is NOT stationary. Checked immediately before every write: moving or no
 *       evidence ends the whole run for this cycle — assist behaviour is never changed under a
 *       moving driver, and there is no retry until the next ACC ON.</li>
 *   <li>Unless the owner opted in to applying while driving
 *       ({@link DiLink5AssistOffProfile#KEY_WHILE_DRIVING}, default off, snapshotted at the ACC edge
 *       and re-read live like the control opt-ins): then moving or no evidence never ends the run
 *       and the selected controls are written as soon as the adapter is ready, so the driver does
 *       not switch them off by hand while driving.</li>
 *   <li>Live opt-in: before every write attempt the vehicle config is re-read
 *       ({@link DiLink5AssistOffGate#writeDenial}); a control must have been opted in at the ACC
 *       edge AND still be opted in, on DiLink 5, with the model still confirmed. A toggle switched
 *       off during the readiness wait leaves that control {@code disabled} with the reason.</li>
 *   <li>Routes are the public DiPilot SDK setters/getters by name ({@link DiLink5AssistOffControls});
 *       CPD reuses {@code BydDataCollector.writeDiLink5DiPilotCpd}. The collector's generic DiPilot
 *       on/off switch helper and the automation/MQTT CPD path (with its driving-evidence gate) are
 *       not involved: the
 *       user's explicit CPD opt-in — offered only for the model without a cabin-camera CPD
 *       switch — stands in for that evidence here and nowhere else.</li>
 *   <li>Readback-verified per {@link DiLink5AssistOffPlan}: up to three attempts, two seconds
 *       apart, each polled for six seconds. DMS is read back through the settings callback
 *       ({@link DiLink5DmsSettingsClient#apply}): {@code verified} only when it reports the three
 *       switches at the owner's choice; when the service never answers, a sent request stays
 *       {@code request_sent} (partial delivery: {@code partial: ...}), never {@code applied}.
 *       SLW is written every pass and is {@code request_sent} when no clean off reads back.</li>
 *   <li>After the pass, {@link #watch} keeps the verified DMS, SLW and chime off (SLW also when
 *       {@code request_sent}) for a few minutes with the same rules, re-applying a capped number
 *       of times when the car turns one back on.</li>
 *   <li>Nothing here feeds the legacy lane-assist vocabulary, MQTT, the keymap or the quick panel;
 *       the status surface is additive ({@link DiLink5AssistOffStatus}).</li>
 * </ul>
 */
public final class DiLink5AssistOffApplier {

    private static final DaemonLogger logger = DaemonLogger.getInstance("DiLink5AssistOff");

    static final long READINESS_DEADLINE_MS = DiLink5AssistOffPlan.READINESS_DEADLINE_MS;
    static final long READINESS_POLL_MS = DiLink5AssistOffPlan.READINESS_POLL_MS;
    static final double STATIONARY_MAX_KMH = DiLink5AssistOffPlan.STATIONARY_MAX_KMH;
    static final long DMS_BIND_TIMEOUT_MS = 5_000L;
    private static final String ASSIST_ADAPTER_GETTER = "getCarAssistAdapterManager";
    private static final int UNAVAILABLE = DiLink5AssistOffControls.READ_UNAVAILABLE;

    private static final Object LOCK = new Object();
    /** Bumped on every ACC edge; a worker runs only while its captured value is current. */
    private static final AtomicLong cycleGeneration = new AtomicLong();
    /**
     * Generation whose gate was already evaluated (run scheduled or not); guarded by {@link #LOCK}.
     * Marked before the gate so an opt-in flipped mid-drive waits for the next ignition, exactly
     * as the UI promises, instead of writing to a moving car's assist settings.
     */
    private static long evaluatedCycle = Long.MIN_VALUE;
    private static ExecutorService executor;
    private static Future<?> pending;
    private static volatile boolean statusDirWarned;

    private DiLink5AssistOffApplier() {
    }

    /** ACC OFF→ON edge (producer process). {@code accGeneration} is informational for the status. */
    public static void onAccOn(Context context, long accGeneration) {
        long cycle = cycleGeneration.incrementAndGet();
        scheduleIfEligible(context, cycle, accGeneration, "ACC ON");
    }

    /** ACC ON→OFF edge: invalidates the cycle and interrupts any run still in flight. */
    public static void onAccOff() {
        cycleGeneration.incrementAndGet();
        synchronized (LOCK) {
            if (pending != null) {
                pending.cancel(true);
                pending = null;
            }
        }
    }

    /** Producer started with ACC already on (boot): same run, idempotent per cycle. */
    public static void onProducerStarted(Context context) {
        scheduleIfEligible(context, cycleGeneration.get(), -1L, "producer start");
    }

    /** Current cycle generation, for diagnostics and tests. */
    static long cycleGeneration() {
        return cycleGeneration.get();
    }

    private static void scheduleIfEligible(
            Context context, long cycle, long accGeneration, String trigger) {
        // Cheapest gates first: a volatile read off DiLink 5, one long compare when this cycle
        // was already evaluated. Neither allocates.
        if (!DiLink5Platform.isSelected() || context == null) return;
        // A Service Mode pause changes nothing on the car by itself. Asked before the cycle is marked, so a
        // pause doesn't use it up.
        if (ServiceVisit.isHiddenInConfig()
                || ServiceModeFeatureGate.isPausedInConfig("vehicle_assistance")) return;
        synchronized (LOCK) {
            if (evaluatedCycle == cycle) return;
            evaluatedCycle = cycle;
        }
        Eligibility eligibility = eligibility();
        if (eligibility == null) return;
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        synchronized (LOCK) {
            if (cycleGeneration.get() != cycle) return;   // an ACC edge raced the gate
            if (executor == null) {
                executor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "DiLink5AssistOff");
                    t.setDaemon(true);
                    return t;
                });
            }
            if (pending != null) pending.cancel(true);
            pending = executor.submit(() -> run(app, cycle, accGeneration, eligibility, trigger));
        }
    }

    /**
     * Model + opt-in snapshot taken at scheduling time (the ACC edge); null when the gate is closed.
     * The snapshot names the controls this cycle may write and feeds the status file; the actual
     * permission for each write is {@link #denial}, which re-reads the config every time.
     */
    private static final class Eligibility {
        final String modelId;
        final String modelSource;
        final DiLink5AssistOffProfile profile;
        final boolean whileDriving;

        Eligibility(String modelId, String modelSource, DiLink5AssistOffProfile profile,
                boolean whileDriving) {
            this.modelId = modelId;
            this.modelSource = modelSource;
            this.profile = profile;
            this.whileDriving = whileDriving;
        }

        /**
         * While-driving opt-in in force now: snapshot at the ACC edge AND the live config
         * ({@link DiLink5AssistOffGate#whileDrivingAllowed}). Fail-closed: unreadable config is off.
         */
        boolean whileDriving() {
            if (!whileDriving) return false;
            try {
                return DiLink5AssistOffGate.whileDrivingAllowed(true,
                        DiLink5AssistOffProfile.whileDrivingFromVehicle(
                                UnifiedConfigManager.getVehicle()));
            } catch (Throwable failure) {
                return false;
            }
        }

        /**
         * DMS choice in force now: all off only when chosen at the ACC edge AND still chosen, so
         * a change to turn more off waits for the next ignition. Unreadable config: less off.
         */
        DiLink5DmsSettingsClient.Mode dmsMode() {
            boolean distraction = profile.dmsDistractionOnly;
            if (!distraction) {
                try {
                    distraction = DiLink5AssistOffProfile.fromVehicle(
                            UnifiedConfigManager.getVehicle()).dmsDistractionOnly;
                } catch (Throwable failure) {
                    distraction = true;
                }
            }
            return distraction ? DiLink5DmsSettingsClient.Mode.DISTRACTION_ONLY
                    : DiLink5DmsSettingsClient.Mode.ALL;
        }

        /**
         * Live write check: re-reads {@code UnifiedConfigManager.getVehicle()} (model, provenance
         * and this control's opt-in) and the platform flag, and combines them with the ACC-edge
         * snapshot through {@link DiLink5AssistOffGate#writeDenial}. Null means the write may go
         * ahead; otherwise the reason. Fail-closed: an unreadable config denies.
         */
        String denial(Control control) {
            // A Service Mode pause that started during this run: no further writes.
            if (ServiceVisit.isHiddenInConfig()
                    || ServiceModeFeatureGate.isPausedInConfig("vehicle_assistance")) {
                return "paused by Service Mode";
            }
            boolean selected = DiLink5Platform.isSelected();
            try {
                JSONObject vehicle = UnifiedConfigManager.getVehicle();
                return DiLink5AssistOffGate.writeDenial(
                        selected, profile,
                        vehicle.optString("modelId", ""),
                        vehicle.optString("modelSource", ""),
                        DiLink5AssistOffProfile.fromVehicle(vehicle),
                        control);
            } catch (Throwable failure) {
                logger.debug("DI5 assist-off: config unreadable before " + control.key()
                        + " write: " + failure.getMessage());
                return "config unreadable before write";
            }
        }
    }

    private static Eligibility eligibility() {
        try {
            JSONObject vehicle = UnifiedConfigManager.getVehicle();
            String modelId = vehicle.optString("modelId", "");
            String modelSource = vehicle.optString("modelSource", "");
            if (!DiLink5AssistOffGate.modelConfirmedForProfile(
                    DiLink5Platform.isSelected(), modelId, modelSource)) {
                return null;
            }
            DiLink5AssistOffProfile profile = DiLink5AssistOffProfile.fromVehicle(vehicle);
            if (!profile.anyEnabled()) return null;
            return new Eligibility(modelId, modelSource, profile,
                    DiLink5AssistOffProfile.whileDrivingFromVehicle(vehicle));
        } catch (Throwable failure) {
            // Fail closed: an unreadable config never writes to the car.
            logger.debug("DI5 assist-off: config unreadable, not scheduling: " + failure.getMessage());
            return null;
        }
    }

    // ── Worker ─────────────────────────────────────────────────────────────

    private static void run(
            Context context, long cycle, long accGeneration, Eligibility e, String trigger) {
        BydDataCollector collector = BydDataCollector.getInstance();
        DiLink5AssistOffStatus status = new DiLink5AssistOffStatus(
                cycle, accGeneration, trigger, e.modelId, System.currentTimeMillis(), e.profile);
        File statusFile = resolveStatusFile(context);
        status.retainPreviousCycle(statusFile);
        logger.info("DI5 assist-off: cycle " + cycle + " (" + trigger + ") model=" + e.modelId
                + " profile " + e.profile + (e.whileDriving ? " whileDriving=true" : "")
                + (e.profile.dms ? " dms=" + e.dmsMode().label : ""));
        publish(statusFile, status);
        DiLink5DmsSettingsClient.Session dms =
                e.profile.dms ? new DiLink5DmsSettingsClient.Session(context) : null;
        try {
            Object dp = awaitReadiness(context, collector, e, cycle, status, statusFile);
            if (dp == null) return;
            for (Control control : Control.values()) {
                if (!e.profile.isEnabled(control)) continue;   // not opted in at the ACC edge
                if (!stillCurrent(collector, cycle)) {
                    endRun(status, statusFile, "superseded before " + control.key());
                    return;
                }
                String denied = e.denial(control);
                if (denied != null) {
                    // Opt-in cleared (or model / platform changed) during the readiness wait: this
                    // control is not written this cycle; the others are judged on their own.
                    status.update(control, State.DISABLED, 0, System.currentTimeMillis(),
                            UNAVAILABLE, UNAVAILABLE, denied);
                    logger.info("DI5 assist-off " + control.key() + ": not written: " + denied);
                    publish(statusFile, status);
                    continue;
                }
                boolean keepGoing = control == Control.DMS
                        ? applyDms(collector, e, dms, cycle, status, statusFile)
                        : applySdkControl(collector, e, dp, control, cycle, status, statusFile);
                if (!keepGoing) return;
            }
            watch(context, collector, e, dms, cycle, status, statusFile);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            endRun(status, statusFile, "interrupted (ACC OFF)");
        } catch (Throwable failure) {
            logger.warn("DI5 assist-off: cycle " + cycle + " aborted: " + failure);
            endRun(status, statusFile, "error: " + failure.getClass().getSimpleName());
        } finally {
            if (dms != null) dms.close();
            status.finished(System.currentTimeMillis());
            publish(statusFile, status);
            logger.info("DI5 assist-off: cycle " + cycle + " done: " + status.summary());
        }
    }

    /**
     * Waits for the assist adapter manager, a real CPD state AND positive stationary evidence
     * (known speed ≤ {@link #STATIONARY_MAX_KMH} or known gear P), all on the same poll. Returns the
     * DiPilot device, or null after writing a skip: never ready, no stationary evidence within the
     * deadline ("no stationary evidence (speed and gear unknown)"), moving, or superseded. With the
     * while-driving opt-in only the adapter and the CPD read are waited for.
     */
    private static Object awaitReadiness(
            Context context,
            BydDataCollector collector,
            Eligibility e,
            long cycle,
            DiLink5AssistOffStatus status,
            File statusFile) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + READINESS_DEADLINE_MS;
        int lastCpd = UNAVAILABLE;
        boolean adapterLogged = false;
        while (true) {
            if (!cycleCurrent(collector, cycle)) {
                endRun(status, statusFile, "superseded before readiness");
                return null;
            }
            Object dp = collector.diLink5DiPilotDeviceForAssistOff();
            lastCpd = dp != null ? readInt(dp, DiLink5AssistOffControls.CPD.getter) : UNAVAILABLE;
            boolean adapterReady = dp != null
                    && DiLink5AssistOffControls.isSealion7ReadinessRead(lastCpd)
                    && BydDeviceHelper.isDiLink5AdapterReady(context, dp, ASSIST_ADAPTER_GETTER);
            if (adapterReady && !status.isReadinessObserved()) {
                status.readinessObserved(System.currentTimeMillis());
                publish(statusFile, status);
            }
            DiLink5AssistOffStationaryReader.Reading reading =
                    resolveMotionEvidence(context, collector);
            double speed = reading.speedKmh;
            int gear = reading.gearMode;
            Motion motion = DiLink5AssistOffPlan.motion(speed, gear);
            String evidence = DiLink5AssistOffPlan.describeMotion(speed, gear);
            boolean whileDriving = e.whileDriving();
            status.recordReadinessPoll(SystemClock.elapsedRealtime(), adapterReady, lastCpd,
                    speed, gear, whileDriving);
            if (DiLink5AssistOffPlan.motionEndsRun(motion, whileDriving)) {
                endRun(status, statusFile, evidence
                        + " during the readiness wait; no further writes this cycle");
                return null;
            }
            boolean motionOk = DiLink5AssistOffPlan.motionAllowsWrite(motion, whileDriving);
            if (adapterReady && motionOk) {
                logger.info("DI5 assist-off: DiPilot assist adapter ready (getCpdStatus="
                        + lastCpd + "), " + evidence
                        + (motion == Motion.STATIONARY ? "" : "; applying while driving (opt-in)"));
                return dp;
            }
            if (adapterReady && !adapterLogged) {
                adapterLogged = true;
                logger.info("DI5 assist-off: DiPilot assist adapter ready (getCpdStatus="
                        + lastCpd + "); waiting for stationary evidence: " + evidence);
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                // Adapter never came up → the classic "not ready" (plus the missing evidence when
                // that is also lacking); adapter up but still no speed/gear evidence → the
                // no-evidence skip. Both end the cycle with no write.
                String reason = adapterReady
                        ? evidence
                        : "not ready within " + (READINESS_DEADLINE_MS / 1000L)
                                + " s (getCpdStatus=" + describe(lastCpd) + ")"
                                + (motionOk ? "" : "; " + evidence);
                endRun(status, statusFile, reason);
                return null;
            }
            Thread.sleep(READINESS_POLL_MS);
        }
    }

    /**
     * One SDK-routed control (CPD, LDA, ELKA, SLW). Returns false when the run must stop (moving,
     * no stationary evidence, or superseded); true when this control reached a terminal state (or
     * was denied by the live config re-read) and the next may proceed.
     */
    private static boolean applySdkControl(
            BydDataCollector collector,
            Eligibility e,
            Object dp,
            Control control,
            long cycle,
            DiLink5AssistOffStatus status,
            File statusFile) throws InterruptedException {
        DiLink5AssistOffControls.Spec spec = DiLink5AssistOffControls.spec(control);
        DiLink5AssistOffPlan plan = new DiLink5AssistOffPlan(control);
        int writeValue = spec.offWriteValue;
        int[] frames = control == Control.SLW ? new int[2] : null;   // newest raw SLW frames
        int lastRead = readProfileState(dp, spec, frames);
        String firstFrames = describeFrames(frames);
        int before = lastRead;          // readback immediately before the latest write
        int unloggedAttempt = 0;        // attempt whose outcome line has not been logged yet
        while (true) {
            if (!stillCurrent(collector, cycle)) {
                plan.fail("superseded");
                // A write that already went out is "failed" (not confirmed), never "skipped".
                status.update(control, plan.attempts() > 0 ? State.FAILED : State.SKIPPED,
                        plan.attempts(), System.currentTimeMillis(), before, lastRead,
                        plan.attempts() > 0 ? "not confirmed; superseded" : "superseded");
                endRun(status, statusFile, "superseded during " + control.key());
                return false;
            }
            long now = SystemClock.elapsedRealtime();
            Action action = plan.nextAction(now, lastRead, status.isReadinessObserved());
            switch (action) {
                case WRITE: {
                    if (unloggedAttempt > 0) {
                        logAttempt(control, unloggedAttempt, writeValue, before, lastRead, false,
                                "no off readback within the verify window");
                    }
                    // Live re-read of model, provenance and this control's opt-in before EVERY
                    // write attempt. A denial ends this control only; a write that already went
                    // out and was not confirmed is "failed", one that never went out "disabled".
                    String denied = e.denial(control);
                    if (denied != null) {
                        boolean wrote = plan.attempts() > 0;
                        status.update(control, wrote ? State.FAILED : State.DISABLED,
                                plan.attempts(), System.currentTimeMillis(), before, lastRead,
                                wrote ? "not confirmed; " + denied : denied);
                        logger.info("DI5 assist-off " + control.key() + ": not written (attempt "
                                + (plan.attempts() + 1) + "): " + denied);
                        publish(statusFile, status);
                        return true;
                    }
                    if (!motionAllowsWrite(collector, e, status, statusFile,
                            control.key() + " attempt " + (plan.attempts() + 1))) {
                        return false;
                    }
                    before = lastRead;
                    boolean accepted = control == Control.CPD
                            ? collector.writeDiLink5DiPilotCpd(writeValue)
                            : writeInt(dp, spec.setter, writeValue);
                    plan.noteWrite(now, accepted);
                    unloggedAttempt = plan.attempts();
                    status.update(control, accepted ? State.APPLIED : State.PENDING,
                            plan.attempts(), System.currentTimeMillis(), before, UNAVAILABLE,
                            accepted ? "write accepted, awaiting readback" : "write refused");
                    if (!accepted) {
                        logAttempt(control, unloggedAttempt, writeValue, before, UNAVAILABLE, false,
                                "write refused by the SDK");
                        unloggedAttempt = 0;
                    }
                    publish(statusFile, status);
                    break;
                }
                case WAIT:
                    Thread.sleep(DiLink5AssistOffPlan.VERIFY_POLL_MS);
                    break;
                case VERIFIED:
                case ALREADY_OFF: {
                    String detail = action == Action.ALREADY_OFF
                            ? "already off; no write" : "readback confirmed off";
                    if (control == Control.CPD) {
                        if (before == 3) detail += "; was on (Delay)";
                        int carSvc = collector.readDiLink5DiPilotCpdStatusForAssistOff();
                        if (carSvc != UNAVAILABLE) detail += "; car_service=" + carSvc;
                    }
                    detail += slwFrames(firstFrames, frames);
                    status.update(control, State.VERIFIED, plan.attempts(),
                            System.currentTimeMillis(), before, lastRead, detail);
                    if (action == Action.ALREADY_OFF) {
                        logger.info("DI5 assist-off " + control.key() + ": already off (read="
                                + lastRead + "), no write");
                    } else {
                        logAttempt(control, plan.attempts(), writeValue, before, lastRead, true,
                                detail);
                    }
                    publish(statusFile, status);
                    return true;
                }
                case REQUEST_SENT: {
                    // SLW: the off write went out, but the readback was neither off nor on.
                    String detail = "request sent; no clean off readback"
                            + slwFrames(firstFrames, frames);
                    status.update(control, State.REQUEST_SENT, plan.attempts(),
                            System.currentTimeMillis(), before, lastRead, detail);
                    logAttempt(control, unloggedAttempt, writeValue, before, lastRead, false,
                            detail);
                    publish(statusFile, status);
                    return true;
                }
                case GIVE_UP:
                case FAILED:
                default: {
                    String detail = (action == Action.FAILED
                            ? plan.failure()
                            : "no off readback after " + plan.attempts() + " attempt(s); last read="
                                    + describe(lastRead)) + slwFrames(firstFrames, frames);
                    status.update(control, State.FAILED, plan.attempts(),
                            System.currentTimeMillis(), before, lastRead, detail);
                    if (unloggedAttempt > 0) {
                        logAttempt(control, unloggedAttempt, writeValue, before, lastRead, false,
                                detail + " (giving up)");
                    } else {
                        logger.warn("DI5 assist-off " + control.key() + ": giving up: " + detail);
                    }
                    publish(statusFile, status);
                    return true;
                }
            }
            lastRead = readProfileState(dp, spec, frames);
        }
    }

    /**
     * DMS via the vendor settings Binder. Same contract as {@link #applySdkControl}: the settings
     * callback reading the three switches back at the owner's choice is {@code verified} (already
     * there: no write); read back otherwise after the attempts is {@code failed}. When the service
     * never answers, the settings are tracked per transaction as before: all acknowledged →
     * {@code request_sent}; some → {@code request_sent} with {@code partial: ...}; none →
     * {@code failed}. Never {@code applied}.
     */
    private static boolean applyDms(
            BydDataCollector collector,
            Eligibility e,
            DiLink5DmsSettingsClient.Session session,
            long cycle,
            DiLink5AssistOffStatus status,
            File statusFile) throws InterruptedException {
        DiLink5AssistOffPlan plan = new DiLink5AssistOffPlan(Control.DMS);
        DiLink5DmsSettingsClient.Delivery delivery = new DiLink5DmsSettingsClient.Delivery();
        String lastDetail = "";
        String mismatch = null;   // newest readback that differed from the target
        while (true) {
            if (!stillCurrent(collector, cycle)) {
                if (plan.isTerminal()) return true;   // request_sent already recorded; nothing left
                if (delivery.anyAcknowledged()) {
                    // Part of the request did go out; report what was acknowledged.
                    finishDms(status, statusFile, plan, delivery, mismatch, "not sent; superseded");
                } else {
                    status.update(Control.DMS, plan.attempts() > 0 ? State.FAILED : State.SKIPPED,
                            plan.attempts(), System.currentTimeMillis(), UNAVAILABLE, UNAVAILABLE,
                            plan.attempts() > 0 ? "not sent; superseded" : "superseded");
                }
                endRun(status, statusFile, "superseded during dms");
                return false;
            }
            long now = SystemClock.elapsedRealtime();
            Action action = plan.nextAction(now, UNAVAILABLE, status.isReadinessObserved());
            switch (action) {
                case WRITE: {
                    // Live re-read of model, provenance and the DMS opt-in before EVERY attempt.
                    String denied = e.denial(Control.DMS);
                    if (denied != null) {
                        logger.info("DI5 assist-off dms: not written (attempt "
                                + (plan.attempts() + 1) + "): " + denied);
                        if (plan.attempts() == 0) {
                            status.update(Control.DMS, State.DISABLED, 0,
                                    System.currentTimeMillis(), UNAVAILABLE, UNAVAILABLE, denied);
                            publish(statusFile, status);
                        } else {
                            finishDms(status, statusFile, plan, delivery, mismatch,
                                    "not sent; " + denied);
                        }
                        return true;
                    }
                    if (!motionAllowsWrite(collector, e, status, statusFile,
                            "dms attempt " + (plan.attempts() + 1))) {
                        dmsStopped(status, statusFile, plan, delivery, mismatch);
                        return false;
                    }
                    DiLink5DmsSettingsClient.Mode mode = e.dmsMode();
                    String where = "dms write " + (plan.attempts() + 1);
                    // Binding and the first readback take seconds: motion is checked again
                    // right before the first setter.
                    DiLink5DmsSettingsClient.Result result = DiLink5DmsSettingsClient.apply(
                            session, mode, delivery, DMS_BIND_TIMEOUT_MS,
                            DiLink5AssistOffPlan.VERIFY_WINDOW_MS,
                            () -> motionAllowsWrite(collector, e, status, statusFile, where));
                    if (result.outcome == DiLink5DmsSettingsClient.Outcome.BLOCKED) {
                        dmsStopped(status, statusFile, plan, delivery, mismatch);
                        return false;
                    }
                    lastDetail = result.toString();
                    if (result.outcome == DiLink5DmsSettingsClient.Outcome.MATCHED) {
                        boolean wrote = result.wrote || delivery.anyAcknowledged();
                        if (result.wrote) plan.noteWrite(now, true);
                        String detail = (wrote ? "readback confirmed " + mode.label
                                : "already " + mode.label + "; no write") + ": " + result.detail;
                        status.update(Control.DMS, State.VERIFIED, plan.attempts(),
                                System.currentTimeMillis(), UNAVAILABLE, UNAVAILABLE, detail);
                        logger.info("DI5 assist-off dms: " + detail);
                        publish(statusFile, status);
                        return true;
                    }
                    if (result.outcome == DiLink5DmsSettingsClient.Outcome.REQUEST_SENT) {
                        // All three settings acknowledged (cumulatively), no answer: terminal.
                        plan.noteRequestSent(now);
                        status.update(Control.DMS, State.REQUEST_SENT, plan.attempts(),
                                System.currentTimeMillis(), UNAVAILABLE, UNAVAILABLE,
                                "request sent; no full readback: " + result.detail);
                        logger.info("DI5 assist-off dms: attempt " + plan.attempts()
                                + " request sent (no full readback): " + result.detail);
                    } else {
                        if (result.outcome == DiLink5DmsSettingsClient.Outcome.MISMATCH) {
                            mismatch = result.detail;
                        }
                        plan.noteWrite(now, false);
                        status.update(Control.DMS, State.PENDING, plan.attempts(),
                                System.currentTimeMillis(), UNAVAILABLE, UNAVAILABLE, lastDetail);
                        logger.warn("DI5 assist-off dms: attempt " + plan.attempts()
                                + " not confirmed: " + lastDetail);
                    }
                    publish(statusFile, status);
                    break;
                }
                case WAIT:
                    Thread.sleep(DiLink5AssistOffPlan.VERIFY_POLL_MS);
                    break;
                case REQUEST_SENT:
                    return true;
                default: {
                    // Attempt budget exhausted: partial → request_sent + "partial: ...", none → failed.
                    finishDms(status, statusFile, plan, delivery, mismatch,
                            "not sent after " + plan.attempts() + " attempt(s): " + lastDetail);
                    return true;
                }
            }
        }
    }

    /**
     * Final DMS state once no further attempt will be made: {@code failed} when the car read back
     * otherwise ({@code mismatch}), else from the per-transaction record: {@code request_sent}
     * (all or some acknowledged; the latter with the {@code partial: ...} summary) or
     * {@code failed} with {@code failureDetail}.
     */
    private static void finishDms(
            DiLink5AssistOffStatus status, File statusFile, DiLink5AssistOffPlan plan,
            DiLink5DmsSettingsClient.Delivery delivery, String mismatch, String failureDetail) {
        DiLink5DmsSettingsClient.Result result = mismatch != null
                ? new DiLink5DmsSettingsClient.Result(DiLink5DmsSettingsClient.Outcome.FAILED,
                        "not confirmed; readback " + mismatch)
                : delivery.finalResult(failureDetail);
        boolean sent = result.outcome == DiLink5DmsSettingsClient.Outcome.REQUEST_SENT;
        status.update(Control.DMS, sent ? State.REQUEST_SENT : State.FAILED, plan.attempts(),
                System.currentTimeMillis(), UNAVAILABLE, UNAVAILABLE, result.detail);
        if (sent) {
            logger.warn("DI5 assist-off dms: after " + plan.attempts() + " attempt(s): "
                    + result.detail + " (no full readback)");
        } else {
            logger.warn("DI5 assist-off dms: giving up after " + plan.attempts()
                    + " attempt(s): " + result.detail);
        }
        publish(statusFile, status);
    }

    /** Motion ended the run during DMS: what earlier attempts sent is reported, not "skipped". */
    private static void dmsStopped(DiLink5AssistOffStatus status, File statusFile,
            DiLink5AssistOffPlan plan, DiLink5DmsSettingsClient.Delivery delivery,
            String mismatch) {
        if (delivery.anyAcknowledged() || mismatch != null) {
            finishDms(status, statusFile, plan, delivery, mismatch,
                    "not confirmed; " + status.skipReason());
        }
    }

    // ── Re-apply watch ─────────────────────────────────────────────────────

    /** How long after the pass the verified controls are kept off. */
    static final long WATCH_MAX_MS = 5L * 60_000L;
    /** Re-read of the SDK controls; DMS reports through its callback in between. */
    static final long WATCH_RECHECK_MS = 60_000L;
    /** Re-applies per control per ignition, so a driver who turns one back on isn't fought. */
    static final int MAX_REAPPLY = 3;
    /** Wait after a control's first re-apply, doubled after each further one. */
    static final long REAPPLY_BACKOFF_MS = 15_000L;
    /** Safety controls (ELKA, lane keep, CPD) turned back on stay on: only these are re-applied. */
    private static final EnumSet<Control> WATCHED =
            EnumSet.of(Control.DMS, Control.SLW, Control.CHIME);

    /**
     * Keeps the {@link #WATCHED} controls the pass verified off for {@link #WATCH_MAX_MS}: a DMS
     * callback reporting a switch the owner keeps off as on, or SLW / chime reading on at the
     * re-check, runs that control's pass again (live opt-in, motion gate and readback as above), at
     * most {@link #MAX_REAPPLY} times with a backoff. A moving car ends the watch, unless the
     * while-driving opt-in is in force.
     */
    private static void watch(Context context, BydDataCollector collector, Eligibility e,
            DiLink5DmsSettingsClient.Session dms, long cycle, DiLink5AssistOffStatus status,
            File statusFile) throws InterruptedException {
        EnumSet<Control> watched = EnumSet.noneOf(Control.class);
        for (Control control : WATCHED) {
            if (keptOff(status, control) && (control != Control.DMS || dms != null)) {
                watched.add(control);
            }
        }
        if (watched.isEmpty()) return;
        int[] reapplied = new int[Control.values().length];
        long[] notBefore = new long[Control.values().length];
        EnumSet<Control> backOn = EnumSet.noneOf(Control.class);   // seen on, not re-applied since
        long start = SystemClock.elapsedRealtime();
        long recheckAt = start + WATCH_RECHECK_MS;
        long seen = dms != null ? dms.changes() : 0L;
        status.watch("watching " + keys(watched));
        publish(statusFile, status);
        logger.info("DI5 assist-off: watching " + keys(watched) + " for "
                + (WATCH_MAX_MS / 60_000L) + " min");
        String ended = "watch over after " + (WATCH_MAX_MS / 60_000L) + " min";
        try {
            watching:
            while (SystemClock.elapsedRealtime() - start < WATCH_MAX_MS) {
                long wait = Math.min(recheckAt, start + WATCH_MAX_MS) - SystemClock.elapsedRealtime();
                if (wait > 0L) {
                    if (watched.contains(Control.DMS) && dms.usable()) {
                        seen = dms.awaitChange(seen, wait);
                    } else {
                        Thread.sleep(wait);
                    }
                }
                if (!stillCurrent(collector, cycle)) {
                    ended = "superseded";
                    break;
                }
                boolean recheck = SystemClock.elapsedRealtime() >= recheckAt;
                if (recheck) {
                    recheckAt += WATCH_RECHECK_MS;
                    if (watched.contains(Control.DMS)) dms.refresh(DMS_BIND_TIMEOUT_MS);
                }
                for (Control control : watched) {
                    if (control != Control.DMS && !recheck) continue;
                    boolean on = control == Control.DMS ? dms.unwanted(e.dmsMode())
                            : readsOn(context, collector.diLink5DiPilotDeviceForAssistOff(), control);
                    if (on) backOn.add(control); else backOn.remove(control);
                }
                EnumSet<Control> due = EnumSet.noneOf(Control.class);
                EnumSet<Control> capped = EnumSet.noneOf(Control.class);
                for (Control control : backOn) {
                    int i = control.ordinal();
                    if (reapplied[i] >= MAX_REAPPLY) {
                        capped.add(control);
                    } else if (SystemClock.elapsedRealtime() >= notBefore[i]) {
                        due.add(control);
                    }
                }
                for (Control control : capped) {
                    notReapplied(status, control, "limit of " + MAX_REAPPLY + " re-applies reached");
                    watched.remove(control);
                    backOn.remove(control);
                    publish(statusFile, status);
                }
                if (!recheck && due.isEmpty()) continue;
                DiLink5AssistOffStationaryReader.Reading reading =
                        resolveMotionEvidence(context, collector);
                Motion motion = DiLink5AssistOffPlan.motion(reading.speedKmh, reading.gearMode);
                if (DiLink5AssistOffPlan.motionEndsRun(motion, e.whileDriving())) {
                    ended = DiLink5AssistOffPlan.describeMotion(reading.speedKmh, reading.gearMode);
                    break;
                }
                for (Control control : due) {
                    int i = control.ordinal();
                    reapplied[i]++;
                    logger.info("DI5 assist-off " + control.key() + ": back on, applying again ("
                            + reapplied[i] + "/" + MAX_REAPPLY + ")");
                    boolean keepGoing = control == Control.DMS
                            ? applyDms(collector, e, dms, cycle, status, statusFile)
                            : applySdkControl(collector, e,
                                    collector.diLink5DiPilotDeviceForAssistOff(), control, cycle,
                                    status, statusFile);
                    // The backoff counts from the end of the re-apply.
                    notBefore[i] = SystemClock.elapsedRealtime()
                            + (REAPPLY_BACKOFF_MS << (reapplied[i] - 1));
                    if (!keepGoing) {
                        ended = status.skipReason();
                        break watching;
                    }
                    DiLink5AssistOffStatus.ControlStatus cs = status.control(control);
                    cs.detail = "turned back on (" + reapplied[i] + "/" + MAX_REAPPLY + "); "
                            + cs.detail;
                    if (keptOff(status, control)) backOn.remove(control);
                    if (status.stateOf(control) == State.DISABLED) {
                        watched.remove(control);
                        backOn.remove(control);
                    }
                    publish(statusFile, status);
                }
                if (dms != null) seen = dms.changes();
            }
        } catch (InterruptedException interrupted) {
            ended = "interrupted (ACC OFF)";
            throw interrupted;
        } catch (RuntimeException failure) {
            ended = "error: " + failure.getClass().getSimpleName();
            throw failure;
        } finally {
            for (Control control : backOn) notReapplied(status, control, ended);
            status.watch("ended: " + ended);
            publish(statusFile, status);
            logger.info("DI5 assist-off: watch ended: " + ended);
        }
    }

    /** Watched after the pass: verified, or an SLW off request sent without a clean readback. */
    private static boolean keptOff(DiLink5AssistOffStatus status, Control control) {
        State state = status.stateOf(control);
        return state == State.VERIFIED || (control == Control.SLW && state == State.REQUEST_SENT);
    }

    /** A watched control seen back on and left on is no longer reported verified. */
    private static void notReapplied(DiLink5AssistOffStatus status, Control control, String reason) {
        if (!keptOff(status, control)) return;
        DiLink5AssistOffStatus.ControlStatus cs = status.control(control);
        status.update(control, State.SKIPPED, cs.attempts, cs.lastAttemptAtMs, cs.before, cs.after,
                "back on; not re-applied (" + reason + ")");
        logger.info("DI5 assist-off " + control.key() + ": back on; not re-applied (" + reason + ")");
    }

    /** A clean ON read of an SDK control on a ready adapter, never an unready 0. */
    private static boolean readsOn(Context context, Object dp, Control control) {
        DiLink5AssistOffControls.Spec spec = DiLink5AssistOffControls.spec(control);
        return spec != null && dp != null
                && DiLink5AssistOffControls.isSealion7ReadinessRead(
                        readInt(dp, DiLink5AssistOffControls.CPD.getter))
                && BydDeviceHelper.isDiLink5AdapterReady(context, dp, ASSIST_ADAPTER_GETTER)
                && DiLink5AssistOffControls.isOn(control, readProfileState(dp, spec, null));
    }

    private static String keys(EnumSet<Control> controls) {
        StringBuilder sb = new StringBuilder();
        for (Control c : controls) sb.append(sb.length() > 0 ? "," : "").append(c.key());
        return sb.toString();
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    /** The run still belongs to the current ignition cycle: same generation, ACC on, not interrupted. */
    private static boolean cycleCurrent(BydDataCollector collector, long cycle) {
        return !DiLink5AssistOffPlan.cycleAborted(cycle, cycleGeneration.get(), collector.isAccOn())
                && !Thread.currentThread().isInterrupted();
    }

    /**
     * {@link #cycleCurrent} AND this process is still the active DiLink 5 producer with the DiPilot
     * device reachable ({@code diLink5DiPilotDeviceForAssistOff()} is null the moment the producer
     * stops, e.g. on a mode change), so a live mode change mid-run ends the remaining attempts of
     * the SDK controls and of DMS alike. Used after readiness; the readiness loop fetches the device
     * itself and tolerates its absence until the deadline.
     */
    private static boolean stillCurrent(BydDataCollector collector, long cycle) {
        return cycleCurrent(collector, cycle)
                && collector.diLink5DiPilotDeviceForAssistOff() != null;
    }

    /**
     * Motion gate run immediately before every write, with the strict rule of
     * {@link DiLink5AssistOffPlan#motion}: moving OR no positive evidence ends the run (status
     * written), and nothing else is written this cycle. With the while-driving opt-in in force
     * ({@link Eligibility#whileDriving()}, re-read here) the write goes ahead and is logged.
     */
    private static boolean motionAllowsWrite(
            BydDataCollector collector, Eligibility e, DiLink5AssistOffStatus status,
            File statusFile, String where) {
        DiLink5AssistOffStationaryReader.Reading reading =
                resolveMotionEvidence(collector.getRuntimeContext(), collector);
        double speed = reading.speedKmh;
        int gear = reading.gearMode;
        Motion motion = DiLink5AssistOffPlan.motion(speed, gear);
        if (motion == Motion.STATIONARY) return true;
        String evidence = DiLink5AssistOffPlan.describeMotion(speed, gear);
        if (DiLink5AssistOffPlan.motionAllowsWrite(motion, e.whileDriving())) {
            logger.info("DI5 assist-off: " + where + " while " + evidence + " (while-driving opt-in)");
            return true;
        }
        endRun(status, statusFile, evidence + " at " + where + "; no further writes this cycle");
        return false;
    }

    private static DiLink5AssistOffStationaryReader.Reading resolveMotionEvidence(
            Context context, BydDataCollector collector) {
        Context appContext = context != null ? context : collector.getRuntimeContext();
        return DiLink5AssistOffStationaryReader.resolve(
                appContext, currentSpeedKmh(collector), currentGearMode(collector));
    }

    /** Snapshot speed; NaN when unknown (no snapshot, cleared driving fields, non-finite). */
    private static double currentSpeedKmh(BydDataCollector collector) {
        try {
            BydVehicleData data = collector.getData();
            if (data == null || !Double.isFinite(data.speedKmh)) return Double.NaN;
            return data.speedKmh;
        } catch (Throwable ignored) {
            return Double.NaN;
        }
    }

    /**
     * Snapshot gear ({@code BydVehicleData.gearMode}, the source-observed raw gearbox enum the DI5
     * fast-dynamics poll and {@code collectGearbox} fill; cleared to UNAVAILABLE at ACC OFF, so a
     * known value is from this ignition cycle). UNAVAILABLE when unknown. Deliberately NOT
     * {@code GearMonitor.getCurrentGear()}, whose cold default is P.
     */
    private static int currentGearMode(BydDataCollector collector) {
        try {
            BydVehicleData data = collector.getData();
            if (data == null || !DiLink5AssistOffPlan.isKnownGear(data.gearMode)) {
                return BydVehicleData.UNAVAILABLE;
            }
            return data.gearMode;
        } catch (Throwable ignored) {
            return BydVehicleData.UNAVAILABLE;
        }
    }

    private static void endRun(DiLink5AssistOffStatus status, File statusFile, String reason) {
        status.skip(reason);
        logger.warn("DI5 assist-off: skipped: " + reason);
        publish(statusFile, status);
    }

    private static void logAttempt(
            Control control, int attempt, int writeValue, int before, int after,
            boolean verified, String detail) {
        logger.info("DI5 assist-off " + control.key() + ": attempt " + attempt
                + " write=" + writeValue + " before=" + describe(before) + " after="
                + describe(after) + " verified=" + verified
                + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
    }

    private static String describe(int read) {
        return read == UNAVAILABLE ? "n/a" : Integer.toString(read);
    }

    /** Both SLW frames matter. During startup a disconnected adapter can report zero. */
    static Boolean readParkedSlw(Context context, BydDataCollector collector) {
        Object dp = collector.diLink5DiPilotDeviceForAssistOff();
        if (dp == null || !BydDeviceHelper.isDiLink5AdapterReady(context, dp, ASSIST_ADAPTER_GETTER)) {
            return null;
        }
        int state = readControlState(dp, DiLink5AssistOffControls.SLW);
        if (state == 1) return true;
        if (state == 0 && DiLink5AssistOffControls.isReadinessRead(
                readInt(dp, DiLink5AssistOffControls.CPD.getter))) return false;
        return null;
    }

    private static int readControlState(Object dp, DiLink5AssistOffControls.Spec spec) {
        if (spec.fallbackGetter != null) {
            return DiLink5AssistOffControls.combineBinaryRead(
                    readInt(dp, spec.getter), readInt(dp, spec.fallbackGetter));
        }
        return readInt(dp, spec.getter);
    }

    /**
     * Sealion 7 profile read: ELKA on its two buses, SLW on its two frames ({@code frames}, when
     * given, receives the raw 2B4 and 2D5 reads). Parked: above.
     */
    private static int readProfileState(Object dp, DiLink5AssistOffControls.Spec spec,
            int[] frames) {
        if (spec == DiLink5AssistOffControls.ELKA) {
            return DiLink5AssistOffControls.combineElkaRead(readInt(dp, spec.getter),
                    readInt(dp, spec.fallbackGetter),
                    BydDataCollector.getInstance().hasDiLink5CanMessage(143));
        }
        if (spec == DiLink5AssistOffControls.SLW) {
            int bus2b4 = readInt(dp, spec.getter);
            int bus2d5 = readInt(dp, spec.fallbackGetter);
            if (frames != null) {
                frames[0] = bus2b4;
                frames[1] = bus2d5;
            }
            return DiLink5AssistOffControls.combineSlwRead(bus2b4, bus2d5,
                    () -> BydDataCollector.getInstance().diLink5CanMessage(141));
        }
        return readControlState(dp, spec);
    }

    /** SLW raw frames, first read of the pass -> newest, for the outcome line and status. */
    private static String slwFrames(String first, int[] frames) {
        if (frames == null) return "";
        Boolean has2d5 = BydDataCollector.getInstance().diLink5CanMessage(141);
        return "; 2B4/2D5 " + first + " -> " + describeFrames(frames) + ", 0x2D5 frame "
                + (has2d5 == null ? "unknown" : has2d5 ? "yes" : "no");
    }

    private static String describeFrames(int[] frames) {
        return frames == null ? "" : describe(frames[0]) + "/" + describe(frames[1]);
    }

    private static int readInt(Object device, String getter) {
        Object value = BydDeviceHelper.callGetter(device, getter);
        return value instanceof Number ? ((Number) value).intValue() : UNAVAILABLE;
    }

    /** DiPilot setters answer a non-negative code when accepted; null/negative is a refusal. */
    private static boolean writeInt(Object device, String setter, int value) {
        Object rc = BydDeviceHelper.callMethod(device, setter, value);
        return rc instanceof Number && ((Number) rc).intValue() >= 0;
    }

    private static File resolveStatusFile(Context context) {
        try {
            File dir = context.getExternalFilesDir(null);
            File file = DiLink5AssistOffStatus.statusFile(dir);
            if (file == null && !statusDirWarned) {
                statusDirWarned = true;
                logger.warn("DI5 assist-off: no external files dir; status not published");
            }
            return file;
        } catch (Throwable failure) {
            return null;
        }
    }

    private static void publish(File statusFile, DiLink5AssistOffStatus status) {
        if (statusFile == null) return;
        try {
            DiLink5AssistOffStatus.write(statusFile, status.toJson());
        } catch (Throwable ignored) {
            // Diagnostic only.
        }
    }
}

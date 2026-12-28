package com.overdrive.app.rails.host;

import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.RailsContract;
import com.overdrive.rails.RailsServer;
import com.overdrive.rails.VehicleCommand;

import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.overdrive.rails.VehicleSnapshot.NO;
import static com.overdrive.rails.VehicleSnapshot.UNKNOWN;
import static com.overdrive.rails.VehicleSnapshot.YES;

/**
 * Runs the launcher's vehicle commands through the app's own vehicle-control paths (VehicleControlApiHandler, and so
 * VehicleCommandRouter with its driving gates and the car's own confirmations). Each command reports REQUESTED at
 * once, then CONFIRMED once the car's state reads back as requested (or the path confirmed it with the car, or there is
 * no state to read), else REVERTED with a reason.
 *
 * <p>Never refuses a tap as busy. Commands are kept per control (one seat's heat, the airflow, a zone's temperature):
 * a newer request for a control still waiting to be sent replaces it (the latest wins; relative steps add up), and
 * one sent while an earlier one for the same control waits for its read-back takes over (the car is now driven to the
 * newer target). A relative step waits for that read-back instead, as the car adds it to the value it reads at the
 * time. Every request folded into another hears that one's outcome, so a client shows the result of what it last
 * asked for. Different controls are sent back to back, one path call at a time, and their read-backs are watched
 * together on the same thread, so a seat command never waits behind another control's six-second read-back.
 *
 * <p>Extension point: {@link #route} maps a command type to its request and read-back. The full climate controls
 * (VehicleCommand 100..118) go to the same climate, seat and vent actions as the app's vehicle controls, and read back
 * through the live HAL reads vehicle control uses ({@link DaemonVehicle#readback(VehicleCommand, JSONObject)}).
 * Fan-only and max cooling have no verified read-back on these cars, nor DiLink 5's recirculation, defrost, Auto, Sync
 * and purification ({@link Vehicle#unreadable}): the path's acceptance confirms them.
 * The screen's rotation runs the vehicle-control catalog's {@code infotainment_rotation} in this process with a
 * "toggle" ({@link #CATALOG}), as key mapping and automations do: the toggle turns from where the screen stands
 * ({@code ScreenOrientation}), else from the catalog's command cache, and the turn is confirmed when the screen reads
 * the other way within {@link #ROTATE_READBACK_MS} (accepted only, where it can't be read). A setter that fails, or no
 * route, marks the screen as one that doesn't turn ({@code RotateSupport}), for the bar's key. The driver's seat memory
 * (recall and save, VehicleCommand 13 and 14) goes to the Vehicle screen's own seat path with nothing to read back
 * (the car reports no memory position): the path's acceptance is the answer, and a request it held back on purpose
 * ({@code "reason"}: the seat moving, a recall just sent, the car off) says why ({@link #holdReason}).
 * The light switches (VehicleCommand 15..17, the bar's Lights panel) run the router's own light commands in this process
 * ({@link #LIGHTS}), so switching them off keeps its driving gate; the switch itself reads back.
 */
final class RailsCommandRunner {
    private static final long POLL_MS = 300L;

    /** The vehicle side of a command; the daemon's is {@link DaemonVehicle}. */
    interface Vehicle {
        /** Runs {@code route}; returns the vehicle-control path's JSON reply. */
        JSONObject execute(Route route) throws Exception;

        /** YES when the car reads as {@code command} asked, NO when it reads otherwise, UNKNOWN when unreadable. */
        int readback(VehicleCommand command);

        /**
         * As {@link #readback(VehicleCommand)}, with the path's reply: a relative step (fan or temperature) only
         * learns its target from it ("fanLevel", "setpoint").
         */
        default int readback(VehicleCommand command, JSONObject reply) {
            return readback(command);
        }

        /** True while {@code gate} (a StepUpGate action) would need a Face ID or fingerprint confirmation. */
        boolean stepUpBlocks(String gate);

        /**
         * True when this car never reads {@code command}'s state back: its acceptance is the answer at once, rather than
         * after a read-back window that can only run out.
         */
        default boolean unreadable(VehicleCommand command) {
            return false;
        }
    }

    /** Where a command goes and how it is confirmed. */
    static final class Route {
        final String path;
        final String body;
        /** StepUpGate action, or null. */
        final String gate;
        /** Read the state back for this long after the path accepted it; 0: nothing to read. */
        final long readbackMs;
        /** The path itself confirms with the car's read-back (its reply says confirmation=local). */
        final boolean carConfirms;

        Route(String path, String body, String gate, long readbackMs, boolean carConfirms) {
            this.path = path;
            this.body = body;
            this.gate = gate;
            this.readbackMs = readbackMs;
            this.carConfirms = carConfirms;
        }
    }

    interface Results {
        void send(RailsServer.Client client, CommandResult result);
    }

    /** One client's request; it hears the outcome of the job it ended up in. */
    private static final class Rider {
        final RailsServer.Client client;
        final VehicleCommand command;

        Rider(RailsServer.Client client, VehicleCommand command) {
            this.client = client;
            this.command = command;
        }
    }

    /** What one control is asked to do: waiting to be sent, then (sent) waiting for its read-back. */
    private static final class Job {
        final int control;
        VehicleCommand command;
        Route route;
        final ArrayList<Rider> riders = new ArrayList<>(2);
        /** When it was sent (elapsedRealtime), for the logs. */
        long started;
        // Sent and watched: the path's reply, until when to read back, and whether the car ever answered.
        JSONObject reply;
        long deadline;
        boolean readable;

        Job(int control, VehicleCommand command, Route route) {
            this.control = control;
            this.command = command;
            this.route = route;
        }
    }

    private final Vehicle vehicle;
    private final Results results;
    private final Runnable onDone;
    private final DaemonLogger log;
    private final ThreadPoolExecutor executor;
    private final Object lock = new Object();
    // Under lock: the jobs waiting to be sent (in order, at most one per control), the one being sent, the sent ones
    // whose read-back is watched (at most one per control), and whether the drain runs.
    private final ArrayDeque<Job> pending = new ArrayDeque<>();
    private Job sending;
    private final ArrayList<Job> watched = new ArrayList<>();
    private boolean draining;

    RailsCommandRunner(Vehicle vehicle, Results results, Runnable onDone, DaemonLogger log) {
        this.vehicle = vehicle;
        this.results = results;
        this.onDone = onDone;
        this.log = log;
        executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "RailsCommand");
                    t.setDaemon(true);
                    return t;
                });
        executor.allowCoreThreadTimeOut(true);
    }

    /** True while a command is queued, being sent or waiting for its read-back. */
    boolean busy() {
        synchronized (lock) {
            return !pending.isEmpty() || sending != null || !watched.isEmpty();
        }
    }

    /** Validates and queues {@code command}; returns a RailsContract.STATUS_* code (never busy). Binder thread. */
    int submit(RailsServer.Client client, VehicleCommand command) {
        Route route;
        try {
            route = route(command);
        } catch (IllegalArgumentException invalid) {
            return RailsContract.STATUS_INVALID;
        }
        if (route == null) return RailsContract.STATUS_UNSUPPORTED;
        // A feature may refuse a vehicle command from the car for now (the phone is never asked).
        String name = VehicleCommand.typeName(command.type);
        if (!com.overdrive.app.policy.OnCarPolicy.allows(com.overdrive.app.policy.OnCarPolicy.RAILS, name)) {
            log.info("Command " + name + " #" + command.requestId + " refused by the on-car policy");
            return RailsContract.STATUS_REFUSED;
        }
        int control = controlOf(command);
        // REQUESTED as soon as core takes it; it reaches the client before the outcome, which the command thread
        // sends after this.
        results.send(client, CommandResult.of(command, CommandResult.PHASE_REQUESTED, CommandResult.REASON_OK,
                "requested"));
        Rider rider = new Rider(client, command);
        Job cancelled = null;
        synchronized (lock) {
            Job p = pendingFor(control);
            if (p == null) {
                Job j = new Job(control, command, route);
                j.riders.add(rider);
                pending.addLast(j);
            } else {
                p.riders.add(rider);
                VehicleCommand merged = merge(p.command, command);
                if (merged == null) {
                    // Steps that cancel out: nothing left to send.
                    pending.remove(p);
                    cancelled = p;
                } else {
                    Route r = merged == command ? route : routeOrNull(merged);
                    if (r == null) {
                        merged = command;
                        r = route;
                    }
                    p.command = merged;
                    p.route = r;
                }
            }
            if (!draining && cancelled == null) {
                draining = true;
                try {
                    executor.execute(this::drain);
                } catch (RuntimeException rejected) {
                    draining = false;
                    cancelled = pending.isEmpty() ? null : pending.pollLast();
                }
            }
            lock.notifyAll();
        }
        if (cancelled != null) {
            boolean stopping = executor.isShutdown();
            end(cancelled, stopping ? CommandResult.PHASE_REVERTED : CommandResult.PHASE_CONFIRMED,
                    stopping ? CommandResult.REASON_LOST : CommandResult.REASON_OK,
                    stopping ? "core is stopping" : "no change left to send", CommandResult.EVIDENCE_ACCEPTED,
                    SystemClock.elapsedRealtime());
        }
        return RailsContract.STATUS_OK;
    }

    void shutdown() {
        executor.shutdownNow();
    }

    /** The command thread: sends what waits, in order, and watches the read-backs between sends. */
    private void drain() {
        try {
            while (true) {
                Job next;
                synchronized (lock) {
                    next = takeReady(true);
                    if (next != null) {
                        sending = next;
                    } else if (pending.isEmpty() && watched.isEmpty()) {
                        draining = false;
                        return;
                    }
                }
                if (next != null) {
                    try {
                        send(next);
                    } finally {
                        synchronized (lock) {
                            sending = null;
                        }
                    }
                    continue;
                }
                pollWatched();
                synchronized (lock) {
                    // (A step held for a read-back always has a watched job: this wait ends.)
                    if (takeReady(false) == null && !watched.isEmpty()) lock.wait(POLL_MS);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            ArrayList<Job> left = new ArrayList<>();
            synchronized (lock) {
                left.addAll(pending);
                pending.clear();
                left.addAll(watched);
                watched.clear();
                if (sending != null) left.add(sending);
                sending = null;
                draining = false;
            }
            for (Job j : left) {
                end(j, CommandResult.PHASE_REVERTED, CommandResult.REASON_LOST, "core is stopping",
                        CommandResult.EVIDENCE_NONE, j.started > 0 ? j.started : SystemClock.elapsedRealtime());
            }
        }
    }

    /** Sends one job; ends it, or leaves it watched for its read-back. */
    private void send(Job job) throws InterruptedException {
        job.started = SystemClock.elapsedRealtime();
        // An earlier request for this control still waiting for its read-back: this one takes over, and its riders
        // hear this outcome.
        synchronized (lock) {
            for (int i = watched.size() - 1; i >= 0; i--) {
                Job w = watched.get(i);
                if (w.control != job.control) continue;
                watched.remove(i);
                job.riders.addAll(0, w.riders);
                log.info("Command " + VehicleCommand.typeName(w.command.type) + " #" + w.command.requestId
                        + " superseded by #" + job.command.requestId + " before its read-back");
            }
        }
        Route route = job.route;
        try {
            if (route.gate != null && vehicle.stepUpBlocks(route.gate)) {
                end(job, CommandResult.PHASE_REVERTED, CommandResult.REASON_STEP_UP,
                        "needs Face ID or fingerprint while remote screen control is active",
                        CommandResult.EVIDENCE_NONE, job.started);
                return;
            }
            JSONObject reply = vehicle.execute(route);
            boolean ok = reply.optBoolean("success", reply.optBoolean("ok", false));
            String outcome = reply.optString("outcome", "");
            String message = reply.optString("message", reply.optString("error", ""));
            if (!ok) {
                String error = reply.optString("error", "");
                String hold = reply.optString("reason", "");
                int held = holdReason(hold);
                int reason = error.startsWith("step_up_") ? CommandResult.REASON_STEP_UP
                        : held >= 0 ? held
                        : "blocked_driving".equals(outcome) ? CommandResult.REASON_BLOCKED
                        : "not_supported".equals(outcome) ? CommandResult.REASON_UNSUPPORTED
                        : CommandResult.REASON_FAILED;
                String text = message.isEmpty() ? outcome : message;
                end(job, CommandResult.PHASE_REVERTED, reason, held >= 0 ? text + " (" + hold + ")" : text,
                        CommandResult.EVIDENCE_NONE, job.started);
                return;
            }
            if (route.carConfirms && "local".equals(reply.optString("confirmation"))) {
                end(job, CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, "confirmed by the car",
                        CommandResult.EVIDENCE_CAR, job.started);
                return;
            }
            if (route.readbackMs <= 0 || vehicle.unreadable(job.command)) {
                end(job, CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, "accepted by the car",
                        CommandResult.EVIDENCE_ACCEPTED, job.started);
                return;
            }
            job.reply = reply;
            job.deadline = SystemClock.elapsedRealtime() + route.readbackMs;
            // A first look at once: a quick car confirms before the next send.
            if (!check(job)) {
                synchronized (lock) {
                    watched.add(job);
                }
            }
        } catch (InterruptedException stopped) {
            end(job, CommandResult.PHASE_REVERTED, CommandResult.REASON_LOST, "core is stopping",
                    CommandResult.EVIDENCE_NONE, job.started);
            throw stopped;
        } catch (Throwable failure) {
            end(job, CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED,
                    failure.getClass().getSimpleName() + (failure.getMessage() != null ? ": " + failure.getMessage() : ""),
                    CommandResult.EVIDENCE_NONE, job.started);
        }
    }

    /** One read-back pass over the watched jobs. */
    private void pollWatched() {
        Job[] list;
        synchronized (lock) {
            list = watched.toArray(new Job[0]);
        }
        for (Job j : list) {
            synchronized (lock) {
                // Taken over by a newer send meanwhile.
                if (!watched.contains(j)) continue;
            }
            if (check(j)) {
                synchronized (lock) {
                    watched.remove(j);
                }
            }
        }
    }

    /** Reads {@code j} back once; true when it ended (confirmed, or out of time). */
    private boolean check(Job j) {
        int r;
        try {
            r = vehicle.readback(j.command, j.reply);
        } catch (Throwable unreadable) {
            r = UNKNOWN;
        }
        if (r == YES) {
            end(j, CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, "read back",
                    CommandResult.EVIDENCE_READBACK, j.started);
            return true;
        }
        if (r == NO) j.readable = true;
        if (SystemClock.elapsedRealtime() < j.deadline) return false;
        if (j.readable) {
            end(j, CommandResult.PHASE_REVERTED, CommandResult.REASON_TIMEOUT,
                    "the car's state did not change within " + j.route.readbackMs / 1000 + " s",
                    CommandResult.EVIDENCE_NONE, j.started);
        } else {
            // Nothing to read on this car or in this state: the path's acceptance is all there is.
            end(j, CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK,
                    "accepted; the car's state is not readable here", CommandResult.EVIDENCE_ACCEPTED, j.started);
        }
        return true;
    }

    /** The job's outcome to every rider. */
    private void end(Job job, int phase, int reason, String text, int evidence, long started) {
        for (Rider rd : job.riders) {
            CommandResult r = CommandResult.of(rd.command, phase, reason, text);
            r.evidence = evidence;
            results.send(rd.client, r);
        }
        log.info("Command " + VehicleCommand.typeName(job.command.type) + " #" + job.command.requestId + ": "
                + CommandResult.phaseName(phase) + " (" + text + ") after " + (SystemClock.elapsedRealtime() - started)
                + " ms" + (job.riders.size() > 1 ? " for " + job.riders.size() + " requests" : ""));
        try {
            onDone.run();
        } catch (RuntimeException ignored) {
            // The refresh is a courtesy.
        }
    }

    private Job pendingFor(int control) {
        for (Job j : pending) if (j.control == control) return j;
        return null;
    }

    /**
     * The first waiting job that may be sent now (removed from the queue when {@code take}), or null. Under lock. A
     * relative step waits while its control's earlier job waits for its read-back: the car adds a step to the value it
     * reads, so sent sooner it would land on the old value and the earlier step would be lost.
     */
    private Job takeReady(boolean take) {
        for (java.util.Iterator<Job> it = pending.iterator(); it.hasNext(); ) {
            Job j = it.next();
            if (relative(j.command) && watchedFor(j.control)) continue;
            if (take) it.remove();
            return j;
        }
        return null;
    }

    /** A watched job on {@code control}, or (temperatures) on any zone: a "both" set moves the driver's dial too. */
    private boolean watchedFor(int control) {
        for (Job w : watched) if (w.control == control || (temperature(w.control) && temperature(control))) return true;
        return false;
    }

    private static boolean temperature(int control) {
        return control >= 20 && control <= 22;
    }

    private static boolean relative(VehicleCommand c) {
        return c.type == VehicleCommand.CLIMATE_STEP_TEMP || c.type == VehicleCommand.CLIMATE_STEP_FAN;
    }

    /**
     * What one control is: a command type and the seat, zone or side it acts on. Requests for one control replace
     * each other; requests for different controls run one after the other.
     */
    static int controlOf(VehicleCommand c) {
        switch (c.type) {
            case VehicleCommand.LOCK:
            case VehicleCommand.UNLOCK:
                return 1;
            case VehicleCommand.TRUNK_OPEN:
            case VehicleCommand.TRUNK_CLOSE:
                return 2;
            case VehicleCommand.WINDOWS_CLOSE:
            case VehicleCommand.WINDOWS_VENT:
                return 3;
            case VehicleCommand.FLASH_LIGHTS:
            case VehicleCommand.FIND_CAR:
                return 4;
            case VehicleCommand.CLIMATE_ON:
            case VehicleCommand.CLIMATE_OFF:
                return 10;
            case VehicleCommand.CLIMATE_SET_TEMP:
            case VehicleCommand.CLIMATE_STEP_TEMP:
                return 20 + Math.max(0, Math.min(2, c.intArg));
            case VehicleCommand.CLIMATE_SET_FAN:
            case VehicleCommand.CLIMATE_STEP_FAN:
                return 30;
            case VehicleCommand.CLIMATE_SET_DEFROST:
                return 40 + (c.intArg == 1 ? 1 : 0);
            case VehicleCommand.SEAT_SET_HEAT:
                return 50 + (c.intArg == 1 ? 1 : 0);
            case VehicleCommand.SEAT_SET_VENT:
                return 60 + (c.intArg == 1 ? 1 : 0);
            case VehicleCommand.SEAT_MEMORY_RECALL:
            case VehicleCommand.SEAT_MEMORY_SAVE:
                // One seat memory: a recall and a save of either position are one request at a time.
                return 70;
            // climate-vents: each side's vent mode, and each vent's direction
            case VehicleCommand.CLIMATE_SET_AIR_VENT_MODE:
                return 80 + (c.intArg == 1 ? 1 : 0);
            case VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION:
                return 90 + Math.max(0, Math.min(3, c.intArg));
            default:
                // AUTO, SYNC, fan-only (A/C), max cooling, purify, recirculation, airflow, steering heat, the rear A/C's
                // power, fan and lock: one each.
                return 1000 + c.type;
        }
    }

    /**
     * {@code newer} folded into {@code older} for the same control: relative steps add up (a step after a set moves
     * the set's target), anything else is simply the newer request. Null when the steps cancel out.
     */
    static VehicleCommand merge(VehicleCommand older, VehicleCommand newer) {
        if (newer.type == VehicleCommand.CLIMATE_STEP_TEMP) {
            if (older.type == VehicleCommand.CLIMATE_STEP_TEMP && !Float.isNaN(older.floatArg)
                    && !Float.isNaN(newer.floatArg)) {
                // climate-parity: steps add up in the car's own notches ([tempNotches]): a Fahrenheit car's notch is
                // 5/9 °C, and two of them added in °C (1.11) went to the car as one notch, so held or quick taps were lost
                int sum = notchesOf(older.floatArg) + notchesOf(newer.floatArg);
                if (sum == 0) return null;
                VehicleCommand m = copy(newer);
                m.floatArg = sum;
                return m;
            }
            if (older.type == VehicleCommand.CLIMATE_SET_TEMP && !Float.isNaN(older.floatArg)
                    && !Float.isNaN(newer.floatArg)) {
                VehicleCommand m = copy(older);
                m.requestId = newer.requestId;
                m.floatArg = Math.max(BydDataCollector.AC_SETPOINT_MIN_C,
                        Math.min(BydDataCollector.AC_SETPOINT_MAX_C, older.floatArg + newer.floatArg));
                return m;
            }
        } else if (newer.type == VehicleCommand.CLIMATE_STEP_FAN) {
            if (older.type == VehicleCommand.CLIMATE_STEP_FAN) {
                int sum = older.intArg + newer.intArg;
                if (sum == 0) return null;
                VehicleCommand m = copy(newer);
                m.intArg = sum;
                return m;
            }
            if (older.type == VehicleCommand.CLIMATE_SET_FAN) {
                VehicleCommand m = copy(older);
                m.requestId = newer.requestId;
                m.intArg = Math.max(BydDataCollector.AC_FAN_LEVEL_MIN,
                        Math.min(BydDataCollector.AC_FAN_LEVEL_MAX, older.intArg + newer.intArg));
                return m;
            }
        }
        return newer;
    }

    private static VehicleCommand copy(VehicleCommand c) {
        VehicleCommand m = new VehicleCommand(c.type);
        m.requestId = c.requestId;
        m.intArg = c.intArg;
        m.intArg2 = c.intArg2;
        m.floatArg = c.floatArg;
        m.intArg3 = c.intArg3; // climate-vents
        return m;
    }

    private static Route routeOrNull(VehicleCommand c) {
        try {
            return route(c);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    /** The request for {@code c}, or null when this core does not know its type. Throws on bad arguments. */
    static Route route(VehicleCommand c) {
        switch (c.type) {
            case VehicleCommand.LOCK:
                return new Route("/api/vehicle/lock", "", null, 6_000L, true);
            case VehicleCommand.UNLOCK:
                return new Route("/api/vehicle/unlock", "", com.overdrive.app.server.StepUpGate.UNLOCK, 6_000L, true);
            case VehicleCommand.TRUNK_OPEN:
                return new Route("/api/vehicle/trunk", "{\"action\":\"open\"}",
                        com.overdrive.app.server.StepUpGate.TRUNK_OPEN, 15_000L, false);
            case VehicleCommand.TRUNK_CLOSE:
                return new Route("/api/vehicle/trunk", "{\"action\":\"close\"}", null, 25_000L, false);
            case VehicleCommand.WINDOWS_CLOSE:
                return new Route("/api/vehicle/window", "{\"area\":0,\"command\":2}", null, 20_000L, false);
            case VehicleCommand.WINDOWS_VENT:
                return new Route("/api/vehicle/window", "{\"action\":\"vent\"}", null, 20_000L, false);
            case VehicleCommand.FLASH_LIGHTS:
                return new Route("/api/vehicle/flash", "", null, 0L, false);
            case VehicleCommand.FIND_CAR:
                return new Route("/api/vehicle/find-car", "", null, 0L, false);
            case VehicleCommand.CLIMATE_ON: {
                float t = c.floatArg;
                if (!Float.isNaN(t) && (t < 15f || t > 33f)) throw new IllegalArgumentException("temp");
                // climate-parity: no temperature is the car's last settings, as BYD's own power key: "resume" switches
                // the climate on without writing a setpoint (power_on writes 22 °C first, so LO, HI or 26 came back 22)
                String body = Float.isNaN(t) ? "{\"action\":\"resume\"}"
                        : String.format(Locale.ROOT, "{\"action\":\"power_on\",\"temp\":%.1f}", t);
                return new Route("/api/vehicle/climate", body, null, 20_000L, false);
            }
            case VehicleCommand.CLIMATE_OFF:
                return new Route("/api/vehicle/climate", "{\"action\":\"power_off\"}", null, 20_000L, false);
            case VehicleCommand.CLIMATE_SET_TEMP: {
                float t = c.floatArg;
                if (Float.isNaN(t) || t < BydDataCollector.AC_SETPOINT_MIN_C || t > BydDataCollector.AC_SETPOINT_MAX_C
                        || c.intArg < 0 || c.intArg > 2) {
                    throw new IllegalArgumentException("zone/temp");
                }
                return new Route("/api/vehicle/climate", String.format(Locale.ROOT,
                        "{\"action\":\"set_temp\",\"zone\":%d,\"temp\":%.1f}", c.intArg, t), null, 6_000L, false);
            }
            case VehicleCommand.ROTATE_SCREEN:
                // The bar's Rotate screen key: the catalog's toggle, as key mapping's, confirmed when the screen turns.
                if (c.intArg != 0 || c.intArg2 != 0) throw new IllegalArgumentException("rotate");
                return new Route(ROTATION_ROUTE, TOGGLE, null, ROTATE_READBACK_MS, false);
            case VehicleCommand.SEAT_MEMORY_RECALL:
            case VehicleCommand.SEAT_MEMORY_SAVE: {
                // The bar's Seat memory key: the Vehicle screen's memory tiles' own request, so VehicleCommandRouter
                // keeps the driving gate and a car without seat memory out, and the collector its rules (one recall
                // at a time on a Sealion 7). No read-back: the car says nothing of a memory position.
                if (c.intArg != 1 && c.intArg != 2) throw new IllegalArgumentException("seat memory position");
                if (c.intArg2 != 0) throw new IllegalArgumentException("seat memory");
                return new Route("/api/vehicle/seat", String.format(Locale.ROOT, "{\"action\":\"%s\",\"position\":%d}",
                        c.type == VehicleCommand.SEAT_MEMORY_SAVE ? "save" : "position", c.intArg), null, 0L, false);
            }
            // lights: the head unit's own light switches, each read back from the switch
            case VehicleCommand.HEADLIGHTS:
                if (c.intArg < com.overdrive.rails.VehicleSnapshot.HEADLIGHTS_OFF
                        || c.intArg > com.overdrive.rails.VehicleSnapshot.HEADLIGHTS_DIPPED || c.intArg2 != 0) {
                    throw new IllegalArgumentException("headlights");
                }
                return new Route(LIGHTS + "headlights", String.valueOf(c.intArg), null, LIGHTS_READBACK_MS, false);
            case VehicleCommand.REAR_FOG_LAMP:
            case VehicleCommand.DAYTIME_LIGHTS:
                if (c.intArg != 0 && c.intArg != 1) throw new IllegalArgumentException("lamp");
                return new Route(LIGHTS + (c.type == VehicleCommand.REAR_FOG_LAMP ? "rear_fog" : "daytime"),
                        String.valueOf(c.intArg), null, LIGHTS_READBACK_MS, false);
            // ── The full climate controls (100..118): the climate, seat and vent actions the app's own vehicle controls
            // send, so VehicleCommandRouter keeps its driving gates, wake rules and the car's confirmations. ──
            case VehicleCommand.CLIMATE_SET_FAN: {
                if (c.intArg < BydDataCollector.AC_FAN_LEVEL_MIN || c.intArg > BydDataCollector.AC_FAN_LEVEL_MAX) {
                    throw new IllegalArgumentException("fan");
                }
                return climate("{\"action\":\"set_fan\",\"fan\":" + c.intArg + "}", READBACK_MS);
            }
            case VehicleCommand.CLIMATE_STEP_FAN: {
                int span = BydDataCollector.AC_FAN_LEVEL_MAX - BydDataCollector.AC_FAN_LEVEL_MIN;
                if (c.intArg == 0 || c.intArg < -span || c.intArg > span) throw new IllegalArgumentException("fan step");
                return climate("{\"action\":\"step_fan\",\"delta\":" + c.intArg + "}", READBACK_MS);
            }
            case VehicleCommand.CLIMATE_STEP_TEMP: {
                int delta = tempNotches(c.floatArg);
                if (c.intArg < 0 || c.intArg > 2) throw new IllegalArgumentException("zone");
                return climate(String.format(Locale.ROOT, "{\"action\":\"step_temp\",\"zone\":%d,\"delta\":%d}",
                        c.intArg, delta), READBACK_MS);
            }
            case VehicleCommand.CLIMATE_SET_AUTO:
                return climate(toggle("auto", c.intArg), READBACK_MS);
            case VehicleCommand.CLIMATE_SET_SYNC:
                return climate(toggle("sync", c.intArg), READBACK_MS);
            case VehicleCommand.CLIMATE_SET_FAN_ONLY:
                // No verified read-back of fan-only mode on these cars: the path's acceptance is the answer.
                return climate(toggle("fan_only", c.intArg), 0L);
            case VehicleCommand.CLIMATE_SET_RECIRC:
                return climate(toggle("recirculate", c.intArg), READBACK_MS);
            case VehicleCommand.CLIMATE_SET_DEFROST: {
                if (c.intArg != 0 && c.intArg != 1) throw new IllegalArgumentException("defrost side");
                return climate(toggle(c.intArg == 0 ? "defrost_front" : "defrost_rear", c.intArg2), READBACK_MS);
            }
            case VehicleCommand.CLIMATE_SET_AIRFLOW: {
                if (c.intArg < BydDataCollector.AC_WIND_MODE_MIN || c.intArg > BydDataCollector.AC_WIND_MODE_MAX) {
                    throw new IllegalArgumentException("airflow");
                }
                return climate("{\"action\":\"set_airflow\",\"mode\":" + c.intArg + "}", READBACK_MS);
            }
            case VehicleCommand.CLIMATE_SET_MAX_COOL:
                // climate-parity: read back where the car reports BYD's MAX (getAcMaxCoolingState), else accepted
                return climate(toggle("max_cool", c.intArg), READBACK_MS);
            case VehicleCommand.CLIMATE_SET_PURIFY:
                // BYD's Automatic purification setting, read back where the car reports it (DiLink 3/4)
                return climate(toggle("purify", c.intArg), READBACK_MS);
            case VehicleCommand.CLIMATE_SET_STEERING_HEAT:
                return climate(toggle("steering_heat", c.intArg), READBACK_MS);
            case VehicleCommand.SEAT_SET_HEAT:
            case VehicleCommand.SEAT_SET_VENT: {
                // The seat path takes levels 0..2 (off, low, high), as the car reports them, and 3 on a seat that
                // proved a third level (the seat route refuses a level above the seat's top).
                if (c.intArg != 0 && c.intArg != 1) throw new IllegalArgumentException("seat");
                if (c.intArg2 < 0 || c.intArg2 > SEAT_LEVEL_MAX) throw new IllegalArgumentException("seat level");
                String action = c.type == VehicleCommand.SEAT_SET_HEAT ? "heating" : "ventilation";
                return new Route("/api/vehicle/seat", String.format(Locale.ROOT,
                        "{\"action\":\"%s\",\"position\":%d,\"level\":%d}", action, c.intArg + 1, c.intArg2),
                        null, READBACK_MS, false);
            }
            // climate-vents: the front electric vents, as the climate page's vent_mode and vent_direction (the path
            // clamps a direction to the vent's reach and answers with the degrees it sent); read back from the car
            case VehicleCommand.CLIMATE_SET_AIR_VENT_MODE: {
                String side = c.intArg == 0 ? "driver" : c.intArg == 1 ? "passenger" : null;
                String mode = AirVents.modeName(c.intArg2);
                if (side == null || mode == null) throw new IllegalArgumentException("vent mode");
                return climate("{\"action\":\"vent_mode\",\"side\":\"" + side + "\",\"mode\":\"" + mode + "\"}",
                        READBACK_MS);
            }
            case VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION: {
                if (!com.overdrive.app.byd.AcVentControl.isValidVent(c.intArg)) throw new IllegalArgumentException("vent");
                int span = com.overdrive.rails.VehicleSnapshot.AIR_VENT_DEGREES;
                if (Math.abs(c.intArg2) > span || Math.abs(c.intArg3) > span) {
                    throw new IllegalArgumentException("vent direction");
                }
                return climate(String.format(Locale.ROOT, "{\"action\":\"vent_direction\",\"vent\":\"%s\",\"h\":%d,\"v\":%d}",
                        com.overdrive.app.byd.AcVentControl.VENT_NAMES[c.intArg], c.intArg2, c.intArg3), READBACK_MS);
            }
            // rear-ac: the climate API's rear actions; the car carries them out about five seconds later
            case VehicleCommand.CLIMATE_SET_REAR:
                return climate(toggle("rear_power", c.intArg), REAR_READBACK_MS);
            case VehicleCommand.CLIMATE_SET_REAR_FAN: {
                // the car's own top level (4 or 7) is the route's to check
                if (c.intArg < 1 || c.intArg > REAR_FAN_MAX) throw new IllegalArgumentException("rear fan");
                return climate("{\"action\":\"set_rear_fan\",\"fan\":" + c.intArg + "}", REAR_READBACK_MS);
            }
            case VehicleCommand.CLIMATE_SET_REAR_LOCK:
                return climate(toggle("rear_lock", c.intArg), REAR_READBACK_MS);
            default:
                return null;
        }
    }

    /**
     * A route's path prefix for a vehicle-control catalog entity run in this process (its key follows, the payload is
     * the body), instead of a VehicleControlApiHandler path.
     */
    static final String CATALOG = "catalog:";
    /** The catalog's centre-screen orientation (horizontal, vertical, or a toggle between them). */
    static final String ROTATION_CONTROL = "infotainment_rotation";
    static final String ROTATION_ROUTE = CATALOG + ROTATION_CONTROL;
    static final String TOGGLE = "toggle";
    /**
     * How long a turn may take to show on display 0 (BYD's screen moves for a few seconds before Android turns its
     * display), before a screen that can be read and didn't turn counts as not turned.
     */
    static final long ROTATE_READBACK_MS = 10_000L;

    /** lights: a route's path prefix for a light switch run in this process (its name follows, the value is the body). */
    static final String LIGHTS = "lights:";
    /** lights: how long a switch may take to read back; BYD's own panel looks two seconds after a tap. */
    private static final long LIGHTS_READBACK_MS = 3_000L;

    /** lights: the router's command for a {@link #LIGHTS} route, or null for one that names no light. */
    @androidx.annotation.Nullable
    static com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand lightsCommand(String path, String value) {
        switch (path) {
            // the snapshot numbers the switch's positions as the car and the collector do
            case LIGHTS + "headlights":
                return new com.overdrive.app.byd.routing.VehicleCommandRouter.HeadlightModeCommand(Integer.parseInt(value));
            case LIGHTS + "rear_fog":
                return new com.overdrive.app.byd.routing.VehicleCommandRouter.RearFogLampCommand("1".equals(value));
            case LIGHTS + "daytime":
                return new com.overdrive.app.byd.routing.VehicleCommandRouter.LightsCommand("1".equals(value));
            default:
                return null;
        }
    }

    /**
     * lights: whether the car's switches read as {@code c} asked: the headlight switch (1..4), the rear fog lamp's and
     * the daytime lights' (1 on, 0 off), each UNAVAILABLE when it gave no answer.
     */
    static int lightsReadback(VehicleCommand c, int headlights, int rearFog, int daytime) {
        int now = c.type == VehicleCommand.HEADLIGHTS ? headlights : c.type == VehicleCommand.REAR_FOG_LAMP ? rearFog : daytime;
        return now == BydVehicleData.UNAVAILABLE ? UNKNOWN : now == c.intArg ? YES : NO;
    }

    /**
     * The launcher's reason for a seat-memory request the car's path held back on purpose: the seat route's
     * {@code "reason"} (BydDataCollector's hold codes), or -1 for any other reply. Nothing was sent then.
     */
    static int holdReason(String hold) {
        if (hold == null) return -1;
        switch (hold) {
            case "seat_memory_moving":
                return CommandResult.REASON_MOVING;
            // a recall went out a moment ago (or may still be moving the seat), or another one is still running
            case "seat_memory_just_sent":
            case "seat_memory_unreadable":
            case "seat_memory_busy":
                return CommandResult.REASON_BUSY;
            case "seat_memory_car_off":
                return CommandResult.REASON_NEEDS_POWER;
            default:
                return -1;
        }
    }

    /** How long a climate control's new state may take to read back. */
    private static final long READBACK_MS = 6_000L;
    /** rear-ac: the same for the rear A/C: on the M6 a write showed about five seconds after the car took it (#2174). */
    private static final long REAR_READBACK_MS = 15_000L;
    /** rear-ac: the most levels any rear fan has. */
    private static final int REAR_FAN_MAX = 7;
    /** The highest seat heat or ventilation level any car has; a seat's own top is the seat route's to check. */
    private static final int SEAT_LEVEL_MAX = 3;

    private static Route climate(String body, long readbackMs) {
        return new Route("/api/vehicle/climate", body, null, readbackMs, false);
    }

    /** "{name}_on" or "{name}_off" for a switch argument of 1 or 0. */
    private static String toggle(String name, int on) {
        if (on != 0 && on != 1) throw new IllegalArgumentException(name);
        return "{\"action\":\"" + name + (on == 1 ? "_on" : "_off") + "\"}";
    }

    /** climate-parity: [tempNotches] for a step already checked (a merge's), without throwing: 0 for none. */
    static int notchesOf(float stepC) {
        if (Float.isNaN(stepC) || Float.isInfinite(stepC) || stepC == 0f) return 0;
        int n = Math.round(stepC);
        return n == 0 ? (stepC > 0f ? 1 : -1) : n;
    }

    /**
     * A temperature step in °C as the car's dial notches (one degree of the unit it shows): the nearest whole step,
     * never zero for a non-zero request, within one full range.
     */
    private static int tempNotches(float stepC) {
        if (Float.isNaN(stepC) || Float.isInfinite(stepC) || stepC == 0f) throw new IllegalArgumentException("step");
        int n = Math.round(stepC);
        if (n == 0) n = stepC > 0f ? 1 : -1;
        int span = BydDataCollector.AC_SETPOINT_MAX_F - BydDataCollector.AC_SETPOINT_MIN_F;
        if (n < -span || n > span) throw new IllegalArgumentException("step");
        return n;
    }

    /** The daemon's vehicle: VehicleControlApiHandler for the request, BydDataCollector for the read-back. */
    static final class DaemonVehicle implements Vehicle {
        @Override
        public JSONObject execute(Route route) throws Exception {
            // the emulator's scripted car (debug builds only)
            com.overdrive.app.rails.widgets.DebugCarHooks debug = com.overdrive.app.rails.widgets.DebugCarHooks.get();
            if (ROTATION_ROUTE.equals(route.path)) return rotate(route.body, debug != null && debug.active() ? debug : null);
            if (debug != null && debug.active()) return debug.execute(route.path, route.body);
            if (route.path.startsWith(LIGHTS)) return lights(route);
            ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
            com.overdrive.app.server.VehicleControlApiHandler.handle("POST", route.path, route.body, buf);
            JSONObject body = jsonBody(buf.toByteArray());
            if (body == null) throw new IllegalStateException("no reply from the vehicle path");
            return body;
        }

        /**
         * The rotation toggle ({@code payload}), as key mapping runs it: the catalog's entity picks the orientation from
         * where the screen stands now (else its command cache), the router runs it on the car's local path with its
         * driving gates (the debug car instead, in a debug build), the cache keeps what reached the car, and the
         * outcome marks or clears the screen as one that doesn't turn. The reply is shaped like the API paths' replies,
         * with the orientation asked for ({@code rotation}) for the read-back.
         */
        static JSONObject rotate(String payload, @androidx.annotation.Nullable
                com.overdrive.app.rails.widgets.DebugCarHooks debug) {
            com.overdrive.app.mqtt.VehicleControlCatalog.ControlEntity entity =
                    com.overdrive.app.mqtt.VehicleControlCatalog.get(ROTATION_CONTROL);
            if (entity == null) return catalogReply(false, "not_supported", "no control " + ROTATION_CONTROL);
            int before = com.overdrive.app.byd.ScreenOrientation.read();
            BydVehicleData snap = null;
            try {
                BydDataCollector col = BydDataCollector.getInstance();
                if (col.isInitialized()) snap = col.getData();
            } catch (Throwable unavailable) {
                // The entity builds without it.
            }
            com.overdrive.app.mqtt.VehicleControlCatalog.ControlAction action = entity.toAction(null, payload, snap);
            if (action == null || !(action.command
                    instanceof com.overdrive.app.byd.routing.VehicleCommandRouter.InfotainmentRotationCommand)) {
                return catalogReply(false, "not_supported", "no action");
            }
            int rotation = ((com.overdrive.app.byd.routing.VehicleCommandRouter.InfotainmentRotationCommand)
                    action.command).rotation;
            JSONObject reply;
            com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome outcome;
            if (debug != null) {
                reply = debug.execute(ROTATION_ROUTE, "{\"rotation\":" + rotation + "}");
                outcome = outcomeOf(reply.optString("outcome", ""));
            } else {
                com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult r =
                        com.overdrive.app.byd.routing.VehicleCommandRouter.getInstance().executeSdkOnly(action.command);
                outcome = r.outcome;
                reply = catalogReply(r.outcome == com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome.SUCCESS,
                        r.outcome.name().toLowerCase(Locale.ROOT), r.displayMessage);
            }
            // What reached the car is where the next toggle starts when the screen can't be read (not a refused press).
            action.commitIfAttempted(outcome);
            String out = outcome != null ? outcome.name().toLowerCase(Locale.ROOT) : reply.optString("outcome", "");
            com.overdrive.app.rails.bar.RotateSupport.get().record(out, reply.optString("message", ""));
            try {
                reply.put("rotation", rotation);
            } catch (org.json.JSONException impossible) {
                // A plain int.
            }
            LOG.info("Rotate screen: " + orientationName(before) + " now, asked for "
                    + (rotation == BydDataCollector.PAD_ROTATION_VERTICAL ? "vertical" : "horizontal")
                    + (before == com.overdrive.app.byd.ScreenOrientation.UNKNOWN ? " (from the last one asked for)" : "")
                    + ": " + out);
            return reply;
        }

        /** lights: a light switch through the router's local path, with its driving gate; replied as the API paths do. */
        private static JSONObject lights(Route route) {
            com.overdrive.app.byd.routing.VehicleCommandRouter.VehicleCommand cmd = lightsCommand(route.path, route.body);
            if (cmd == null) return catalogReply(false, "not_supported", "no light " + route.path);
            com.overdrive.app.byd.routing.VehicleCommandRouter.CommandResult r =
                    com.overdrive.app.byd.routing.VehicleCommandRouter.getInstance().executeSdkOnly(cmd);
            return catalogReply(r.outcome == com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome.SUCCESS,
                    r.outcome.name().toLowerCase(Locale.ROOT), r.displayMessage);
        }

        private static final DaemonLogger LOG = DaemonLogger.getInstance("LauncherRails");

        private static String orientationName(int o) {
            return o == com.overdrive.app.byd.ScreenOrientation.UPRIGHT ? "upright"
                    : o == com.overdrive.app.byd.ScreenOrientation.LANDSCAPE ? "landscape" : "orientation unknown";
        }

        /** The router's outcome a debug car's reply names ("success", "failed", "not_supported", …), or null. */
        @androidx.annotation.Nullable
        static com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome outcomeOf(String name) {
            for (com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome o
                    : com.overdrive.app.byd.routing.VehicleCommandRouter.Outcome.values()) {
                if (o.name().equalsIgnoreCase(name)) return o;
            }
            return null;
        }

        /**
         * A turn to {@code rotation} (the catalog's orientation code) as the screen reads now ({@code orientation}, a
         * {@code ScreenOrientation} value): YES once it stands that way, NO while it stands the other way, UNKNOWN when
         * either is unknown (the turn then counts as accepted).
         */
        static int rotationReadback(int rotation, int orientation) {
            if (orientation == com.overdrive.app.byd.ScreenOrientation.UNKNOWN) return UNKNOWN;
            if (rotation == BydDataCollector.PAD_ROTATION_VERTICAL) {
                return orientation == com.overdrive.app.byd.ScreenOrientation.UPRIGHT ? YES : NO;
            }
            if (rotation == BydDataCollector.PAD_ROTATION_HORIZONTAL) {
                return orientation == com.overdrive.app.byd.ScreenOrientation.LANDSCAPE ? YES : NO;
            }
            return UNKNOWN;
        }

        /** {@code success}, {@code outcome} (the router's, in lower case) and {@code message}, as the API paths reply. */
        static JSONObject catalogReply(boolean success, String outcome, String message) {
            JSONObject r = new JSONObject();
            try {
                r.put("success", success);
                r.put("outcome", outcome);
                r.put("message", message);
                if (!success) r.put("error", message);
            } catch (org.json.JSONException impossible) {
                // Plain keys and values.
            }
            return r;
        }

        /**
         * DiLink 5 reads none of recirculation, defrost, Auto, Sync or purification back (the AC device's getters
         * answer only on DiLink 3/4, and the snapshot leaves them unknown there), and its light switches only with the app
         * process's next readings, seconds later: the car's acceptance confirms them at once.
         */
        @Override
        public boolean unreadable(VehicleCommand c) {
            com.overdrive.app.rails.widgets.DebugCarHooks debug = com.overdrive.app.rails.widgets.DebugCarHooks.get();
            if (debug != null && debug.active()) return false;
            return di5Unreadable(c.type, com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected());
        }

        /** {@link #unreadable}'s rule for a command {@code type} on DiLink 5 ({@code di5}) or not. Pure. */
        static boolean di5Unreadable(int type, boolean di5) {
            if (!di5) return false;
            switch (type) {
                case VehicleCommand.CLIMATE_SET_RECIRC:
                case VehicleCommand.CLIMATE_SET_DEFROST:
                case VehicleCommand.CLIMATE_SET_AUTO:
                case VehicleCommand.CLIMATE_SET_SYNC:
                case VehicleCommand.CLIMATE_SET_PURIFY:
                case VehicleCommand.HEADLIGHTS:
                case VehicleCommand.REAR_FOG_LAMP:
                case VehicleCommand.DAYTIME_LIGHTS:
                    return true;
                default:
                    return false;
            }
        }

        @Override
        public boolean stepUpBlocks(String gate) {
            if (com.overdrive.app.rails.widgets.DebugCarHooks.on()) return false;
            // Core treats the launcher as the car screen: exempt, unless someone is controlling that screen remotely.
            try {
                return com.overdrive.app.server.StepUpGate.isGated(gate)
                        && com.overdrive.app.server.RemoteDevViewApiHandler.isSessionActive();
            } catch (Throwable unreadable) {
                return false;
            }
        }

        @Override
        public int readback(VehicleCommand c, JSONObject reply) {
            if (c.type == VehicleCommand.ROTATE_SCREEN) {
                // display 0 itself (the debug car turns the emulator's): the screen stands the way asked for
                return rotationReadback(reply != null ? reply.optInt("rotation", 0) : 0,
                        com.overdrive.app.byd.ScreenOrientation.read());
            }
            com.overdrive.app.rails.widgets.DebugCarHooks debug = com.overdrive.app.rails.widgets.DebugCarHooks.get();
            if (debug != null && debug.active()) return debug.readback(c, reply);
            if (c.type < VehicleCommand.CLIMATE_SET_FAN) return readback(c);
            BydDataCollector col;
            try {
                col = BydDataCollector.getInstance();
            } catch (Throwable unavailable) {
                return UNKNOWN;
            }
            try {
                return climateReadback(col, c, reply);
            } catch (Throwable unreadable) {
                return UNKNOWN;
            }
        }

        /** The full climate controls' read-backs: the live HAL reads vehicle control uses, else the snapshot. */
        private static int climateReadback(BydDataCollector col, VehicleCommand c, JSONObject reply) {
            switch (c.type) {
                case VehicleCommand.CLIMATE_SET_FAN:
                    return same(col.readAcFanLevelNow(), c.intArg);
                case VehicleCommand.CLIMATE_STEP_FAN:
                    // the step answers with the level it wrote; reading that level back confirms it
                    return reply != null && reply.has("fanLevel")
                            ? same(col.readAcFanLevelNow(), reply.optInt("fanLevel", BydVehicleData.UNAVAILABLE))
                            : UNKNOWN;
                case VehicleCommand.CLIMATE_STEP_TEMP: {
                    if (reply == null || !reply.has("setpoint")) return UNKNOWN;
                    int area = c.intArg == 2 ? BydDataCollector.AC_TEMP_AREA_PASSENGER
                            : BydDataCollector.AC_TEMP_AREA_DRIVER;
                    return same(col.readAcSetpointNow(area), reply.optInt("setpoint", BydVehicleData.UNAVAILABLE));
                }
                case VehicleCommand.CLIMATE_SET_AUTO:
                    return matches(col.readAcAutoModeNow(), c.intArg == 1);
                case VehicleCommand.CLIMATE_SET_SYNC:
                    return matches(col.readAcTemperatureSyncNow(), c.intArg == 1);
                case VehicleCommand.CLIMATE_SET_DEFROST:
                    return matches(col.readAcDefrostNow(c.intArg == 0 ? 1 : 2), c.intArg2 == 1);
                case VehicleCommand.CLIMATE_SET_PURIFY:
                    return matches(col.readAirPurifyNow(), c.intArg == 1);
                case VehicleCommand.CLIMATE_SET_MAX_COOL: // climate-parity
                    return matches(col.readAcMaxCoolingNow(), c.intArg == 1);
                case VehicleCommand.CLIMATE_SET_RECIRC: {
                    BydVehicleData vd = col.getData();
                    // where the snapshot reads it (DiLink 3/4 while powered), live: its AC poll is 5 s, so a read-back
                    // from it came late or matched a reading from before the write. 0 fresh air / 1 recirculation.
                    if (vd == null || com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected() || !acCurrent(vd)) {
                        return UNKNOWN;
                    }
                    return matches(col.readAcRecirculationNow(), c.intArg == 1);
                }
                case VehicleCommand.CLIMATE_SET_AIRFLOW: {
                    BydVehicleData vd = col.getData();
                    if (vd == null || !acCurrent(vd)) return UNKNOWN;
                    // live on DiLink 3/4, as recirculation
                    return same(com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()
                            ? vd.acWindMode : col.readAcWindModeNow(), c.intArg);
                }
                case VehicleCommand.CLIMATE_SET_STEERING_HEAT: {
                    // The car reports 2 heating, 1 off. DiLink 3/4 read it live: the snapshot's poll is 5 s (90 s
                    // parked), so a read-back from it came seconds late, or matched a reading from before the write.
                    // DiLink 5's comes from the app process over the bridge.
                    int wheel;
                    if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                        BydVehicleData vd = col.getData();
                        wheel = vd != null ? vd.steeringWheelHeat : BydVehicleData.UNAVAILABLE;
                    } else {
                        wheel = col.getSteeringWheelHeatingState();
                    }
                    return steeringReadback(wheel, c.intArg == 1);
                }
                case VehicleCommand.SEAT_SET_HEAT:
                case VehicleCommand.SEAT_SET_VENT:
                    return same(col.readSeatClimateNow(c.type == VehicleCommand.SEAT_SET_HEAT, c.intArg + 1), c.intArg2);
                // climate-vents: the side's mode flags, live
                case VehicleCommand.CLIMATE_SET_AIR_VENT_MODE:
                    return AirVents.modeReadback(col.readAcVentModeNow(AirVents.side(c.intArg)), c.intArg2);
                case VehicleCommand.CLIMATE_SET_AIR_VENT_DIRECTION: {
                    // the path answered with the degrees it sent, clamped to the vent's reach: the vent reads them back
                    if (reply == null || !reply.has("h") || !reply.has("v")) return UNKNOWN;
                    int[] now = new int[2];
                    if (!col.readAcVentDirectionNow(c.intArg, now)) return UNKNOWN;
                    return AirVents.directionReadback(now[0], now[1], reply.optInt("h"), reply.optInt("v"));
                }
                // rear-ac
                case VehicleCommand.CLIMATE_SET_REAR:
                    return same(col.readRearAcPowerNow(), c.intArg);
                case VehicleCommand.CLIMATE_SET_REAR_FAN:
                    return same(col.readRearAcWindLevelNow(), c.intArg);
                case VehicleCommand.CLIMATE_SET_REAR_LOCK:
                    return same(col.readRearAcLockNow(), c.intArg);
                default:
                    return UNKNOWN;
            }
        }

        /** Steering heat as BYD reports it (2 heating, 1 off) against {@code wantOn}; UNKNOWN for any other answer. */
        static int steeringReadback(int wheel, boolean wantOn) {
            if (wheel != 1 && wheel != 2) return UNKNOWN;
            return (wheel == 2) == wantOn ? YES : NO;
        }

        /** YES when [read] is [want], NO when it is another reading, UNKNOWN when the car gave none. */
        private static int same(int read, int want) {
            if (read == BydVehicleData.UNAVAILABLE || want == BydVehicleData.UNAVAILABLE) return UNKNOWN;
            return read == want ? YES : NO;
        }

        private static int matches(Boolean read, boolean want) {
            return read == null ? UNKNOWN : read == want ? YES : NO;
        }

        @Override
        public int readback(VehicleCommand c) {
            BydDataCollector col;
            try {
                col = BydDataCollector.getInstance();
            } catch (Throwable unavailable) {
                return UNKNOWN;
            }
            try {
                switch (c.type) {
                    case VehicleCommand.LOCK:
                    case VehicleCommand.UNLOCK: {
                        int s = col.readDoorLockState();
                        if (s != BydDataCollector.DOOR_STATE_LOCK && s != BydDataCollector.DOOR_STATE_UNLOCK) {
                            return UNKNOWN;
                        }
                        boolean locked = s == BydDataCollector.DOOR_STATE_LOCK;
                        return locked == (c.type == VehicleCommand.LOCK) ? YES : NO;
                    }
                    case VehicleCommand.TRUNK_OPEN:
                    case VehicleCommand.TRUNK_CLOSE: {
                        int[] d = col.readAllDoorOpenStates();
                        int boot = d != null && d.length > 5 ? d[5] : -1;
                        if (boot != 0 && boot != 1) return UNKNOWN;
                        return (boot == 1) == (c.type == VehicleCommand.TRUNK_OPEN) ? YES : NO;
                    }
                    case VehicleCommand.WINDOWS_CLOSE:
                    case VehicleCommand.WINDOWS_VENT: {
                        BydVehicleData vd = col.getData();
                        int[] w = vd != null ? vd.windowOpenPercent : null;
                        int known = 0;
                        int open = 0;
                        for (int i = 0; i < 4 && w != null && i < w.length; i++) {
                            if (w[i] < 0 || w[i] > 100) continue;
                            known++;
                            if (w[i] > 0) open++;
                        }
                        if (known == 0) return UNKNOWN;
                        if (c.type == VehicleCommand.WINDOWS_CLOSE) return open == 0 && known == 4 ? YES : NO;
                        return open > 0 ? YES : NO;
                    }
                    case VehicleCommand.CLIMATE_ON:
                    case VehicleCommand.CLIMATE_OFF: {
                        BydVehicleData vd = col.getData();
                        if (vd == null || vd.acStartState == BydVehicleData.UNAVAILABLE || !acCurrent(vd)) {
                            return UNKNOWN;
                        }
                        return (vd.acStartState == 1) == (c.type == VehicleCommand.CLIMATE_ON) ? YES : NO;
                    }
                    case VehicleCommand.CLIMATE_SET_TEMP: {
                        BydVehicleData vd = col.getData();
                        if (vd == null || !acCurrent(vd)) return UNKNOWN;
                        int zone = c.intArg;
                        int a = zone == 2 ? UNKNOWN : setpointMatch(vd.acSetpointDriver, c.floatArg);
                        int b = zone == 1 ? UNKNOWN : setpointMatch(vd.acSetpointPassenger, c.floatArg);
                        if (zone == 1) return a;
                        if (zone == 2) return b;
                        if (a == UNKNOWN || b == UNKNOWN) return a == UNKNOWN ? b : a;
                        return a == YES && b == YES ? YES : NO;
                    }
                    case VehicleCommand.HEADLIGHTS: // lights
                        return lightsReadback(c, col.readHeadlightModeNow(), UNKNOWN, UNKNOWN);
                    case VehicleCommand.REAR_FOG_LAMP:
                        return lightsReadback(c, UNKNOWN, col.readRearFogSwitchNow(), UNKNOWN);
                    case VehicleCommand.DAYTIME_LIGHTS:
                        return lightsReadback(c, UNKNOWN, UNKNOWN, col.readDrlNow());
                    default:
                        return UNKNOWN;
                }
            } catch (Throwable unreadable) {
                return UNKNOWN;
            }
        }

        // Legacy snapshots keep stale AC values while the car is off; DiLink 5 refreshes them directly.
        private static boolean acCurrent(BydVehicleData vd) {
            return com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()
                    || (vd.powerLevel != BydVehicleData.UNAVAILABLE && vd.powerLevel >= 2);
        }

        private static int setpointMatch(int raw, float targetC) {
            if (raw == BydVehicleData.UNAVAILABLE) return UNKNOWN;
            double c;
            if (raw >= BydDataCollector.AC_SETPOINT_MIN_F && raw <= BydDataCollector.AC_SETPOINT_MAX_F) {
                c = (raw - 32) * 5.0 / 9.0;
            } else if (raw >= BydDataCollector.AC_SETPOINT_MIN_C && raw <= BydDataCollector.AC_SETPOINT_MAX_C) {
                c = raw;
            } else {
                return UNKNOWN;
            }
            return Math.abs(c - targetC) <= 0.6 ? YES : NO;
        }

        private static JSONObject jsonBody(byte[] raw) {
            if (raw == null || raw.length == 0) return null;
            try {
                String s = new String(raw, StandardCharsets.UTF_8);
                int sep = s.indexOf("\r\n\r\n");
                String body = (sep >= 0 ? s.substring(sep + 4) : s).trim();
                if (body.isEmpty()) return null;
                Object v = new JSONTokener(body).nextValue();
                return v instanceof JSONObject ? (JSONObject) v : null;
            } catch (Throwable unparseable) {
                return null;
            }
        }
    }
}

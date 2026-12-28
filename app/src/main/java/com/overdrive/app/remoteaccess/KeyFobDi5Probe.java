package com.overdrive.app.remoteaccess;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import com.overdrive.app.byd.BydDeviceHelper;
import com.overdrive.app.byd.OtaReportListeners;
import com.overdrive.app.byd.can.CanKey;
import com.overdrive.app.byd.can.OtaFrameBus;
import com.overdrive.app.byd.dilink5.Dilink5SdkInjector;
import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.config.ServiceModeFeatureGate;
import com.overdrive.app.util.DaemonHttpClient;

import org.json.JSONObject;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * #2370: opt-in, detection-only test of the key-fob CAN 384 (0x180) report in the DiLink 5 app process,
 * whose OTA device the shell daemon cannot open there. It subscribes the way the keyfob monitor does
 * (an OTA listener plus a receive-table entry) and writes what arrives to the camera daemon log over the
 * app's DI5 diagnostics route. It never locks, unlocks or commands the car and feeds no proximity
 * decision. Switched off, outside DiLink 5 mode, on the keyfob monitor's own head units or during a
 * Service Mode visit it holds nothing: no thread, no listener and no table entry.
 */
public final class KeyFobDi5Probe {
    private static final String TAG = "KeyFobDi5Probe";
    static final String LOG_TAG = "keyfob-probe";
    static final String LOG_PATH = "/api/vehicle/di5-diag";
    /** The only table records the probe sends: CAN 384, selectors 0, change notification, add (1) or remove (2). */
    static final byte[] ADD = {0, 0, 1, (byte) 0x80, 0, 0, 1, 1};
    static final byte[] REMOVE = {0, 0, 1, (byte) 0x80, 0, 0, 1, 2};
    static final String REMOVED = "removed";
    private static final String MARKER_PREFS = "keyfob_di5_probe";
    private static final String MARKER = "can384_table_pending";
    static final long TICK_MS = 5_000L, GATE_CHECK_MS = 30_000L, STOP_WAIT_MS = 2_000L;
    /** The daemon keeps 300 characters of a diagnostics line. */
    static final int MAX_LINE = 300;

    private static KeyFobDi5Probe instance;
    private static boolean resumeAfterStop;

    private final Context context;
    private final boolean subscribe;
    private final Session session;
    private final Thread worker;
    private final CountDownLatch done = new CountDownLatch(1);
    private volatile boolean running = true;
    private volatile String stopReason = "stopped";

    private KeyFobDi5Probe(Context context, boolean subscribe, Marker marker) {
        this.context = context;
        this.subscribe = subscribe;
        session = new Session(new AndroidSdk(context), marker, KeyFobDi5Probe::report,
                SystemClock::elapsedRealtime, System::currentTimeMillis);
        worker = new Thread(this::run, "OverDrive-KeyFob-Di5Probe");
        worker.setDaemon(true);
    }

    /** The page offers the switch in DiLink 5 mode on a head unit where the probe may run. */
    public static boolean offered() {
        return DiLink5Platform.isSelected() && platformAllowed();
    }

    private static boolean platformAllowed() {
        return platformAllowed(Build.VERSION.SDK_INT,
                com.overdrive.app.camera.DiLink100Platform.isByd100f(), Build.MODEL);
    }

    /**
     * Never where the keyfob monitor owns CAN 384 (Android 10 DiLink 3/4, BYD100F, D50F), even in DiLink 5
     * mode: a second owner there could take its listener slot or remove its table entry.
     */
    static boolean platformAllowed(int sdk, boolean byd100f, String model) {
        return sdk >= 30 && !byd100f && !KeyFobD50fExperiment.isD50fModel(model);
    }

    /** Null while the probe is wanted, else why not: switched off, not DiLink 5, head unit, Service Mode. */
    static String stopReason(JSONObject settings, boolean di5, boolean platform, boolean paused) {
        if (!RemoteAccessSettings.keyFobDi5Probe(settings)) return "disabled";
        if (!di5) return "mode";
        if (!platform) return "platform";
        return paused ? "service_mode" : null;
    }

    enum Plan { NOTHING, KEEP, START, STOP, RECONCILE }

    /** A probe that is not wanted only runs to remove an entry a crashed run left, and only in DiLink 5 mode. */
    static Plan plan(boolean wanted, boolean running, boolean di5Platform, BooleanSupplier markerPending) {
        if (running) return wanted ? Plan.KEEP : Plan.STOP;
        if (wanted) return Plan.START;
        return di5Platform && markerPending.getAsBoolean() ? Plan.RECONCILE : Plan.NOTHING;
    }

    public static void resumeIfEnabled(Context context) {
        try { apply(context, RemoteAccessSettings.read()); }
        catch (Throwable unavailable) { Log.w(TAG, "Resume failed: " + unavailable.getClass().getSimpleName()); }
    }

    /** Starts, keeps or stops the probe for these settings. Never throws. */
    public static synchronized void apply(Context context, JSONObject settings) {
        try {
            boolean on = RemoteAccessSettings.keyFobDi5Probe(settings);
            // Off, idle and not DiLink 5: nothing can be running or left behind, so nothing else is read.
            if (!on && instance == null && !DiLink5Platform.isSelected()) return;
            // A mode the daemon committed meanwhile, read without the config lock (this may be the main thread).
            if (on) DiLink5Platform.refreshActiveModeFromCommittedMarker();
            boolean di5 = DiLink5Platform.isSelected(), platform = platformAllowed();
            String reason = stopReason(settings, di5, platform,
                    ServiceModeFeatureGate.isPausedInConfig("proximity"));
            KeyFobDi5Probe current = instance;
            if (current != null && (!current.running || !current.subscribe)) {
                // A probe that is stopping or only removing a stale entry: a start waits for it, or follows it.
                if (!current.done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    resumeAfterStop = reason == null;
                    return;
                }
                instance = current = null;
            }
            Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            Plan plan = plan(reason == null, current != null, di5 && platform,
                    () -> new PrefsMarker(app).pending());
            if (plan == Plan.STOP) {
                current.requestStop(reason);
                if (current.done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) instance = null;
            } else if (plan == Plan.START || plan == Plan.RECONCILE) {
                instance = new KeyFobDi5Probe(app, plan == Plan.START, new PrefsMarker(app));
                instance.worker.start();
            }
        } catch (Throwable unavailable) {
            Log.w(TAG, "Apply failed: " + unavailable.getClass().getSimpleName());
        }
    }

    /** Stops the probe (a Service Mode pause); its cleanup removes the table entry. */
    public static synchronized void stop(String reason) {
        resumeAfterStop = false;
        KeyFobDi5Probe current = instance;
        if (current == null) return;
        current.requestStop(reason);
        try {
            if (current.done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) instance = null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static synchronized boolean takeResume() {
        boolean resume = resumeAfterStop;
        resumeAfterStop = false;
        return resume;
    }

    private void requestStop(String reason) {
        if (running) stopReason = reason;
        running = false;
        worker.interrupt();
    }

    private void run() {
        try {
            if (!subscribe) {
                session.reconcile();
                return;
            }
            long nextGate = SystemClock.elapsedRealtime() + GATE_CHECK_MS;
            while (running) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextGate) {
                    String closed = closedReason();
                    if (closed != null) {
                        stopReason = closed;
                        break;
                    }
                    nextGate = now + GATE_CHECK_MS;
                }
                session.tick(now);
                Thread.sleep(TICK_MS);
            }
        } catch (InterruptedException stopping) {
            // requestStop
        } catch (Throwable unexpected) {
            stopReason = "error_" + KeyFobD50fExperiment.failureCode(unexpected);
        } finally {
            running = false;
            if (subscribe) {
                try { session.close(stopReason); }
                catch (Throwable unexpected) { Log.w(TAG, "Cleanup failed: " + unexpected.getClass().getSimpleName()); }
            }
            done.countDown();
            // A stop's interrupt must not fail the restart that followed it.
            Thread.interrupted();
            if (takeResume()) resumeIfEnabled(context);
        }
    }

    /** Null while still wanted. A mode change, the switch or a Service Mode visit stops the probe within 30 s. */
    private static String closedReason() {
        JSONObject settings = RemoteAccessSettings.read();
        if (RemoteAccessSettings.keyFobDi5Probe(settings)) DiLink5Platform.refreshActiveModeFromCommittedMarker();
        return stopReason(settings, DiLink5Platform.isSelected(), platformAllowed(),
                ServiceModeFeatureGate.isPausedInConfig("proximity"));
    }

    // ---- Camera daemon log -------------------------------------------------------------------------

    private static final LinkedBlockingDeque<String> OUTBOX = new LinkedBlockingDeque<>(64);
    private static Thread sender; // guarded by OUTBOX
    private static int dropped;   // guarded by OUTBOX

    /** Queues a line for the camera daemon log, in order. A full queue keeps its older lines. */
    static void report(String line) {
        synchronized (OUTBOX) {
            String text = dropped > 0 ? "(" + dropped + " lines dropped) " + line : line;
            if (!OUTBOX.offerLast(text.length() > MAX_LINE ? text.substring(0, MAX_LINE) : text)) {
                dropped++;
                return;
            }
            dropped = 0;
            if (sender == null) {
                sender = new Thread(KeyFobDi5Probe::deliver, "OverDrive-KeyFob-Di5ProbeLog");
                sender.setDaemon(true);
                sender.start();
            }
        }
    }

    // The app process's own log is not uploadable; the daemon writes these lines as "DI5 diag keyfob-probe".
    private static void deliver() {
        try {
            while (true) {
                String line = OUTBOX.takeFirst();
                for (long backoffMs = 1_000L; !post(line); backoffMs = Math.min(15_000L, backoffMs * 2))
                    Thread.sleep(backoffMs);
            }
        } catch (InterruptedException unexpected) {
            synchronized (OUTBOX) { sender = null; }
        }
    }

    private static boolean post(String line) {
        HttpURLConnection connection = null;
        try {
            connection = DaemonHttpClient.open(LOG_PATH, "POST", 2000, 3000);
            byte[] body = new JSONObject().put("tag", LOG_TAG).put("detail", line).toString()
                    .getBytes(StandardCharsets.UTF_8);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            int status = connection.getResponseCode();
            return status >= 200 && status < 300;
        } catch (Throwable unavailable) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    // ---- Subscription ------------------------------------------------------------------------------

    /** The SDK calls the probe makes: open, listen, and the two CAN 384 table records. Nothing else. */
    interface Sdk {
        /** The OTA device; throws with the cause when this process cannot open it. */
        Object open() throws Exception;
        /** OTA_DYNAMIC_DATA_CALLBACK and OTA_SENT_MONITOR_TABLE_SET of this firmware, or null. */
        int[] featureIds();
        /** Whether the device's OTA service is bound; null when this firmware does not tell. */
        Boolean serviceBound(Object device);
        /** Whether the device takes receive-table records. */
        boolean tableSupported(Object device);
        /** Registers the typed OTA listener for the dynamic report; close() unregisters it. */
        AutoCloseable listenTyped(Object device, int reportId, Sink sink) throws Exception;
        /** Attaches to the process's generic dynamic-report bus for CAN 384; close() detaches. */
        AutoCloseable listenGeneric(Sink sink) throws Exception;
        /** Sends {@link #ADD} or {@link #REMOVE}; the SDK's result (0 accepted). */
        int sendTable(Object device, byte[] record) throws Exception;
    }

    /** Callbacks from the SDK threads; they only format log lines. */
    interface Sink {
        void frame(String via, byte[] frame);
        void event(String via, int eventId);
        void error(String via, String detail);
    }

    interface Marker {
        boolean pending();
        boolean set();
        boolean clear();
    }

    /** A durable note that a table entry may exist, so a run after a crash removes it first. */
    static final class PrefsMarker implements Marker {
        private final SharedPreferences prefs;

        PrefsMarker(Context context) { prefs = context.getSharedPreferences(MARKER_PREFS, Context.MODE_PRIVATE); }

        @Override public boolean pending() { return prefs.getBoolean(MARKER, false); }
        @Override public boolean set() { return prefs.edit().putBoolean(MARKER, true).commit(); }
        @Override public boolean clear() { return prefs.edit().remove(MARKER).commit(); }
    }

    /** One probe's subscription and its log lines. The worker drives it; SDK callbacks reach only a {@link Feed}. */
    static final class Session {
        static final long[] RETRY_MS = {10_000L, 30_000L, 60_000L, 300_000L};
        /** The same failure again is logged at most every 30 minutes. */
        static final long FAILURE_RELOG_MS = 30 * 60_000L;
        private final Sdk sdk;
        private final Marker marker;
        private final Consumer<String> out;
        private final LongSupplier elapsed, wall;
        private Object device;
        private AutoCloseable typed, generic;
        private Feed feed;
        private boolean added;
        private long attempts, failures, nextAttemptAtMs;
        private String lastFailure;
        private long lastFailureAtMs;

        Session(Sdk sdk, Marker marker, Consumer<String> out, LongSupplier elapsed, LongSupplier wall) {
            this.sdk = sdk;
            this.marker = marker;
            this.out = out;
            this.elapsed = elapsed;
            this.wall = wall;
        }

        boolean subscribed() { return feed != null; }

        /** Subscribes when due, else logs the due frame count. */
        void tick(long now) {
            Feed current = feed;
            if (current == null) {
                if (now >= nextAttemptAtMs) attempt(now);
                return;
            }
            emit(current.frames.tick(now));
        }

        void attempt(long now) {
            long sub = ++attempts;
            if (device == null) {
                try { device = sdk.open(); }
                catch (Throwable failure) { fail(now, sub, "step=device device=exc:" + code(failure)); return; }
            }
            Boolean bound = sdk.serviceBound(device);
            String service = " service=" + (bound == null ? "unknown" : bound ? "bound" : "unbound");
            if (Boolean.FALSE.equals(bound)) { fail(now, sub, "step=service" + service); return; }
            if (!sdk.tableSupported(device)) { fail(now, sub, "step=table" + service + " table=unsupported"); return; }
            String stale = "";
            if (marker.pending()) {
                // Never a second ADD over an entry that was not removed.
                String removal = remove();
                if (!REMOVED.equals(removal)) {
                    fail(now, sub, "step=stale_entry" + service + " remove=" + removal);
                    return;
                }
                stale = " staleEntry=removed";
            }
            int[] ids = sdk.featureIds();
            int reportId = ids != null ? ids[0] : OtaReportListeners.DYNAMIC_REPORT;
            Feed next = new Feed(new FrameLog(sub, now));
            String typedText = "ok", genericText = "ok";
            try { typed = sdk.listenTyped(device, reportId, next); }
            catch (Throwable failure) { typedText = "exc:" + code(failure); }
            try { generic = sdk.listenGeneric(next); }
            catch (Throwable failure) { genericText = "exc:" + code(failure); }
            String steps = service + " ids=" + (ids != null ? ids[0] + "/" + ids[1] : "unknown")
                    + " typed=" + typedText + " generic=" + genericText;
            if (typed == null && generic == null) {
                next.live = false;
                fail(now, sub, "step=listener" + steps);
                return;
            }
            String table;
            boolean refused = false;
            if (!marker.set()) {
                table = "marker_unwritable";
            } else {
                try {
                    int rc = sdk.sendTable(device, ADD);
                    added = rc == 0;
                    refused = !added;
                    table = added ? "ok" : "rc=" + rc;
                } catch (Throwable failure) {
                    table = "exc:" + code(failure);
                }
            }
            if (!added) {
                // #2370 (Sealion 7): an ADD the service answered with an error code added nothing, so there is
                // nothing to remove (that firmware refuses the REMOVE too, which kept the marker forever). Only
                // a lost ADD (an exception) may have landed: remove it now, keeping the marker while that fails.
                String removal;
                if (refused) removal = marker.clear() ? "none_needed" : "marker_kept";
                else removal = marker.pending() ? remove() : "none";
                closeListeners(next);
                fail(now, sub, "step=table" + steps + " table=" + table + " remove=" + removal);
                return;
            }
            failures = 0;
            lastFailure = null;
            feed = next;
            log("subscribe ok sub=" + sub + steps + " table=ok" + stale);
        }

        /** Removes the entry first, then the listeners. Logs once when anything was held. */
        void close(String reason) {
            Feed current = feed;
            feed = null;
            String table = added || marker.pending() ? removeOpening() : "none";
            String listeners = closeListeners(current);
            if (current != null || !"none".equals(table))
                log("unsubscribed sub=" + attempts + " reason=" + reason + " table=" + table + listeners
                        + " frames=" + (current == null ? 0 : current.frames.total()));
        }

        /**
         * The switch is off: only an entry a crashed run left is removed. A removal the service answers with an
         * error code also ends it (#2370): that service holds no entry of ours to remove, and retrying at every
         * start would never succeed. Only an exception keeps the marker for the next start.
         */
        void reconcile() {
            if (!marker.pending()) return;
            String result = removeOpening();
            if (REMOVED.equals(result)) {
                log("stale table entry removed (test off)");
            } else if (result.startsWith("rc=") && marker.clear()) {
                log("stale table entry: removal refused (" + result + "), nothing left to remove (test off)");
            } else {
                log("stale table entry not removed: " + result + " (retried at the next start)");
            }
        }

        private void fail(long now, long sub, String text) {
            long delay = RETRY_MS[(int) Math.min(failures, RETRY_MS.length - 1)];
            failures++;
            nextAttemptAtMs = now + delay;
            if (text.equals(lastFailure) && now - lastFailureAtMs < FAILURE_RELOG_MS) return;
            lastFailure = text;
            lastFailureAtMs = now;
            log("subscribe failed sub=" + sub + " " + text + " retryInS=" + delay / 1000);
        }

        private String removeOpening() {
            if (device == null) {
                try { device = sdk.open(); }
                catch (Throwable failure) { return "exc:" + code(failure); }
            }
            return remove();
        }

        /** The marker is cleared only after the SDK accepted the removal. */
        private String remove() {
            try {
                int rc = sdk.sendTable(device, REMOVE);
                if (rc != 0) return "rc=" + rc;
                added = false;
                return marker.clear() ? REMOVED : "marker_kept";
            } catch (Throwable failure) {
                return "exc:" + code(failure);
            }
        }

        private String closeListeners(Feed current) {
            if (current != null) current.live = false;
            String typedText = closeQuietly(typed), genericText = closeQuietly(generic);
            typed = null;
            generic = null;
            return " typed=" + typedText + " generic=" + genericText;
        }

        private static String closeQuietly(AutoCloseable handle) {
            if (handle == null) return "none";
            try {
                handle.close();
                return REMOVED;
            } catch (Throwable failure) {
                return "exc:" + code(failure);
            }
        }

        private void emit(String line) {
            if (line != null) log(line);
        }

        private void log(String line) {
            out.accept(String.format(Locale.US, "[%1$tH:%1$tM:%1$tS.%1$tL] ", wall.getAsLong()) + line);
        }

        /** One subscription's callbacks; dead once that subscription ends. */
        final class Feed implements Sink {
            final FrameLog frames;
            volatile boolean live = true;

            Feed(FrameLog frames) { this.frames = frames; }

            @Override public void frame(String via, byte[] frame) {
                if (live) emit(frames.frame(via, frame, elapsed.getAsLong()));
            }

            @Override public void event(String via, int eventId) {
                if (live) emit(frames.event(via, eventId));
            }

            @Override public void error(String via, String detail) {
                if (live) emit(frames.error(via, detail));
            }
        }
    }

    static String code(Throwable failure) {
        Throwable cause = failure instanceof InvocationTargetException && failure.getCause() != null
                ? failure.getCause() : failure;
        return KeyFobD50fExperiment.failureCode(cause);
    }

    /**
     * One subscription's frame lines: the first CAN 384 frames raw, then a line per change of CAN data bytes
     * 0-1 (key event and presence/away), plus a count each minute frames arrive and a note while none do.
     */
    static final class FrameLog {
        static final int RAW_LIMIT = 12, OTHER_LIMIT = 3, CHANGES_PER_MINUTE = 10, CHANGE_LINES_MAX = 200;
        static final long WINDOW_MS = 60_000L, QUIET_MS = 300_000L;
        private final long sub, startedMs;
        private long total, changes, changeLines, windowFrames, suppressed, others, events, errors, quietLines;
        private long windowStartMs, lastLineMs, lastFrameMs = -1L;
        private int windowChanges;
        private String lastBytes;

        FrameLog(long sub, long nowMs) {
            this.sub = sub;
            startedMs = windowStartMs = lastLineMs = nowMs;
        }

        synchronized long total() { return total; }

        synchronized String frame(String via, byte[] frame, long nowMs) {
            int mask = KeyFobCanDecoder.decodeExactLayout(frame);
            if (frame == null || frame.length < CanKey.HEADER_BYTES || mask == -2) {
                // Another table ID or an unreadable report: counted, the first few shown.
                if (++others > OTHER_LIMIT) return null;
                lastLineMs = nowMs;
                return "other sub=" + sub + " via=" + via + " len=" + (frame == null ? -1 : frame.length)
                        + " hex=" + KeyFobD50fExperiment.hex(frame);
            }
            total++;
            windowFrames++;
            lastFrameMs = nowMs;
            quietLines = 0;
            String bytes = dataBytes(frame), previous = lastBytes;
            lastBytes = bytes;
            boolean changed = previous != null && !bytes.equals(previous);
            if (changed) changes++;
            String body = " via=" + via + " len=" + frame.length + " layout=" + KeyFobCanDecoder.layout(frame)
                    + " bytes=" + bytes + " mask=" + mask + " meaning=" + KeyFobD50fExperiment.meaning(mask)
                    + " hex=" + KeyFobD50fExperiment.hex(frame);
            if (total <= RAW_LIMIT) {
                lastLineMs = nowMs;
                return "raw sub=" + sub + " frame=" + total + "/" + RAW_LIMIT + body + (total == RAW_LIMIT
                        ? " (limit; later frames only when bytes 0-1 change)" : "");
            }
            if (!changed) return null;
            if (++windowChanges > CHANGES_PER_MINUTE || ++changeLines > CHANGE_LINES_MAX) {
                suppressed++;
                return null;
            }
            lastLineMs = nowMs;
            return "change sub=" + sub + " frame=" + total + " from=" + previous + body;
        }

        synchronized String event(String via, int eventId) {
            return ++events > OTHER_LIMIT ? null : "event sub=" + sub + " via=" + via + " id=" + eventId;
        }

        synchronized String error(String via, String detail) {
            return ++errors > OTHER_LIMIT ? null : "listener error sub=" + sub + " via=" + via + " detail=" + detail;
        }

        /** Each minute: a count when frames arrived; otherwise a note after 1 quiet minute, then every 5. */
        synchronized String tick(long nowMs) {
            if (nowMs - windowStartMs < WINDOW_MS) return null;
            String line = null;
            if (windowFrames > 0) {
                line = "frames sub=" + sub + " total=" + total + " lastMinute=" + windowFrames + " changes=" + changes
                        + " suppressed=" + suppressed + counts();
            } else if (nowMs - lastLineMs >= (quietLines == 0 ? WINDOW_MS : QUIET_MS)) {
                quietLines++;
                line = "listening sub=" + sub + " no frames for "
                        + (nowMs - (lastFrameMs >= 0 ? lastFrameMs : startedMs)) / 1000 + "s total=" + total + counts();
            }
            windowStartMs = nowMs;
            windowFrames = 0;
            windowChanges = 0;
            suppressed = 0;
            if (line != null) lastLineMs = nowMs;
            return line;
        }

        private String counts() {
            return " other=" + others + " events=" + events + " errors=" + errors;
        }

        /** CAN data bytes 0-1 after the header (and the 4-byte clock of an 18-byte report). */
        static String dataBytes(byte[] frame) {
            int at = CanKey.dataOffset(frame);
            return frame.length < at + 2 ? "short" : KeyFobD50fExperiment.hex(Arrays.copyOfRange(frame, at, at + 2));
        }
    }

    /** The OTA device of this app process, through the DiLink 5 vehicle SDK. */
    static final class AndroidSdk implements Sdk {
        private static final String OTA_DEVICE = "android.hardware.bydauto.ota.BYDAutoOtaDevice";
        private static final String TYPED = "typed", GENERIC = "generic";
        private final Context context;

        AndroidSdk(Context context) { this.context = context; }

        private static ClassLoader loader() { return Dilink5SdkInjector.class.getClassLoader(); }

        @Override public Object open() throws Exception {
            Dilink5SdkInjector.ensure(context);
            Class<?> type = Class.forName(OTA_DEVICE, true, loader());
            Object device;
            try {
                device = BydDeviceHelper.invokeGetInstance(type, BydDeviceHelper.withBydPermissionBypass(context));
            } catch (InvocationTargetException failure) {
                throw failure.getCause() instanceof Exception ? (Exception) failure.getCause() : failure;
            }
            if (device == null) throw new IllegalStateException("device_null");
            return device;
        }

        @Override public int[] featureIds() {
            try {
                Class<?> ids = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds", true, loader());
                return new int[]{ids.getField("OTA_DYNAMIC_DATA_CALLBACK").getInt(null),
                        ids.getField("OTA_SENT_MONITOR_TABLE_SET").getInt(null)};
            } catch (Throwable unknown) {
                return null;
            }
        }

        // The DiLink 5 OTA device wraps a bound OTA SDK service: mManagerImpl.mSdkManager.ready().
        @Override public Boolean serviceBound(Object device) {
            try {
                Object manager = field(device, "mManagerImpl");
                if (manager == null) return null;
                Object sdk = field(manager, "mSdkManager");
                return sdk != null && Boolean.TRUE.equals(sdk.getClass().getMethod("ready").invoke(sdk));
            } catch (Throwable unknown) {
                return null;
            }
        }

        private static Object field(Object owner, String name) throws ReflectiveOperationException {
            for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    return field.get(owner);
                } catch (NoSuchFieldException next) {
                    // Declared on a superclass.
                }
            }
            throw new NoSuchFieldException(name);
        }

        @Override public boolean tableSupported(Object device) {
            return tableMethod(device) != null;
        }

        private static Method tableMethod(Object device) {
            try { return device.getClass().getMethod("sendMonitorTable", byte[].class); }
            catch (NoSuchMethodException missing) { return null; }
        }

        @Override public int sendTable(Object device, byte[] record) throws Exception {
            if (!Arrays.equals(record, ADD) && !Arrays.equals(record, REMOVE))
                throw new IllegalArgumentException("not a CAN 384 table record");
            Method send = tableMethod(device);
            if (send == null) throw new UnsupportedOperationException("sendMonitorTable");
            Object result = send.invoke(device, (Object) record.clone());
            return result instanceof Integer ? (Integer) result : Integer.MIN_VALUE;
        }

        @Override public AutoCloseable listenTyped(Object device, int reportId, Sink sink) throws Exception {
            Dilink5SdkInjector.ensure(context);
            android.hardware.bydauto.ota.AbsBYDAutoOtaListener listener =
                    new android.hardware.bydauto.ota.AbsBYDAutoOtaListener() {
                        @Override
                        public void onDataEventChanged(int eventId, android.hardware.bydauto.BYDAutoEventValue value) {
                            if (eventId != reportId && eventId != OtaReportListeners.DYNAMIC_REPORT) {
                                sink.event(TYPED, eventId);
                                return;
                            }
                            byte[] frame = bufferOf(value);
                            if (frame == null) sink.error(TYPED, "frame_shape");
                            else sink.frame(TYPED, frame);
                        }

                        @Override
                        public void onError(int code, String msg) {
                            sink.error(TYPED, "code_" + code);
                        }
                    };
            Class<?> type = listener.getClass().getSuperclass();
            Method register = device.getClass().getMethod("registerListener", type, int[].class);
            Method unregister = device.getClass().getMethod("unregisterListener", type);
            register.invoke(device, listener, new int[]{reportId});
            return () -> unregister.invoke(device, listener);
        }

        private static byte[] bufferOf(Object value) {
            try {
                Object buffer = value == null ? null : value.getClass().getField("bufferDataValue").get(value);
                return buffer instanceof byte[] ? (byte[]) buffer : null;
            } catch (ReflectiveOperationException | RuntimeException unreadable) {
                return null;
            }
        }

        @Override public AutoCloseable listenGeneric(Sink sink) throws Exception {
            return OtaFrameBus.shared.attach(context, Collections.singletonList(new CanKey(0x180, 0)),
                    new OtaFrameBus.Client() {
                        @Override public void onFrame(byte[] frame) { sink.frame(GENERIC, frame); }
                        @Override public void onError() { sink.error(GENERIC, "listener_error"); }
                    });
        }
    }
}

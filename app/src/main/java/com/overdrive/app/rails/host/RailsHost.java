package com.overdrive.app.rails.host;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.RailsServer;
import com.overdrive.rails.TrafficFrame;
import com.overdrive.rails.VehicleCommand;
import com.overdrive.rails.VehicleSnapshot;

import java.util.Locale;
import java.util.function.Supplier;

/**
 * Core's launcher rails, inside the camera daemon (shell UID). Hosts the {@code ILauncherRails} binder, registers it
 * with the main app's broker (and again whenever the main app restarts), and feeds attached clients.
 *
 * <p>Feed: while at least one client wants snapshots, a feed thread samples the car every 50 ms (every 200 ms once
 * nothing has changed for 2 s, back to 50 ms at the next change) and sends only the groups that changed, one way, with
 * a heartbeat every 5 s when nothing did. While a client has traffic enabled it also sends the radar's objects at
 * 15 Hz. With no client, nothing runs: no tick, no reader, no ADAS report demand. Feed buffers and parcels are reused;
 * the feed allocates nothing per tick of its own. While ACC is off and the panel is dark it samples every 2 s and the
 * reader and widgets read less often; it goes live again at once when the panel lights or ACC comes on.
 *
 * <p>Threads: RailsFeed (memory reads, diff, send), RailsReader (SDK and storage reads on per-field periods, waking
 * every 100 ms while driving and about once a second while parked), RailsCommand (vehicle commands, one at a time), RailsLink (registration), and binder threads for incoming
 * calls, which only check the caller and post. None of this touches the daemon's main or GL threads.
 */
public final class RailsHost extends RailsServer {
    static final String TAG = "LauncherRails";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static final long SNAPSHOT_PERIOD_MS = 50L;
    /** With nothing changing for IDLE_AFTER_MS (and no traffic), the feed samples at 5 Hz until a change. */
    private static final long IDLE_PERIOD_MS = 200L;
    private static final long IDLE_AFTER_MS = 2_000L;
    /** Traffic frames: three per 200 ms, 15 Hz. */
    private static final long TRAFFIC_3_FRAMES_MS = 200L;
    private static final long HEARTBEAT_MS = 5_000L;
    /** ACC off and the panel dark: the feed samples this often; the heartbeat then goes out about every 6 s. */
    static final long DARK_TICK_MS = 2_000L;
    /** The panel probe is a binder call: at most this often. */
    private static final long DARK_CHECK_MS = 1_000L;
    private static final long TRAFFIC_KEEPALIVE_MS = 1_000L;
    private static final long READER_PERIOD_MS = 100L;
    private static final long DIAGNOSTICS_MS = 60_000L;

    private static final int MSG_TICK = 1;
    private static final int MSG_TRAFFIC = 2;
    private static final int MSG_ATTACHED = 3;
    private static final int MSG_CLIENTS = 4;
    private static final int MSG_DIAGNOSTICS = 5;
    private static final int MSG_WAKE = 6;
    private static final int MSG_READ = 1;

    /** Where the snapshot and traffic come from; {@link DaemonVehicleSource} in the daemon. */
    interface Source {
        /** Feed thread: fills {@code out}. Memory reads only. */
        void sample(VehicleSnapshot out, long nowUptimeMs);

        /** Feed thread: fills {@code out}; false while there are no radar reports. */
        boolean sampleTraffic(TrafficFrame out, long nowUptimeMs);

        /**
         * Reader thread: the reads that can block, each on its own period; {@code boosted} while a command runs.
         * Returns the milliseconds until the next read is due.
         */
        long readSlow(long nowUptimeMs, boolean boosted);

        /** Feed thread: whether ADAS reports are wanted for snapshots and for traffic. */
        void setDemand(boolean snapshots, boolean traffic);

        /** Any thread: read the commandable fields again on the reader's next pass. */
        void refreshSoon();

        /** Reader thread: read everything on the next pass (the feed starts again). */
        void restart();
    }

    private static RailsHost instance;
    /** The running host, the daemon's or a harness's; extensions check their callers with it. */
    private static volatile RailsHost active;

    /** Starts the rails with the daemon. Returns at once and never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            RailsHost host = new RailsHost(new DaemonVehicleSource(logger), new RailsCommandRunner.DaemonVehicle(),
                    com.overdrive.app.daemon.CameraDaemon::getAppContext);
            host.begin(true);
            instance = host;
        } catch (Throwable t) {
            logger.warn("Launcher rails unavailable: " + t);
        }
    }

    // lv2-power: an attached launcher shows the car's power now, as the widgets extension last heard
    private static volatile boolean powerShown;

    /**
     * The widgets extension, any thread: whether an attached launcher shows the car's power now
     * ({@link com.overdrive.rails.widgets.WidgetsContract#INTEREST_POWER}). While one does and the car is on, the
     * reader reads the snapshot's power live.
     */
    public static void setPowerShown(boolean shown) {
        powerShown = shown;
    }

    static boolean powerShown() {
        return powerShown;
    }

    // climate-vents: an attached launcher's climate panel shows the air vents now, as the widgets extension last heard
    private static volatile boolean airVentsShown;

    /**
     * The widgets extension, any thread: whether a climate panel shows the air vents now
     * ({@link com.overdrive.rails.widgets.WidgetsContract#INTEREST_AIR_VENTS}). Only then, with the car on, does the
     * reader read them.
     */
    public static void setAirVentsShown(boolean shown) {
        airVentsShown = shown;
    }

    static boolean airVentsShown() {
        return airVentsShown;
    }

    // lights: an attached launcher's Lights panel is open now, as the widgets extension last heard
    private static volatile boolean lightsShown;

    /**
     * The widgets extension, any thread: whether a Lights panel is open now
     * ({@link com.overdrive.rails.widgets.WidgetsContract#INTEREST_LIGHTS}). Only then does the reader read the head
     * unit's light switches.
     */
    public static void setLightsShown(boolean shown) {
        lightsShown = shown;
    }

    static boolean lightsShown() {
        return lightsShown;
    }

    // ACC known off and the panel reads off; written by the reader, read anywhere
    private static volatile boolean dark;

    /** Whether the rails back off (ACC off, panel dark); false while either is unknown. Any thread. */
    public static boolean dark() {
        return dark;
    }

    /** The gate after a reader pass: off unless ACC is known off; between probes the last answer holds. */
    static boolean darkNext(boolean was, boolean accKnownOff, boolean probed, boolean panelOff) {
        return accKnownOff && (probed ? panelOff : was);
    }

    /** The feed's next tick: 2 s while dark (ahead of the fast window), else 50 ms or 200 ms once idle. */
    static long feedPeriod(boolean dark, boolean traffic, long sinceChangeMs) {
        if (dark) return DARK_TICK_MS;
        return traffic || sinceChangeMs < IDLE_AFTER_MS ? SNAPSHOT_PERIOD_MS : IDLE_PERIOD_MS;
    }

    // updnotice: how old the latest sent snapshot may be to tell where the car is now (the feed sends at least every ~6 s)
    private static final long PARKED_ON_MAX_AGE_MS = 15_000L;
    // updnotice: told when a launcher starts taking snapshots (the feed turns on)
    private static volatile Runnable feedOnListener;

    /**
     * updnotice: whether an attached launcher's latest snapshot, sent moments ago, says the car is on and parked (ACC on,
     * gear P, standing): when core's own release check for the launcher's update notice may run. Any thread.
     */
    public static boolean launcherSeesParkedOn() {
        RailsHost h = active;
        if (h == null || h.ended) return false;
        int clients = h.clientCount();
        synchronized (h.fullLock) {
            return parkedOn(clients, SystemClock.uptimeMillis() - h.fullAtUptime, h.full.acc, h.full.gear,
                    h.full.speedKmh);
        }
    }

    /** {@link #launcherSeesParkedOn}'s rule: a launcher attached, a snapshot at most 15 s old, ACC on, P and standing. */
    static boolean parkedOn(int clients, long ageMs, int acc, int gear, float speedKmh) {
        return clients > 0 && ageMs >= 0 && ageMs <= PARKED_ON_MAX_AGE_MS && acc == VehicleSnapshot.YES
                && gear == VehicleSnapshot.GEAR_P && !(speedKmh >= 1f);
    }

    /** updnotice: {@code r} runs on the feed thread each time a launcher starts taking snapshots; null for none. */
    public static void setFeedOnListener(Runnable r) {
        feedOnListener = r;
    }

    /** Whether {@code uid} may use the rails and their extensions; false while the rails are down. */
    static boolean allowsCaller(int uid, String call) {
        RailsHost h = active;
        return h != null && !h.ended && h.verifier.allowed(uid, call);
    }

    /** An extension came or went: every attached client asks for its extensions again. Any thread; oneway calls. */
    static void extensionsChanged() {
        RailsHost h = active;
        if (h != null && !h.ended) h.broadcastExtensionsChanged();
    }

    /** Stops the rails (daemon shutdown). Non-blocking. */
    public static synchronized void stop(String why) {
        RailsHost h = instance;
        instance = null;
        if (h != null) h.end(why);
    }

    // ── lv2-fixcore: the bundle's HOME notices to the main app ─────────────────────────────────────────────────────
    /**
     * {@code ContentResolver.call} on the main app's rails provider, as the shell UID, in {@code userId}: core's own
     * notices to the app (the bundle's HOME watch). Unlike registration it may start the app. Blocks; throws.
     */
    public static android.os.Bundle callApp(String method, android.os.Bundle extras, int userId) throws Exception {
        return RailsBrokerLink.call(method, extras, userId);
    }

    /** A host over another source and vehicle, for an on-device harness. */
    static RailsHost startWith(Source source, RailsCommandRunner.Vehicle vehicle, Supplier<Context> context,
                               boolean register) {
        RailsHost host = new RailsHost(source, vehicle, context);
        host.begin(register);
        return host;
    }

    private final Source source;
    private final Supplier<Context> context;
    private final RailsCallerVerifier verifier;
    private final RailsCommandRunner commands;
    private final RailsBrokerLink link;
    // Both above normal: the OverDrive Launcher shows what they read, and a starved reader leaves it stale.
    private final HandlerThread feedThread = com.overdrive.app.daemon.DaemonThreads.handlerThread("RailsFeed",
            com.overdrive.app.daemon.DaemonThreads.Work.FEED);
    private final HandlerThread readerThread = com.overdrive.app.daemon.DaemonThreads.handlerThread("RailsReader",
            com.overdrive.app.daemon.DaemonThreads.Work.FEED);
    private Handler feed;
    private Handler reader;
    private volatile boolean reading;
    private volatile boolean ended;
    private long darkCheckedAt; // reader thread

    // ── Feed thread ──────────────────────────────────────────────────────────────────────────────────────────────
    private final VehicleSnapshot scratch = new VehicleSnapshot();
    private final VehicleSnapshot sent = new VehicleSnapshot();
    private final TrafficFrame trafficScratch = new TrafficFrame();
    private final TrafficFrame trafficSent = new TrafficFrame();
    private boolean primed;
    private boolean ticking;
    private boolean trafficTicking;
    private long nextTickAt;
    private long lastSentAt;
    private long lastChangeAt;
    private long trafficEpoch;
    private long trafficFrames;
    private long lastTrafficSentAt;
    private long seq;
    private long trafficSeq;
    private int snapshotClients;
    private int trafficClients;
    private final Stats stats = new Stats();

    // ── The latest sent state, for snapshot() ────────────────────────────────────────────────────────────────────
    private final Object fullLock = new Object();
    private final VehicleSnapshot full = new VehicleSnapshot();
    private long fullAtUptime; // updnotice: when full was last sent (guarded by fullLock)

    private RailsHost(Source source, RailsCommandRunner.Vehicle vehicle, Supplier<Context> context) {
        this.source = source;
        this.context = context;
        this.verifier = new RailsCallerVerifier(context, logger);
        this.commands = new RailsCommandRunner(vehicle, (client, result) -> sendCommandResult(client, result),
                source::refreshSoon, logger);
        this.link = new RailsBrokerLink(this, logger);
    }

    private void begin(boolean register) {
        feedThread.start();
        feed = new Feed(feedThread.getLooper());
        readerThread.start();
        reader = new Handler(readerThread.getLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (msg.what != MSG_READ || !reading) return;
                long delay = READER_PERIOD_MS;
                boolean woke = false;
                try {
                    long now = SystemClock.uptimeMillis();
                    woke = checkDark(now);
                    delay = source.readSlow(now, commands.busy());
                } catch (Throwable t) {
                    warnOnce("reader", t);
                }
                if (woke) feed.sendEmptyMessage(MSG_WAKE); // after the full read, so the tick carries it
                if (reading) sendEmptyMessageDelayed(MSG_READ, Math.max(50L, Math.min(delay, 1_000L)));
            }
        };
        active = this;
        if (register) link.start();
        logger.info("Launcher rails up" + (register ? "; registering with the main app" : ""));
    }

    /** Reader thread: updates the dark gate; on the way back to live, restarts the reader and returns true. */
    private boolean checkDark(long now) {
        boolean accOff = com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                && !com.overdrive.app.monitor.AccMonitor.isAccOn();
        boolean probe = accOff && now - darkCheckedAt >= DARK_CHECK_MS;
        if (probe) darkCheckedAt = now;
        boolean was = dark;
        boolean d = darkNext(was, accOff, probe,
                probe && com.overdrive.app.power.StealthPanel.isPanelOff(context.get()));
        if (d == was) return false;
        dark = d;
        logger.info(d ? "Feed backs off: ACC off, panel dark" : "Feed live again");
        if (d) return false;
        source.restart(); // this pass reads every field
        return true;
    }

    private void end(String why) {
        ended = true;
        if (active == this) active = null;
        link.stop();
        commands.shutdown();
        reading = false;
        reader.post(() -> dark = false); // fail open: no reader checks the panel now
        Handler f = feed;
        if (f != null) {
            f.removeCallbacksAndMessages(null);
            f.post(() -> {
                ticking = false;
                trafficTicking = false;
                try {
                    source.setDemand(false, false);
                } catch (Throwable ignored) {
                    // Shutting down.
                }
                feedThread.quitSafely();
            });
        }
        readerThread.quitSafely();
        dropAll(why);
        logger.info("Launcher rails stopped (" + why + ")");
    }

    // ── RailsServer hooks (binder threads) ───────────────────────────────────────────────────────────────────────

    @Override
    protected boolean authorize(int uid, int pid, @NonNull String call) {
        return verifier.allowed(uid, call);
    }

    @Override
    protected IBinder onExtension(@NonNull String name) {
        return ended ? null : RailsExtensions.get(name);
    }

    @Override
    protected void onAttached(@NonNull Client client, boolean refresh) {
        if (ended) return;
        if (!refresh) {
            logger.info("Client attached: uid " + client.uid + " pid " + client.pid
                    + (client.wantsTraffic() ? " (traffic)" : ""));
        }
        feed.obtainMessage(MSG_ATTACHED, client).sendToTarget();
    }

    @Override
    protected void onClientsChanged(int snapshotClients, int trafficClients) {
        if (ended) return;
        feed.obtainMessage(MSG_CLIENTS, snapshotClients, trafficClients).sendToTarget();
    }

    @Override
    protected void onClientGone(@NonNull Client client, @NonNull String why) {
        logger.info("Client " + why + ": uid " + client.uid + " pid " + client.pid);
        com.overdrive.app.rails.bundle.LauncherBundle.onRailsClientGone(client.uid, client.pid, why); // lv2-fixcore: HOME watch
    }

    @Override
    protected int onCommand(@NonNull Client client, @NonNull VehicleCommand command) {
        if (ended) return com.overdrive.rails.RailsContract.STATUS_UNAVAILABLE;
        int status = commands.submit(client, command);
        logger.info("Command " + VehicleCommand.typeName(command.type) + " #" + command.requestId + " from uid "
                + client.uid + ": " + com.overdrive.rails.RailsContract.statusName(status));
        return status;
    }

    @Override
    protected VehicleSnapshot fullSnapshot() {
        synchronized (fullLock) {
            return full.copy();
        }
    }

    // ── Feed thread ──────────────────────────────────────────────────────────────────────────────────────────────

    private final class Feed extends Handler {
        Feed(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(Message msg) {
            try {
                switch (msg.what) {
                    case MSG_TICK: tick(); break;
                    case MSG_TRAFFIC: trafficTick(); break;
                    case MSG_ATTACHED: sendFull((Client) msg.obj); break;
                    case MSG_CLIENTS: applyClients(msg.arg1, msg.arg2); break;
                    case MSG_DIAGNOSTICS: diagnostics(); break;
                    case MSG_WAKE: wake(); break;
                    default: break;
                }
            } catch (Throwable t) {
                warnOnce("feed", t);
                // A failed tick must not stop the feed.
                if (msg.what == MSG_TICK && ticking && !hasMessages(MSG_TICK)) {
                    sendMessageAtTime(obtainMessage(MSG_TICK), SystemClock.uptimeMillis() + SNAPSHOT_PERIOD_MS);
                }
                if (msg.what == MSG_TRAFFIC && trafficTicking && !hasMessages(MSG_TRAFFIC)) {
                    sendMessageAtTime(obtainMessage(MSG_TRAFFIC), SystemClock.uptimeMillis() + 67L);
                }
            }
        }
    }

    private void tick() {
        if (!ticking) return;
        long now = SystemClock.uptimeMillis();
        long started = SystemClock.elapsedRealtimeNanos();
        if (update(now, false) != 0) lastChangeAt = now;
        stats.tick(SystemClock.elapsedRealtimeNanos() - started);
        // ACC on ends the slow cadence here too, even if the reader is stuck in a long read
        long period = feedPeriod(dark && !com.overdrive.app.monitor.AccMonitor.isAccOn(), trafficTicking,
                now - lastChangeAt);
        nextTickAt += period;
        // Late (a long GC or a busy core): skip the missed ticks rather than bursting.
        if (nextTickAt <= now) nextTickAt = now + period;
        feed.sendMessageAtTime(feed.obtainMessage(MSG_TICK), nextTickAt);
    }

    /** The panel lit or ACC came on: tick now, at the fast rate; the reader has just read everything. */
    private void wake() {
        if (!ticking) return;
        long now = SystemClock.uptimeMillis();
        nextTickAt = now;
        lastChangeAt = now;
        feed.removeMessages(MSG_TICK);
        feed.sendMessage(feed.obtainMessage(MSG_TICK));
    }

    /** Samples, and sends the groups that changed (or a due heartbeat) to every client. Returns those groups. */
    private int update(long now, boolean quiet) {
        source.sample(scratch, now);
        int mask = primed ? scratch.differingGroups(sent) : VehicleSnapshot.GROUPS_ALL;
        primed = true;
        if (mask != 0) sent.copyFrom(scratch, mask);
        if (mask == 0 && (quiet || now - lastSentAt < HEARTBEAT_MS)) return 0;
        sent.seq = ++seq;
        sent.atMs = System.currentTimeMillis();
        int bytes = broadcastSnapshot(sent, mask);
        lastSentAt = now;
        stats.sent(mask, bytes);
        synchronized (fullLock) {
            full.copyFrom(sent, mask);
            full.seq = sent.seq;
            full.atMs = sent.atMs;
            fullAtUptime = now;
        }
        return mask;
    }

    // The newcomer's full snapshot is sampled now; the same update goes to the others, so every client stays in step.
    private void sendFull(Client client) {
        boolean first = !primed;
        long now = SystemClock.uptimeMillis();
        update(now, true);
        // A newcomer gets the fast rate first, as after any change.
        lastChangeAt = now;
        // The first update carried every group to every client already.
        if (first && client.wantsSnapshots()) return;
        int bytes = sendSnapshot(client, sent, VehicleSnapshot.GROUPS_ALL);
        if (bytes >= 0) stats.full(bytes);
    }

    private void trafficTick() {
        if (!trafficTicking) return;
        long now = SystemClock.uptimeMillis();
        source.sampleTraffic(trafficScratch, now);
        if (!trafficScratch.sameContent(trafficSent) || now - lastTrafficSentAt >= TRAFFIC_KEEPALIVE_MS) {
            trafficSent.copyFrom(trafficScratch);
            trafficSent.seq = ++trafficSeq;
            int bytes = broadcastTraffic(trafficSent);
            lastTrafficSentAt = now;
            stats.traffic(bytes);
        }
        trafficFrames++;
        long next = trafficEpoch + trafficFrames * TRAFFIC_3_FRAMES_MS / 3;
        if (next <= now) {
            trafficEpoch = now;
            trafficFrames = 0;
            next = now + TRAFFIC_3_FRAMES_MS / 3;
        }
        feed.sendMessageAtTime(feed.obtainMessage(MSG_TRAFFIC), next);
    }

    private void applyClients(int snapshots, int traffic) {
        snapshotClients = snapshots;
        trafficClients = traffic;
        long now = SystemClock.uptimeMillis();
        boolean feedOn = snapshots > 0;
        if (feedOn && !ticking) {
            ticking = true;
            nextTickAt = now;
            lastChangeAt = now;
            stats.reset(now);
            feed.removeMessages(MSG_TICK);
            feed.sendMessage(feed.obtainMessage(MSG_TICK));
            feed.removeMessages(MSG_DIAGNOSTICS);
            feed.sendEmptyMessageDelayed(MSG_DIAGNOSTICS, DIAGNOSTICS_MS);
            reading = true;
            reader.post(source::restart);
            reader.removeMessages(MSG_READ);
            reader.sendEmptyMessage(MSG_READ);
            logger.info("Feed on: " + snapshots + " client(s)");
            Runnable onFeed = feedOnListener; // updnotice
            if (onFeed != null) {
                try {
                    onFeed.run();
                } catch (Throwable t) {
                    warnOnce("feed-on", t);
                }
            }
        } else if (!feedOn && ticking) {
            ticking = false;
            feed.removeMessages(MSG_TICK);
            feed.removeMessages(MSG_DIAGNOSTICS);
            reading = false;
            reader.removeMessages(MSG_READ);
            reader.post(() -> dark = false);
            logger.info("Feed off; " + stats.summary(now));
        }
        boolean trafficOn = traffic > 0;
        if (trafficOn && !trafficTicking) {
            trafficTicking = true;
            trafficEpoch = now;
            trafficFrames = 0;
            lastTrafficSentAt = 0L;
            trafficSent.clear();
            trafficSent.count = -1; // differs from any frame: the first one is always sent
            feed.removeMessages(MSG_TRAFFIC);
            feed.sendMessage(feed.obtainMessage(MSG_TRAFFIC));
            logger.info("Traffic on: " + traffic + " client(s)");
        } else if (!trafficOn && trafficTicking) {
            trafficTicking = false;
            feed.removeMessages(MSG_TRAFFIC);
            logger.info("Traffic off");
        }
        source.setDemand(feedOn, trafficOn);
    }

    private void diagnostics() {
        if (!ticking) return;
        long now = SystemClock.uptimeMillis();
        logger.info("Feed: " + snapshotClients + " client(s), traffic " + trafficClients + "; " + stats.summary(now));
        stats.reset(now);
        feed.sendEmptyMessageDelayed(MSG_DIAGNOSTICS, DIAGNOSTICS_MS);
    }

    private final java.util.Set<String> warned = new java.util.HashSet<>();

    private void warnOnce(String where, Throwable t) {
        String key = where + ":" + t.getClass().getName();
        boolean first;
        synchronized (warned) {
            first = warned.size() < 32 && warned.add(key);
        }
        if (first) logger.warn("Rails " + where + " failed: " + t);
    }

    /** Feed statistics over a window, for the diagnostics line. Feed thread only. */
    private static final class Stats {
        long since;
        long ticks;
        long tickNanosMax;
        long tickNanosTotal;
        long sends;
        long heartbeats;
        long bytes;
        int maxBytes;
        long fulls;
        long trafficSends;
        long trafficBytes;
        int trafficMax;
        final int[] groups = new int[VehicleSnapshot.GROUP_COUNT];

        void reset(long now) {
            since = now;
            ticks = tickNanosMax = tickNanosTotal = sends = heartbeats = bytes = fulls = trafficSends = trafficBytes = 0;
            maxBytes = trafficMax = 0;
            for (int i = 0; i < groups.length; i++) groups[i] = 0;
        }

        void tick(long nanos) {
            ticks++;
            tickNanosTotal += nanos;
            if (nanos > tickNanosMax) tickNanosMax = nanos;
        }

        void sent(int mask, int size) {
            if (size < 0) return;
            if (mask == 0) heartbeats++;
            else sends++;
            bytes += size;
            if (size > maxBytes) maxBytes = size;
            for (int i = 0; i < groups.length; i++) if ((mask & (1 << i)) != 0) groups[i]++;
        }

        void full(int size) {
            fulls++;
            if (size > maxBytes) maxBytes = size;
        }

        void traffic(int size) {
            if (size < 0) return;
            trafficSends++;
            trafficBytes += size;
            if (size > trafficMax) trafficMax = size;
        }

        String summary(long now) {
            double secs = Math.max(0.001, (now - since) / 1000.0);
            long deltas = sends + heartbeats;
            StringBuilder g = new StringBuilder();
            String[] names = {"drive", "energy", "body", "tyres", "climate", "adas", "lamps", "sentry", "env",
                    "vehicle", "fidelity"};
            for (int i = 0; i < groups.length; i++) {
                if (groups[i] > 0) g.append(g.length() == 0 ? "" : " ").append(names[i]).append('=').append(groups[i]);
            }
            return String.format(Locale.ROOT,
                    "%.0f s: ticks %d (%.1f Hz, avg %.2f ms, max %.2f ms), sends %d (%.1f/s) + %d heartbeats, "
                            + "bytes avg %d max %d, full %d, traffic %d (%.1f/s, avg %d max %d bytes); groups [%s]",
                    secs, ticks, ticks / secs, ticks == 0 ? 0.0 : tickNanosTotal / 1e6 / ticks, tickNanosMax / 1e6,
                    sends, sends / secs, heartbeats, deltas == 0 ? 0 : bytes / deltas, maxBytes, fulls,
                    trafficSends, trafficSends / secs, trafficSends == 0 ? 0 : trafficBytes / trafficSends,
                    trafficMax, g);
        }
    }
}

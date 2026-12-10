package com.overdrive.rails;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.LongSparseArray;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.Executor;

/**
 * The launcher's connection to core's rails.
 *
 * <p>{@link #connect()} binds the main app's broker, takes core's rails from it and attaches; it reconnects by itself
 * with backoff when core or the main app restarts. Until the first live snapshot arrives, the last one cached on disk
 * is delivered (with {@link VehicleSnapshot#live} false), so a cold start never paints a blank car. Every Binder call
 * runs on a background thread; every listener and callback is called on the main thread.
 *
 * <p>Snapshots: a listener receives one merged {@link VehicleSnapshot} owned by this client, with the groups that
 * changed since its previous call; read it on the main thread, do not keep or change it (copy it to keep one).
 * Updates arrive at most 20 times a second and only when something changed, and nothing allocates per update.
 *
 * <p>All public methods are for the main thread. Create one client per process (for example in the Application) and
 * call {@link #disconnect()} while nothing is visible, so core stops its feed.
 */
public final class RailsClient {

    public enum State {
        /** {@link #connect()} not called, or {@link #disconnect()} called. */
        DISCONNECTED,
        /** Binding the broker, waiting for core, or reconnecting; see the reason. */
        CONNECTING,
        /** Attached to core; live snapshots are flowing. */
        CONNECTED
    }

    public static final int REASON_NONE = 0;
    /** Not started, or stopped by {@link #disconnect()}. */
    public static final int REASON_STOPPED = 1;
    /** Binding the main app's broker. */
    public static final int REASON_BINDING = 2;
    /** The main app is missing or refused the bind; retrying. */
    public static final int REASON_BROKER_UNAVAILABLE = 3;
    /** The broker has no core registered yet (core not running). */
    public static final int REASON_CORE_ABSENT = 4;
    /** Core died; waiting for it to register again. */
    public static final int REASON_CORE_DIED = 5;
    /** Core refused this app, or the main app is signed with another certificate. */
    public static final int REASON_REFUSED = 6;
    /** This client and core are versions that cannot talk. */
    public static final int REASON_INCOMPATIBLE = 7;

    public interface StateListener {
        void onRailsState(@NonNull State state, int reason);
    }

    public interface SnapshotListener {
        /** {@code changed}: the VehicleSnapshot.GROUP_* bits that changed since this listener's previous call. */
        void onSnapshot(@NonNull VehicleSnapshot snapshot, int changed);
    }

    public interface TrafficListener {
        /** The latest frame, owned by this client; read it on the main thread, do not keep it. */
        void onTraffic(@NonNull TrafficFrame frame);
    }

    public interface CommandCallback {
        /** REQUESTED, then CONFIRMED or REVERTED. A command refused before reaching core gets only REVERTED. */
        void onCommandResult(@NonNull CommandResult result);
    }

    /**
     * lv2-contribcore: whether core, signed with another key than this app, may be bound all the same. Asked on the
     * client's thread before each bind; the launcher trusts a contributor's own core this way.
     */
    public interface CoreTrust {
        boolean trusts(@NonNull PackageManager pm);
    }

    /** A rails extension's binder as it comes and goes. */
    public interface ExtensionListener {
        /**
         * Main thread. The extension's binder after each connection to core, or null when core lacks it, refused it or
         * the rails dropped. Make calls on it off the main thread, and check {@link IBinder#isBinderAlive()}.
         */
        void onExtension(@NonNull String name, @Nullable IBinder binder);
    }

    private static final long STALL_CHECK_MS = 10_000L;
    /** Core sends at least a heartbeat every 5 s; a longer silence means the feed was dropped. */
    private static final long STALL_MS = 20_000L;
    private static final long BACKOFF_MIN_MS = 1_000L;
    private static final long BACKOFF_MAX_MS = 30_000L;
    private static final long REFUSED_RETRY_MS = 60_000L;
    private static final long BROKER_RECONNECT_GRACE_MS = 15_000L;
    private static final long CACHE_SAVE_MS = 15_000L;
    /** A command core accepted but never answered is reverted locally after this. */
    private static final long COMMAND_TIMEOUT_MS = 120_000L;

    private static HandlerThread sharedThread;

    private final Context app;
    private final File cacheFile;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler worker;
    private final Executor workerExecutor;

    // ── Main thread ──────────────────────────────────────────────────────────────────────────────────────────────
    private final ArrayList<StateListener> stateListeners = new ArrayList<>();
    private final ArrayList<SnapshotListener> snapshotListeners = new ArrayList<>();
    private final ArrayList<TrafficListener> trafficListeners = new ArrayList<>();
    private final ArrayMap<String, ArrayList<ExtensionListener>> extensionListeners = new ArrayMap<>();
    /** Extensions answered on this connection; a null value is "core has none". */
    private final ArrayMap<String, IBinder> extensionsOnMain = new ArrayMap<>();
    private final LongSparseArray<CommandCallback> commandCallbacks = new LongSparseArray<>();
    private final LongSparseArray<VehicleCommand> commandsInFlight = new LongSparseArray<>();
    private final VehicleSnapshot front = new VehicleSnapshot();
    private final TrafficFrame frontTraffic = new TrafficFrame();
    private boolean frontValid;
    private boolean liveOnMain;
    private boolean trafficOnMain;
    private State state = State.DISCONNECTED;
    private int stateReason = REASON_STOPPED;
    private long requestSeq = SystemClock.elapsedRealtime() << 8;

    // ── Shared, guarded by lock ──────────────────────────────────────────────────────────────────────────────────
    private final Object lock = new Object();
    private final VehicleSnapshot pending = new VehicleSnapshot();
    private int pendingMask;
    private boolean pendingLive;
    private boolean snapshotPosted;
    private boolean liveSeen;
    private boolean dirtySinceSave;
    private boolean cacheTried;
    private final TrafficFrame pendingTraffic = new TrafficFrame();
    private boolean trafficPosted;
    private volatile long lastFeedAt;

    // ── Relay (binder threads to main) ───────────────────────────────────────────────────────────────────────────
    // A message posted while a binder thread runs an incoming call carries the caller's uid as its work source, and
    // the main Looper boxes that uid into a new Integer each time it dispatches such a message (Android 10's
    // ThreadLocalWorkSource). Core's uid is outside the Integer cache, so every 20 Hz delivery allocated on the main
    // thread. Binder threads hand the deliveries to this relay instead, whose posts carry no work source.
    private static final int RELAY_SNAPSHOT = 1;
    private static final int RELAY_TRAFFIC = 2;
    private final Object relayLock = new Object();
    private int relayBits;

    // ── Worker thread ────────────────────────────────────────────────────────────────────────────────────────────
    private boolean wanted;
    private boolean bound;
    private IRailsBroker broker;
    private IBinder coreBinder;
    private ILauncherRails core;
    private boolean attached;
    private boolean trafficWanted;
    private int bindAttempts;
    private int coreAttempts;
    /** The newest request id handed to core on the current connection; only those can be lost with it. */
    private long lastSentId;
    private State workerState = State.DISCONNECTED;
    private int workerReason = REASON_STOPPED;
    private final VehicleSnapshot saveScratch = new VehicleSnapshot();
    private final ArraySet<String> extensionNames = new ArraySet<>();
    private volatile CoreTrust coreTrust;

    public RailsClient(@NonNull Context context) {
        Context a = context.getApplicationContext();
        app = a != null ? a : context;
        cacheFile = new File(app.getNoBackupFilesDir(), "rails-snapshot.bin");
        worker = new Handler(workerLooper());
        workerExecutor = worker::post;
        Thread relay = new Thread(this::relayLoop, "RailsRelay");
        relay.setDaemon(true);
        relay.start();
    }

    private static synchronized Looper workerLooper() {
        if (sharedThread == null) {
            sharedThread = new HandlerThread("RailsClient", Process.THREAD_PRIORITY_BACKGROUND);
            sharedThread.start();
        }
        return sharedThread.getLooper();
    }

    // ── Public API (main thread) ─────────────────────────────────────────────────────────────────────────────────

    /**
     * lv2-contribcore: also binds a core signed with another key when {@code trust} says so (null: only a core signed
     * like this app, as before). Set it before {@link #connect()}.
     */
    public void setCoreTrust(@Nullable CoreTrust trust) {
        coreTrust = trust;
    }

    /** Starts connecting; the cached snapshot (if any) is delivered at once. Idempotent. */
    @MainThread
    public void connect() {
        worker.post(doConnect);
    }

    /** Detaches from core and unbinds; core stops feeding this client. Commands in flight are reported LOST. */
    @MainThread
    public void disconnect() {
        liveOnMain = false;
        front.live = false;
        worker.post(doDisconnect);
    }

    @NonNull
    @MainThread
    public State getState() {
        return state;
    }

    /** The REASON_* of the current state. */
    @MainThread
    public int getStateReason() {
        return stateReason;
    }

    /**
     * The latest snapshot (live, or from the disk cache when no live one has arrived), or null when there is none
     * yet. The first call before any delivery reads the cache file synchronously (about a kilobyte), so a first frame
     * can paint the car's last known state.
     */
    @Nullable
    @MainThread
    public VehicleSnapshot lastSnapshot() {
        if (frontValid) return front;
        boolean load;
        synchronized (lock) {
            load = !cacheTried && !liveSeen;
            cacheTried = true;
        }
        if (load && SnapshotCache.load(cacheFile, front)) {
            front.live = false;
            frontValid = true;
            return front;
        }
        return null;
    }

    /** Sends {@code command}; {@code callback} gets REQUESTED, then CONFIRMED or REVERTED. Returns its request id. */
    @MainThread
    public long command(@NonNull VehicleCommand command, @Nullable CommandCallback callback) {
        final long id = ++requestSeq;
        command.requestId = id;
        if (callback != null) {
            commandCallbacks.put(id, callback);
            commandsInFlight.put(id, command);
            main.postDelayed(() -> {
                CommandCallback cb = commandCallbacks.get(id);
                if (cb == null) return;
                commandCallbacks.remove(id);
                commandsInFlight.remove(id);
                cb.onCommandResult(CommandResult.of(command, CommandResult.PHASE_REVERTED,
                        CommandResult.REASON_TIMEOUT, "no outcome from core"));
            }, COMMAND_TIMEOUT_MS);
        }
        worker.post(() -> doCommand(command));
        return id;
    }

    /** Asks core for the traffic stream (a drive view is visible) or stops it. Kept across reconnects. */
    @MainThread
    public void setTrafficEnabled(boolean on) {
        trafficOnMain = on;
        worker.post(on ? trafficOn : trafficOff);
    }

    @MainThread
    public void addStateListener(@NonNull StateListener l) {
        if (!stateListeners.contains(l)) stateListeners.add(l);
    }

    @MainThread
    public void removeStateListener(@NonNull StateListener l) {
        stateListeners.remove(l);
    }

    /** Adds a snapshot listener; if a snapshot exists it is delivered to it at once with every group changed. */
    @MainThread
    public void addSnapshotListener(@NonNull SnapshotListener l) {
        if (snapshotListeners.contains(l)) return;
        snapshotListeners.add(l);
        if (frontValid) l.onSnapshot(front, VehicleSnapshot.GROUPS_ALL);
    }

    @MainThread
    public void removeSnapshotListener(@NonNull SnapshotListener l) {
        snapshotListeners.remove(l);
    }

    @MainThread
    public void addTrafficListener(@NonNull TrafficListener l) {
        if (!trafficListeners.contains(l)) trafficListeners.add(l);
    }

    @MainThread
    public void removeTrafficListener(@NonNull TrafficListener l) {
        trafficListeners.remove(l);
    }

    /**
     * Follows extension {@code name}: the listener hears its binder now if known, then after each connection, and null
     * when it goes away.
     */
    @MainThread
    public void addExtensionListener(@NonNull String name, @NonNull ExtensionListener l) {
        ArrayList<ExtensionListener> list = extensionListeners.get(name);
        boolean first = list == null;
        if (first) {
            list = new ArrayList<>();
            extensionListeners.put(name, list);
        }
        if (list.contains(l)) return;
        list.add(l);
        if (first) {
            worker.post(() -> wantExtension(name, true));
        } else if (extensionsOnMain.containsKey(name)) {
            l.onExtension(name, extensionsOnMain.get(name));
        }
    }

    @MainThread
    public void removeExtensionListener(@NonNull String name, @NonNull ExtensionListener l) {
        ArrayList<ExtensionListener> list = extensionListeners.get(name);
        if (list == null || !list.remove(l) || !list.isEmpty()) return;
        extensionListeners.remove(name);
        extensionsOnMain.remove(name);
        worker.post(() -> wantExtension(name, false));
    }

    // ── Incoming from core (binder threads) ──────────────────────────────────────────────────────────────────────

    private final IRailsCallback.Stub callback = new IRailsCallback.Stub() {
        @Override
        public void onSnapshot(VehicleSnapshot delta) {
            if (delta == null) return;
            lastFeedAt = SystemClock.uptimeMillis();
            int mask = delta.changed;
            if (mask != 0) {
                synchronized (lock) {
                    pending.copyFrom(delta, mask);
                    pending.seq = delta.seq;
                    pending.atMs = delta.atMs;
                    pendingMask |= mask;
                    pendingLive = true;
                    liveSeen = true;
                    dirtySinceSave = true;
                    if (!snapshotPosted) {
                        snapshotPosted = true;
                        relay(RELAY_SNAPSHOT);
                    }
                }
            }
            delta.recycle();
        }

        @Override
        public void onTraffic(TrafficFrame frame) {
            if (frame == null) return;
            lastFeedAt = SystemClock.uptimeMillis();
            synchronized (lock) {
                pendingTraffic.copyFrom(frame);
                if (!trafficPosted) {
                    trafficPosted = true;
                    relay(RELAY_TRAFFIC);
                }
            }
            frame.recycle();
        }

        @Override
        public void onCommandResult(CommandResult result) {
            if (result != null) main.post(() -> deliverResult(result));
        }

        @Override
        public void onExtensionsChanged() {
            worker.post(fetchExtensions);
        }
    };

    private final IRailsBrokerListener.Stub brokerListener = new IRailsBrokerListener.Stub() {
        @Override
        public void onRails(IBinder rails, long generation) {
            worker.post(() -> onCoreOffered(rails));
        }
    };

    private final IBinder.DeathRecipient coreDeath = this::onCoreDeathNotice;

    /** Any thread: the relay posts the delivery for {@code bit} to the main thread. */
    private void relay(int bit) {
        synchronized (relayLock) {
            if ((relayBits & bit) != 0) return;
            relayBits |= bit;
            relayLock.notify();
        }
    }

    private void relayLoop() {
        // A hop on the way to the main thread: as urgent as the display work it feeds.
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (RuntimeException notAllowed) {
            // Runs at the default priority.
        }
        for (;;) {
            int bits;
            synchronized (relayLock) {
                while (relayBits == 0) {
                    try {
                        relayLock.wait();
                    } catch (InterruptedException ignored) {
                        // Nothing interrupts the relay; keep waiting.
                    }
                }
                bits = relayBits;
                relayBits = 0;
            }
            if ((bits & RELAY_SNAPSHOT) != 0) main.post(deliverSnapshot);
            if ((bits & RELAY_TRAFFIC) != 0) main.post(deliverTraffic);
        }
    }

    // ── Main-thread delivery ─────────────────────────────────────────────────────────────────────────────────────

    private final Runnable deliverSnapshot = new Runnable() {
        @Override
        public void run() {
            int mask;
            boolean live;
            synchronized (lock) {
                mask = pendingMask;
                live = pendingLive;
                pendingMask = 0;
                snapshotPosted = false;
                front.copyFrom(pending, mask);
                front.seq = pending.seq;
                front.atMs = pending.atMs;
            }
            if (mask == 0) return;
            // Live once core's data arrives; false again when the connection drops (deliverState).
            if (live) liveOnMain = true;
            front.live = liveOnMain;
            front.changed = mask;
            frontValid = true;
            for (int i = 0; i < snapshotListeners.size(); i++) snapshotListeners.get(i).onSnapshot(front, mask);
        }
    };

    private final Runnable deliverTraffic = new Runnable() {
        @Override
        public void run() {
            synchronized (lock) {
                frontTraffic.copyFrom(pendingTraffic);
                trafficPosted = false;
            }
            if (!trafficOnMain) return;
            for (int i = 0; i < trafficListeners.size(); i++) trafficListeners.get(i).onTraffic(frontTraffic);
        }
    };

    private void deliverResult(CommandResult result) {
        CommandCallback cb = commandCallbacks.get(result.requestId);
        if (cb == null) return;
        if (result.isTerminal()) {
            commandCallbacks.remove(result.requestId);
            commandsInFlight.remove(result.requestId);
        }
        cb.onCommandResult(result);
    }

    private void deliverState(State s, int reason) {
        if (s != State.CONNECTED) {
            liveOnMain = false;
            front.live = false;
        }
        if (state == s && stateReason == reason) return;
        state = s;
        stateReason = reason;
        for (int i = 0; i < stateListeners.size(); i++) stateListeners.get(i).onRailsState(s, reason);
    }

    // Commands sent on a connection that is gone get REVERTED/LOST: nothing will report their outcome. Newer ones
    // were never sent there; their own send reports them.
    private void failCommands(long upToId, String why) {
        for (int i = commandCallbacks.size() - 1; i >= 0; i--) {
            long id = commandCallbacks.keyAt(i);
            if (id > upToId) continue;
            CommandCallback cb = commandCallbacks.valueAt(i);
            commandCallbacks.removeAt(i);
            VehicleCommand cmd = commandsInFlight.get(id);
            commandsInFlight.remove(id);
            CommandResult r = new CommandResult();
            r.requestId = id;
            r.type = cmd != null ? cmd.type : 0;
            r.phase = CommandResult.PHASE_REVERTED;
            r.reasonCode = CommandResult.REASON_LOST;
            r.reason = why;
            r.atMs = System.currentTimeMillis();
            cb.onCommandResult(r);
        }
    }

    // ── Worker thread ────────────────────────────────────────────────────────────────────────────────────────────

    private final Runnable doConnect = new Runnable() {
        @Override
        public void run() {
            boolean first = !wanted;
            wanted = true;
            if (first) loadCacheAsync();
            ensureBound();
            if (attached) setState(State.CONNECTED, REASON_NONE);
        }
    };

    private final Runnable doDisconnect = new Runnable() {
        @Override
        public void run() {
            wanted = false;
            worker.removeCallbacks(retryBind);
            worker.removeCallbacks(pollCore);
            worker.removeCallbacks(stallCheck);
            worker.removeCallbacks(saveCache);
            worker.removeCallbacks(brokerGrace);
            if (core != null && attached) {
                try {
                    core.detach(callback);
                } catch (RemoteException | RuntimeException ignored) {
                    // Core is gone; nothing to detach.
                }
            }
            dropCore();
            if (broker != null) {
                try {
                    broker.unlisten(brokerListener);
                } catch (RemoteException | RuntimeException ignored) {
                    // The main app is gone.
                }
                broker = null;
            }
            unbind();
            saveCacheNow();
            final long sent = lastSentId;
            main.post(() -> failCommands(sent, "disconnected"));
            setState(State.DISCONNECTED, REASON_STOPPED);
        }
    };

    private final Runnable retryBind = this::ensureBound;

    private final Runnable pollCore = new Runnable() {
        @Override
        public void run() {
            if (!wanted || attached) return;
            if (core != null) {
                attach();
                return;
            }
            IRailsBroker b = broker;
            if (b == null) {
                ensureBound();
                return;
            }
            IBinder offered = null;
            try {
                offered = b.rails();
            } catch (RemoteException | RuntimeException brokerGone) {
                // onServiceDisconnected follows.
            }
            onCoreOffered(offered);
        }
    };

    private final Runnable stallCheck = new Runnable() {
        @Override
        public void run() {
            if (!wanted || !attached) return;
            if (SystemClock.uptimeMillis() - lastFeedAt > STALL_MS) {
                // The feed went quiet without a death notice (core dropped this client): attach again.
                attached = false;
                attach();
            }
            if (attached) worker.postDelayed(this, STALL_CHECK_MS);
        }
    };

    private final Runnable saveCache = new Runnable() {
        @Override
        public void run() {
            saveCacheNow();
            if (wanted && attached) worker.postDelayed(this, CACHE_SAVE_MS);
        }
    };

    // The broker disconnected and did not come back: bind afresh.
    private final Runnable brokerGrace = () -> {
        if (wanted && broker == null && bound) {
            unbind();
            ensureBound();
        }
    };

    private final Runnable trafficOn = () -> setTraffic(true);
    private final Runnable trafficOff = () -> setTraffic(false);

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            runOnWorker(() -> onBrokerConnected(service));
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            runOnWorker(RailsClient.this::onBrokerDisconnected);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            runOnWorker(RailsClient.this::onBrokerDead);
        }

        @Override
        public void onNullBinding(ComponentName name) {
            runOnWorker(RailsClient.this::onBrokerDead);
        }
    };

    private void runOnWorker(Runnable r) {
        if (Looper.myLooper() == worker.getLooper()) r.run();
        else worker.post(r);
    }

    private void ensureBound() {
        if (!wanted || bound) return;
        worker.removeCallbacks(retryBind);
        PackageManager pm = app.getPackageManager();
        int signer;
        try {
            signer = pm.checkSignatures(app.getPackageName(), RailsContract.CORE_PACKAGE);
        } catch (RuntimeException unavailable) {
            signer = PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
        }
        if (signer == PackageManager.SIGNATURE_UNKNOWN_PACKAGE) {
            setState(State.CONNECTING, REASON_BROKER_UNAVAILABLE);
            worker.postDelayed(retryBind, backoff(bindAttempts++));
            return;
        }
        if (signer != PackageManager.SIGNATURE_MATCH && !trusted(pm)) {
            setState(State.CONNECTING, REASON_REFUSED);
            worker.postDelayed(retryBind, REFUSED_RETRY_MS);
            return;
        }
        Intent intent = new Intent().setComponent(
                new ComponentName(RailsContract.CORE_PACKAGE, RailsContract.BROKER_SERVICE));
        boolean ok;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ok = app.bindService(intent, Context.BIND_AUTO_CREATE, workerExecutor, connection);
            } else {
                ok = app.bindService(intent, connection, Context.BIND_AUTO_CREATE);
            }
        } catch (RuntimeException refused) {
            ok = false;
        }
        bound = true;
        if (!ok) {
            unbind();
            setState(State.CONNECTING, REASON_BROKER_UNAVAILABLE);
            worker.postDelayed(retryBind, backoff(bindAttempts++));
            return;
        }
        if (core == null) setState(State.CONNECTING, REASON_BINDING);
    }

    /** lv2-contribcore: the app's {@link CoreTrust} says core may be bound although it is signed otherwise. */
    private boolean trusted(PackageManager pm) {
        CoreTrust t = coreTrust;
        if (t == null) return false;
        try {
            return t.trusts(pm);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void unbind() {
        if (!bound) return;
        bound = false;
        try {
            app.unbindService(connection);
        } catch (RuntimeException notBound) {
            // Already unbound by the system.
        }
    }

    private void onBrokerConnected(IBinder service) {
        if (!wanted) return;
        worker.removeCallbacks(brokerGrace);
        bindAttempts = 0;
        IRailsBroker b = IRailsBroker.Stub.asInterface(service);
        broker = b;
        IBinder offered = null;
        try {
            b.listen(brokerListener);
            offered = b.rails();
        } catch (RemoteException | RuntimeException brokerGone) {
            // onServiceDisconnected follows.
        }
        onCoreOffered(offered);
    }

    private void onBrokerDisconnected() {
        broker = null;
        // The core connection does not depend on the main app's process; keep it. The system rebinds the broker
        // when the app restarts; if it does not, bind afresh.
        worker.removeCallbacks(brokerGrace);
        worker.postDelayed(brokerGrace, BROKER_RECONNECT_GRACE_MS);
        if (core == null) setState(State.CONNECTING, REASON_BINDING);
    }

    private void onBrokerDead() {
        broker = null;
        unbind();
        if (!wanted) return;
        if (core == null) setState(State.CONNECTING, REASON_BROKER_UNAVAILABLE);
        worker.removeCallbacks(retryBind);
        worker.postDelayed(retryBind, backoff(bindAttempts++));
    }

    private void onCoreOffered(@Nullable IBinder offered) {
        if (!wanted) return;
        if (offered == null) {
            // A broker that restarted may not know core yet; a live core stays in use until its own death notice.
            if (core == null) {
                setState(State.CONNECTING, workerReason == REASON_CORE_DIED ? REASON_CORE_DIED : REASON_CORE_ABSENT);
                schedulePoll();
            }
            return;
        }
        if (offered == coreBinder) {
            if (!attached) attach();
            return;
        }
        dropCore();
        try {
            offered.linkToDeath(coreDeath, 0);
        } catch (RemoteException alreadyDead) {
            setState(State.CONNECTING, REASON_CORE_DIED);
            schedulePoll();
            return;
        }
        coreBinder = offered;
        core = ILauncherRails.Stub.asInterface(offered);
        attach();
    }

    private void attach() {
        ILauncherRails c = core;
        if (c == null || !wanted) return;
        int flags = RailsContract.FLAG_SNAPSHOTS | (trafficWanted ? RailsContract.FLAG_TRAFFIC : 0);
        int status;
        try {
            status = c.attach(callback, RailsContract.VERSION, flags);
        } catch (RemoteException | RuntimeException dead) {
            onCoreDead();
            return;
        }
        worker.removeCallbacks(pollCore);
        if (status == RailsContract.STATUS_OK) {
            attached = true;
            coreAttempts = 0;
            lastFeedAt = SystemClock.uptimeMillis();
            setState(State.CONNECTED, REASON_NONE);
            fetchExtensions.run();
            worker.removeCallbacks(stallCheck);
            worker.postDelayed(stallCheck, STALL_CHECK_MS);
            worker.removeCallbacks(saveCache);
            worker.postDelayed(saveCache, CACHE_SAVE_MS);
            return;
        }
        attached = false;
        if (status == RailsContract.STATUS_REFUSED || status == RailsContract.STATUS_INCOMPATIBLE) {
            setState(State.CONNECTING,
                    status == RailsContract.STATUS_REFUSED ? REASON_REFUSED : REASON_INCOMPATIBLE);
            worker.postDelayed(pollCore, REFUSED_RETRY_MS);
        } else {
            setState(State.CONNECTING, REASON_CORE_ABSENT);
            schedulePoll();
        }
    }

    private void onCoreDeathNotice() {
        worker.post(checkCore);
    }

    private final Runnable checkCore = this::checkCoreAlive;

    private void checkCoreAlive() {
        IBinder b = coreBinder;
        if (b != null && !b.isBinderAlive()) onCoreDead();
    }

    private void onCoreDead() {
        dropCore();
        saveCacheNow();
        final long sent = lastSentId;
        main.post(() -> failCommands(sent, "core connection lost"));
        if (!wanted) return;
        setState(State.CONNECTING, REASON_CORE_DIED);
        schedulePoll();
    }

    private void dropCore() {
        IBinder b = coreBinder;
        if (b != null) {
            try {
                b.unlinkToDeath(coreDeath, 0);
            } catch (RuntimeException notLinked) {
                // Its death notice already ran.
            }
        }
        coreBinder = null;
        core = null;
        if (!extensionNames.isEmpty()) main.post(dropExtensions);
        attached = false;
        worker.removeCallbacks(stallCheck);
        worker.removeCallbacks(saveCache);
    }

    private void schedulePoll() {
        worker.removeCallbacks(pollCore);
        worker.postDelayed(pollCore, backoff(coreAttempts++));
    }

    private void doCommand(VehicleCommand command) {
        ILauncherRails c = core;
        int status;
        if (c == null || !attached) {
            status = -1;
        } else {
            lastSentId = Math.max(lastSentId, command.requestId);
            try {
                status = c.command(callback, command);
            } catch (RemoteException | RuntimeException dead) {
                status = -2;
            }
        }
        if (status == RailsContract.STATUS_OK) return;
        int reason;
        String text;
        switch (status) {
            case -1: reason = CommandResult.REASON_NOT_CONNECTED; text = "not connected to core"; break;
            case -2: reason = CommandResult.REASON_LOST; text = "core connection lost"; break;
            case RailsContract.STATUS_REFUSED: reason = CommandResult.REASON_REFUSED; text = "refused"; break;
            case RailsContract.STATUS_UNSUPPORTED: reason = CommandResult.REASON_UNSUPPORTED; text = "unsupported"; break;
            case RailsContract.STATUS_INVALID: reason = CommandResult.REASON_INVALID; text = "invalid"; break;
            case RailsContract.STATUS_BUSY: reason = CommandResult.REASON_BUSY; text = "busy"; break;
            default: reason = CommandResult.REASON_NOT_CONNECTED; text = RailsContract.statusName(status); break;
        }
        CommandResult r = CommandResult.of(command, CommandResult.PHASE_REVERTED, reason, text);
        main.post(() -> deliverResult(r));
    }

    private void wantExtension(String name, boolean want) {
        if (!want) {
            extensionNames.remove(name);
        } else if (extensionNames.add(name) && attached) {
            fetchExtension(name);
        }
    }

    private final Runnable fetchExtensions = new Runnable() {
        @Override
        public void run() {
            for (int i = extensionNames.size() - 1; i >= 0 && attached; i--) fetchExtension(extensionNames.valueAt(i));
        }
    };

    private void fetchExtension(String name) {
        ILauncherRails c = core;
        if (c == null || !attached) return;
        IBinder b;
        try {
            b = c.extension(name);
        } catch (RemoteException | RuntimeException dead) {
            onCoreDead();
            return;
        }
        main.post(() -> deliverExtension(name, b));
    }

    private void deliverExtension(String name, @Nullable IBinder b) {
        ArrayList<ExtensionListener> list = extensionListeners.get(name);
        if (list == null) return;
        if (extensionsOnMain.containsKey(name) && extensionsOnMain.get(name) == b) return;
        extensionsOnMain.put(name, b);
        for (ExtensionListener l : list.toArray(new ExtensionListener[0])) l.onExtension(name, b);
    }

    private final Runnable dropExtensions = new Runnable() {
        @Override
        public void run() {
            for (int i = extensionsOnMain.size() - 1; i >= 0; i--) {
                String name = extensionsOnMain.keyAt(i);
                IBinder was = extensionsOnMain.valueAt(i);
                extensionsOnMain.removeAt(i);
                if (was == null) continue;
                ArrayList<ExtensionListener> list = extensionListeners.get(name);
                if (list == null) continue;
                for (ExtensionListener l : list.toArray(new ExtensionListener[0])) l.onExtension(name, null);
            }
        }
    };

    private void setTraffic(boolean on) {
        trafficWanted = on;
        ILauncherRails c = core;
        if (c == null || !attached) return;
        try {
            c.setTrafficEnabled(callback, on);
        } catch (RemoteException | RuntimeException dead) {
            onCoreDead();
        }
    }

    private void setState(State s, int reason) {
        if (workerState == s && workerReason == reason) return;
        workerState = s;
        workerReason = reason;
        main.post(() -> deliverState(s, reason));
    }

    private void loadCacheAsync() {
        boolean load;
        synchronized (lock) {
            load = !cacheTried && !liveSeen;
            cacheTried = true;
        }
        if (!load) return;
        VehicleSnapshot cached = new VehicleSnapshot();
        if (!SnapshotCache.load(cacheFile, cached)) return;
        synchronized (lock) {
            if (liveSeen) return;
            pending.copyFrom(cached, VehicleSnapshot.GROUPS_ALL);
            pending.seq = cached.seq;
            pending.atMs = cached.atMs;
            pendingMask |= VehicleSnapshot.GROUPS_ALL;
            pendingLive = false;
            if (!snapshotPosted) {
                snapshotPosted = true;
                main.post(deliverSnapshot);
            }
        }
    }

    private void saveCacheNow() {
        synchronized (lock) {
            if (!liveSeen || !dirtySinceSave) return;
            saveScratch.copyFrom(pending, VehicleSnapshot.GROUPS_ALL);
            saveScratch.seq = pending.seq;
            saveScratch.atMs = pending.atMs;
            dirtySinceSave = false;
        }
        SnapshotCache.save(cacheFile, saveScratch);
    }

    private static long backoff(int attempt) {
        long d = BACKOFF_MIN_MS << Math.min(attempt, 5);
        return Math.min(d, BACKOFF_MAX_MS);
    }
}

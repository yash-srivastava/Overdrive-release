package com.overdrive.app.rails.widgets;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.host.RailsExtensions;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.RailsContract;
import com.overdrive.rails.widgets.IRailsWidgets;
import com.overdrive.rails.widgets.IWidgetsCallback;
import com.overdrive.rails.widgets.WidgetDocInfo;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Core's "widgets" rails extension ({@link IRailsWidgets}): what the launcher's home widgets need beyond the vehicle
 * snapshot, served from core's own stores, with the actions only core can do.
 *
 * <p>Feed: while a launcher is attached, a worker reads each section on its own period (the charging session every
 * 5 s while the charging screen is up, the trip every 10 s, the schedules and seats every half minute or so, the
 * climate bookings from the cloud every 15 min, the weather cache every few seconds, the dashcam recording every
 * second) and sends only the sections that changed, one way. While ACC is off and the panel is dark (RailsHost.dark)
 * it reads every 5 s, and everything at once when the panel lights. With no client, nothing runs. The forecast itself is refreshed
 * only while a launcher shows a weather card ({@link WidgetsContract#INTEREST_WEATHER}), and its air quality only while
 * the card shows that too ({@link WidgetsContract#INTEREST_AIR}, lv2-aqi). The Widget Builder readings the home's own
 * car feed lacks (the pedals and motor speeds, RoadSense's hazard, the terrain) are read once a second, and only for the
 * groups a widget on screen reads ({@link WidgetsContract#INTEREST_SIGNALS}, lv2-widgetkeys). While a launcher shows the
 * car's power ({@link WidgetsContract#INTEREST_POWER}, lv2-power), the rails read it live. The joined Wi-Fi network is
 * read every couple of seconds, off this worker, only while a launcher's Connections dropdown is open
 * ({@link WidgetsContract#INTEREST_CONNECTIONS}, lv2-conn). Car values (contract 8): the readings only core has of
 * the keys the Homes' Car value tiles show ({@link CarValues}), read once each, sent as changes; nothing while none
 * are asked. Car controls run through their automation actions ({@link CarControlRunner}) on the action thread. The car's
 * audio sources (audiosrc) come from core's one audio-source model ({@link AudioSection}), which follows the car only
 * while a launcher shows a Music card ({@link WidgetsContract#INTEREST_AUDIO}). Widget
 * Builder docs: an index and one doc per call, so no transaction grows large; a change of the store's version or of the
 * app's language is announced. updnotice: the newer OverDrive release core offers the home's update notice, with its
 * install's progress ({@link UpdateControls}), is read again at once when either changes; its install runs on its own
 * thread ("RailsWidgetsUpdate"), as its start waits for the release check.
 *
 * <p>Attaching also makes sure the launcher's media listener is allowed: core runs {@code cmd notification
 * allow_listener} as the shell once, and journals it under the scratch root.
 *
 * <p>Threads: binder threads only check the caller and post; "RailsWidgets" reads and sends; "RailsWidgetsAct" runs
 * the actions, which can block (a seat move takes seconds); "RailsWidgetsNet" reads the joined network (lv2-conn).
 */
public final class WidgetsHost extends IRailsWidgets.Stub {
    private static final String TAG = "LauncherWidgets";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static final long TICK_MS = 1_000L;
    private static final long TRIP_MS = 10_000L;
    private static final long CHARGE_FAST_MS = 5_000L;
    private static final long CHARGE_MS = 30_000L;
    private static final long DEPART_MS = 60_000L;
    private static final long BOOKINGS_MS = 15 * 60_000L;
    private static final long RANGE_MS = 60_000L;
    /** The learned range again while it can't be told yet after a start. */
    private static final long RANGE_RETRY_MS = 3_000L;
    /** lv2-units: the display units (in RANGE), so a change in OverDrive's settings shows at once. */
    private static final long UNITS_MS = 2_000L;
    private static final long PLACES_MS = 60_000L;
    private static final long SHORTCUTS_MS = 10_000L;
    private static final long SEATS_MS = 30_000L;
    private static final long DOCS_MS = 3_000L;
    /** lv2-weather: the weather cache (memory only; the fetch runs on its own thread when due). */
    private static final long WEATHER_MS = 5_000L;
    /** The dashcam recording: a few field reads and the cached settings, so a change shows within a second. */
    private static final long RECORDING_MS = 1_000L;
    /** RailsHost.dark (ACC off, panel dark): the sections are read this often. */
    private static final long DARK_MS = 5_000L;
    private static final int MAX_CLIENTS = 4;

    private static WidgetsHost instance;

    /** Starts the extension with the daemon (after the rails). Returns at once and never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            WidgetsHost h = new WidgetsHost();
            h.begin();
            instance = h;
            com.overdrive.app.updater.UpdateNotice.setListener(h::updateChanged); // updnotice
            RailsExtensions.register(WidgetsContract.EXTENSION, h);
            logger.info("Widgets extension up");
        } catch (Throwable t) {
            logger.warn("Widgets extension unavailable: " + t);
        }
    }

    /** Stops it (daemon shutdown). Non-blocking. */
    public static synchronized void stop(String why) {
        WidgetsHost h = instance;
        instance = null;
        if (h == null) return;
        com.overdrive.app.updater.UpdateNotice.setListener(null); // updnotice
        try {
            RailsExtensions.unregister(WidgetsContract.EXTENSION, h);
            h.end(why);
        } catch (Throwable t) {
            logger.warn("Widgets extension stop: " + t);
        }
    }

    private final HandlerThread thread = com.overdrive.app.daemon.DaemonThreads.handlerThread("RailsWidgets",
            com.overdrive.app.daemon.DaemonThreads.Work.TELEMETRY);
    private Handler worker;
    private final ExecutorService actions = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RailsWidgetsAct");
        t.setDaemon(true);
        return t;
    });
    // updnotice: the install's start waits up to ~20 s for the release check, so never on the action thread
    private final ExecutorService updates = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RailsWidgetsUpdate");
        t.setDaemon(true);
        return t;
    });
    private final WidgetsSources sources = new WidgetsSources(logger);
    // car values and controls (contract 8): the worker reads the values, the action thread runs the controls
    private final CarValues values = new CarValues(CarValues.DAEMON);
    private final CarControlRunner controls = new CarControlRunner(CarControlRunner.DAEMON);
    private volatile boolean ended;
    // lv2-conn: the joined network's read can run bounded shell probes for seconds: on its own thread, never the worker's
    private final ExecutorService netReads = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RailsWidgetsNet");
        t.setDaemon(true);
        return t;
    });
    private final RadioControls.Feed links = new RadioControls.Feed(RadioControls.NETWORK, netReads,
            () -> { if (!ended) worker.post(() -> readAll(false)); });
    // audiosrc: the car's audio sources, from core's one model; a change is read at once (not at the next tick)
    private final AudioSection audio = new AudioSection(com.overdrive.app.audio.source.AudioSourceHub.get(), this::audioChanged);

    // ── worker thread ────────────────────────────────────────────────────────────────────────────────────────────
    private final ArrayList<Client> clients = new ArrayList<>();
    private final WidgetsState sent = new WidgetsState();
    private final WidgetsState scratch = new WidgetsState();
    private boolean primed;
    private boolean ticking;
    private long seq;
    private long tripAt, chargeAt, departAt, bookingsAt, rangeAt, placesAt, shortcutsAt, seatsAt, docsAt;
    private long unitsAt; // lv2-units
    private long weatherAt; // lv2-weather
    private long recordingAt;
    private long darkReadAt;
    private boolean wasDark;
    private long docsVersion = Long.MIN_VALUE;
    @Nullable private String docsLang;
    private int interest;
    private int signalsLogged; // lv2-widgetkeys
    private boolean powerLogged; // lv2-power
    private boolean airVentsLogged; // climate-vents

    private final class Client implements IBinder.DeathRecipient {
        final IWidgetsCallback callback;
        final int uid;
        /** lv2-aqi: the contract version it attached with (what its interest bits can say). */
        int version;
        int interest;
        /** Car values: the catalog keys its Home shows now that core reads (WidgetsContract.valueKeysOf). */
        String[] valueKeys = new String[0];

        Client(IWidgetsCallback callback, int uid, int version, int interest) {
            this.callback = callback;
            this.uid = uid;
            this.version = version;
            this.interest = interest;
        }

        @Override
        public void binderDied() {
            worker.post(() -> drop(this, "died"));
        }
    }

    private WidgetsHost() {}

    private void begin() {
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    private void end(String why) {
        ended = true;
        worker.post(() -> {
            for (Client c : clients.toArray(new Client[0])) drop(c, "stopping");
            audio.stop(); // audiosrc
            ticking = false;
            worker.removeCallbacksAndMessages(null);
            thread.quitSafely();
        });
        actions.shutdownNow();
        updates.shutdownNow(); // updnotice
        netReads.shutdownNow();
        logger.info("Widgets extension stopped (" + why + ")");
    }

    // ── IRailsWidgets (binder threads) ───────────────────────────────────────────────────────────────────────────

    @Override
    public int version() {
        return RailsExtensions.callerAllowed("widgets.version") ? WidgetsContract.VERSION : RailsContract.STATUS_REFUSED;
    }

    @Override
    public int attach(IWidgetsCallback callback, int clientVersion, int interest) {
        if (!RailsExtensions.callerAllowed("widgets.attach")) return RailsContract.STATUS_REFUSED;
        if (callback == null || ended) return RailsContract.STATUS_INVALID;
        final int uid = getCallingUid();
        worker.post(() -> addClient(callback, uid, clientVersion, interest));
        return RailsContract.STATUS_OK;
    }

    @Override
    public void setInterest(IWidgetsCallback callback, int interest) {
        if (!RailsExtensions.callerAllowed("widgets.interest") || callback == null) return;
        worker.post(() -> {
            Client c = find(callback);
            if (c == null) return;
            c.interest = interest;
            updateInterest();
        });
    }

    @Override
    public void detach(IWidgetsCallback callback) {
        if (!RailsExtensions.callerAllowed("widgets.detach") || callback == null) return;
        worker.post(() -> {
            Client c = find(callback);
            if (c != null) drop(c, "detached");
        });
    }

    @Override
    public List<WidgetDocInfo> docIndex() {
        if (!RailsExtensions.callerAllowed("widgets.docIndex")) return null;
        return WidgetDocs.index();
    }

    @Override
    public String docJson(String id) {
        if (!RailsExtensions.callerAllowed("widgets.docJson")) return null;
        return WidgetDocs.json(id);
    }

    // lv2-fixmisc: the launcher's shortcut picker lists what the glass widgets' chooser lists
    @Override
    public String automationsJson() {
        if (!RailsExtensions.callerAllowed("widgets.automationsJson")) return null;
        try {
            return com.overdrive.app.automation.Automations.listForShortcuts().toString();
        } catch (Throwable t) {
            return null;
        }
    }

    // car values: the keys a Home shows now; core reads the union, once each
    @Override
    public void setValueKeys(IWidgetsCallback callback, String[] keys) {
        if (!RailsExtensions.callerAllowed("widgets.valueKeys") || callback == null) return;
        final String[] k = WidgetsContract.valueKeysOf(keys);
        worker.post(() -> {
            Client c = find(callback);
            if (c == null) return;
            c.valueKeys = k;
            updateValueKeys();
        });
    }

    // car controls: this car's, by the catalog's ids
    @Override
    public String controlsJson() {
        if (!RailsExtensions.callerAllowed("widgets.controlsJson")) return null;
        try {
            return controls.json();
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public int runControl(IWidgetsCallback callback, long requestId, String id, int arg) {
        if (!RailsExtensions.callerAllowed("widgets.runControl")) return RailsContract.STATUS_REFUSED;
        if (callback == null || ended) return RailsContract.STATUS_INVALID;
        if (!WidgetsContract.validKey(id) || com.overdrive.glasskit.car.CarControls.INSTANCE.of(id) == null) {
            return RailsContract.STATUS_UNSUPPORTED;
        }
        try {
            actions.execute(() -> runControlAction(callback, requestId, id, arg));
        } catch (RuntimeException rejected) {
            return RailsContract.STATUS_UNAVAILABLE;
        }
        return RailsContract.STATUS_OK;
    }

    // lv2-sentry: the Sentry card's still of today's latest event, read-only; the name is checked, never a path
    @Override
    public android.os.ParcelFileDescriptor sentryStill(String eventId) {
        if (!RailsExtensions.callerAllowed("widgets.sentryStill")) return null;
        if (!WidgetsContract.validEventId(eventId)) return null;
        return SentryStills.get().open(eventId);
    }

    @Override
    public int act(IWidgetsCallback callback, long requestId, int action, int arg, String text) {
        if (!RailsExtensions.callerAllowed("widgets.act")) return RailsContract.STATUS_REFUSED;
        if (callback == null || ended) return RailsContract.STATUS_INVALID;
        if (!validAction(action, arg, text)) return RailsContract.STATUS_INVALID;
        try {
            (UpdateControls.handles(action) ? updates : actions).execute(() -> runAction(callback, requestId, action, arg, text));
        } catch (RuntimeException rejected) {
            return RailsContract.STATUS_UNAVAILABLE;
        }
        return RailsContract.STATUS_OK;
    }

    // ── clients and the feed (worker thread) ─────────────────────────────────────────────────────────────────────

    private void addClient(IWidgetsCallback callback, int uid, int version, int interest) {
        Client c = find(callback);
        if (c == null) {
            if (clients.size() >= MAX_CLIENTS) drop(clients.get(0), "replaced");
            c = new Client(callback, uid, version, interest);
            try {
                callback.asBinder().linkToDeath(c, 0);
            } catch (RemoteException dead) {
                return;
            }
            clients.add(c);
            logger.info("Widgets client attached: uid " + uid);
            // the launcher's media listener: allowed once, as the shell, and journalled
            actions.execute(ListenerGrant::ensure);
        } else {
            c.version = version;
            c.interest = interest;
        }
        updateInterest();
        // everything now, to this client
        readAll(true);
        sendFull(c);
        if (!ticking) {
            ticking = true;
            worker.postDelayed(tick, TICK_MS);
        }
    }

    private void drop(Client c, String why) {
        if (!clients.remove(c)) return;
        try {
            c.callback.asBinder().unlinkToDeath(c, 0);
        } catch (RuntimeException ignored) {
            // already gone
        }
        logger.info("Widgets client " + why + ": uid " + c.uid);
        updateInterest();
        updateValueKeys();
        if (clients.isEmpty()) {
            ticking = false;
            worker.removeCallbacks(tick);
        }
    }

    @Nullable
    private Client find(IWidgetsCallback cb) {
        IBinder b = cb.asBinder();
        for (Client c : clients) if (c.callback.asBinder() == b) return c;
        return null;
    }

    private void updateInterest() {
        int i = 0;
        for (Client c : clients) i |= WidgetsContract.interestOf(c.version, c.interest); // lv2-aqi: an older client's card shows the air
        // lv2-aqi: the owner showed the air quality again: core's next look at the card fetches it if it is due
        if ((i & WidgetsContract.INTEREST_AIR) != 0 && (interest & WidgetsContract.INTEREST_AIR) == 0) weatherAt = 0L;
        if ((i & WidgetsContract.INTEREST_CHARGING) != 0 && (interest & WidgetsContract.INTEREST_CHARGING) == 0) chargeAt = 0L;
        // lv2-weather: a card came into sight: look at the cache (and kick a due refresh) on the next tick
        if ((i & WidgetsContract.INTEREST_WEATHER) != 0 && (interest & WidgetsContract.INTEREST_WEATHER) == 0) weatherAt = 0L;
        // lv2-widgetkeys: which readings the home's widgets have core make, once per new set (not at every show and hide)
        int signals = i & WidgetsContract.INTEREST_SIGNALS;
        if (signals != 0 && signals != signalsLogged) {
            signalsLogged = signals;
            logger.info("Widgets: the home's Widget Builder widgets read"
                    + ((signals & WidgetsContract.INTEREST_SIGNALS_PEDALS) != 0 ? " pedals" : "")
                    + ((signals & WidgetsContract.INTEREST_SIGNALS_ROAD) != 0 ? " road" : "")
                    + ((signals & WidgetsContract.INTEREST_SIGNALS_TERRAIN) != 0 ? " terrain" : "")
                    + ": core reads them while they show");
        }
        // lv2-power: a launcher shows the car's power (a Power or Drive card in sight): the rails read it live
        boolean power = (i & WidgetsContract.INTEREST_POWER) != 0;
        if (power && !powerLogged) {
            powerLogged = true;
            logger.info("Widgets: the home shows the car's power: the rails read it live while the car is on");
        }
        com.overdrive.app.rails.host.RailsHost.setPowerShown(power);
        // climate-vents: a climate panel is open: the rails read the air vents while it is and the car is on
        boolean vents = (i & WidgetsContract.INTEREST_AIR_VENTS) != 0;
        if (vents && !airVentsLogged) {
            airVentsLogged = true;
            logger.info("Widgets: a climate panel shows the air vents: the rails read them while it is open and the car is on");
        }
        com.overdrive.app.rails.host.RailsHost.setAirVentsShown(vents);
        com.overdrive.app.rails.host.RailsHost.setLightsShown((i & WidgetsContract.INTEREST_LIGHTS) != 0); // lights
        audio.interest(i); // audiosrc: the hub follows the car while a Music card is in sight
        interest = i;
    }

    /** Car values: the keys every client asks for together; a new set is read and sent at once, whole. */
    private void updateValueKeys() {
        java.util.LinkedHashSet<String> union = new java.util.LinkedHashSet<>();
        for (Client c : clients) java.util.Collections.addAll(union, c.valueKeys);
        if (!values.setKeys(union.toArray(new String[0]))) return;
        String[] k = values.keys();
        if (k.length != valuesLogged) {
            valuesLogged = k.length;
            logger.info("Widgets: the Home's Car value tiles read " + k.length + " of core's readings"
                    + (k.length > 0 ? " (builder groups 0x" + Integer.toHexString(values.builderGroups()) + ")" : ""));
        }
        if (primed) readAll(false);
    }

    private int valuesLogged = -1;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!ticking || ended) return;
            try {
                long now = SystemClock.uptimeMillis();
                boolean dark = com.overdrive.app.rails.host.RailsHost.dark();
                // ACC off, panel dark: every DARK_MS; everything at once when the panel lights or ACC comes on
                if (!dark || due(now, darkReadAt, DARK_MS)) {
                    darkReadAt = now;
                    readAll(wasDark && !dark);
                    checkDocs();
                }
                wasDark = dark;
            } catch (Throwable t) {
                logger.warn("Widgets feed tick failed: " + t);
            }
            worker.postDelayed(this, TICK_MS);
        }
    };

    /** Reads the sections that are due ([all]: every one) and sends what changed. */
    private void readAll(boolean all) {
        long now = SystemClock.uptimeMillis();
        long wall = System.currentTimeMillis();
        if (!primed) scratch.copyFrom(sent, WidgetsState.SECTIONS_ALL);
        DebugCarHooks debug = DebugCarHooks.get();
        if (debug != null && debug.active()) {
            debug.fill(scratch, wall);
            // lv2-units: OverDrive's own settings stay real under the scripted car (its scene names the car's °C or °F)
            sources.settingsUnits(scratch);
            // lv2-weather: the weather is the real one for the emulator's position, not the scripted car's
            sources.weather(scratch, (interest & WidgetsContract.INTEREST_WEATHER) != 0,
                    (interest & WidgetsContract.INTEREST_AIR) != 0, wall);
            // the dashcam recording is core's own, not the scripted car's
            if (all || due(now, recordingAt, RECORDING_MS)) {
                recordingAt = now;
                RecordingControls.fill(RecordingControls.DAEMON, scratch);
            }
            // lv2-conn: the head unit's own radios and network, not the scripted car's
            links.fill(scratch, (interest & WidgetsContract.INTEREST_CONNECTIONS) != 0, now);
            // lv2-widgetkeys: the scripted car's pedals, terrain and hazards, for the groups asked (fill emptied the rest)
            int signals = interest & WidgetsContract.INTEREST_SIGNALS;
            if (signals != 0) debug.signals(scratch, signals, now);
            audio.fill(scratch); // audiosrc: the head unit's own audio, not the scripted car's
            UpdateControls.fill(UpdateControls.DAEMON, scratch); // updnotice: core's own offer, not the scripted car's
        } else {
            boolean charging = (interest & WidgetsContract.INTEREST_CHARGING) != 0;
            if (all || due(now, tripAt, TRIP_MS)) { tripAt = now; sources.trip(scratch); }
            if (all || due(now, chargeAt, charging ? CHARGE_FAST_MS : CHARGE_MS)) { chargeAt = now; sources.charge(scratch, wall); }
            if (all || due(now, departAt, DEPART_MS)) {
                departAt = now;
                boolean cloud = bookingsAt == 0L || now - bookingsAt >= BOOKINGS_MS;
                if (cloud) bookingsAt = now;
                sources.depart(scratch, cloud, wall);
            }
            if (all || due(now, rangeAt, RANGE_MS)) {
                unitsAt = now;
                rangeAt = sources.range(scratch) ? now : now - RANGE_MS + RANGE_RETRY_MS;
            }
            if (due(now, unitsAt, UNITS_MS)) { unitsAt = now; sources.units(scratch); } // lv2-units
            if (all || due(now, placesAt, PLACES_MS)) { placesAt = now; sources.places(scratch); }
            if (all || due(now, shortcutsAt, SHORTCUTS_MS)) { shortcutsAt = now; sources.shortcuts(scratch); }
            if (all || due(now, seatsAt, SEATS_MS)) { seatsAt = now; sources.seats(scratch); }
            if (all || due(now, weatherAt, WEATHER_MS)) { // lv2-weather
                weatherAt = now;
                sources.weather(scratch, (interest & WidgetsContract.INTEREST_WEATHER) != 0,
                        (interest & WidgetsContract.INTEREST_AIR) != 0, wall); // lv2-aqi
            }
            if (all || due(now, recordingAt, RECORDING_MS)) {
                recordingAt = now;
                RecordingControls.fill(RecordingControls.DAEMON, scratch);
            }
            // lv2-conn: which radios core switches, and the joined network while a Connections dropdown is open
            links.fill(scratch, (interest & WidgetsContract.INTEREST_CONNECTIONS) != 0, now);
            // lv2-widgetkeys: the home's Widget Builder readings its own car feed lacks, every tick (the live rate) while
            // a widget on screen reads them; once more to empty them when that stops; otherwise nothing at all
            int signals = interest & WidgetsContract.INTEREST_SIGNALS;
            if (signals != 0 || scratch.signalCount != 0) sources.signals(scratch, signals);
            audio.fill(scratch); // audiosrc: what the hub decided last, while a Music card is in sight
            UpdateControls.fill(UpdateControls.DAEMON, scratch); // updnotice: a field read while nothing is offered
        }
        // car values go as changes, below, never by comparing whole sections
        int mask = (primed ? scratch.differingSections(sent) : WidgetsState.SECTIONS_ALL) & ~WidgetsState.SECTION_VALUES;
        primed = true;
        java.util.Map<String, Object> changedValues = null;
        values.setControls(controls.version());
        if (values.active()) {
            changedValues = values.poll(now, debug != null && debug.active() ? debug : null);
            if (changedValues != null) mask |= WidgetsState.SECTION_VALUES;
        }
        if (mask == 0) return;
        sent.copyFrom(scratch, mask & ~WidgetsState.SECTION_VALUES);
        if (changedValues != null) sent.putValues(changedValues, values.takeFull(), values.controls());
        sent.seq = ++seq;
        sent.atMs = wall;
        sent.changed = mask;
        for (Client c : clients.toArray(new Client[0])) send(c, sent);
    }

    /** audiosrc, the hub's thread: its state changed while a launcher asks for it: the feed reads it now. */
    private void audioChanged() {
        if (!ended) worker.post(() -> { if (primed) readAll(false); });
    }

    /** updnotice, any thread: the update offer or its install's progress changed: the feed reads it now. */
    private void updateChanged() {
        Handler w = worker;
        if (!ended && w != null) w.post(() -> { if (primed) readAll(false); });
    }

    private void sendFull(Client c) {
        int was = sent.changed;
        // car values: the whole set, for a client that just attached
        sent.putValues(values.current(), true, values.controls());
        sent.changed = WidgetsState.SECTIONS_ALL;
        send(c, sent);
        sent.changed = was;
    }

    private void send(Client c, WidgetsState s) {
        try {
            c.callback.onState(s);
        } catch (RemoteException dead) {
            drop(c, "unreachable");
        }
    }

    /**
     * The Widget Builder store's version, and the app's language the ready-made widgets' words and names follow: a
     * move is announced to every client.
     */
    private void checkDocs() {
        long now = SystemClock.uptimeMillis();
        if (!due(now, docsAt, DOCS_MS)) return;
        docsAt = now;
        long v = WidgetDocs.version();
        String lang = com.overdrive.app.server.LocaleManager.get();
        if (v == docsVersion && java.util.Objects.equals(lang, docsLang)) return;
        boolean first = docsVersion == Long.MIN_VALUE;
        docsVersion = v;
        docsLang = lang;
        if (first) return;
        for (Client c : clients.toArray(new Client[0])) {
            try {
                c.callback.onDocsChanged(v);
            } catch (RemoteException dead) {
                drop(c, "unreachable");
            }
        }
    }

    /** Read everything on the next tick (an action changed something). */
    private void refreshSoon() {
        worker.post(() -> {
            tripAt = chargeAt = departAt = shortcutsAt = seatsAt = recordingAt = 0L;
            readAll(false);
        });
    }

    private static boolean due(long now, long at, long period) {
        return at == 0L || now - at >= period || now < at;
    }

    // ── actions (action thread) ──────────────────────────────────────────────────────────────────────────────────

    private static boolean validAction(int action, int arg, String text) {
        switch (action) {
            case WidgetsContract.ACTION_RUN_SHORTCUT:
            case WidgetsContract.ACTION_APPLY_SEAT:
                return text != null && !text.isEmpty() && text.length() <= 128;
            case WidgetsContract.ACTION_CHARGE_TARGET:
                return arg >= 50 && arg <= 100;
            case WidgetsContract.ACTION_BATTERY_WARM:
            case WidgetsContract.ACTION_SENTRY:
                return arg == 0 || arg == 1;
            case WidgetsContract.ACTION_REFRESH:
                return true;
            case WidgetsContract.ACTION_SET_SHORTCUT: // lv2-fixmisc
                return arg >= 0 && arg < com.overdrive.rails.widgets.WidgetsState.SHORTCUTS && (text == null || text.length() <= 128);
            case WidgetsContract.ACTION_RECORDING_MODE:
            case WidgetsContract.ACTION_STATUS_OVERLAY:
                return RecordingControls.valid(action, arg, text);
            case WidgetsContract.ACTION_RADIO: // lv2-conn
                return RadioControls.valid(action, arg, text);
            case WidgetsContract.ACTION_AUDIO_SOURCE: // audiosrc
                return AudioSection.valid(action, arg, text);
            case WidgetsContract.ACTION_UPDATE: // updnotice
                return UpdateControls.valid(action, arg, text);
            default:
                return false;
        }
    }

    private void runAction(IWidgetsCallback cb, long id, int action, int arg, String text) {
        long started = SystemClock.elapsedRealtime();
        String name = WidgetsContract.actionName(action);
        result(cb, id, CommandResult.PHASE_REQUESTED, CommandResult.REASON_OK, "requested");
        int phase = CommandResult.PHASE_REVERTED;
        int reason = CommandResult.REASON_FAILED;
        String why = "";
        try {
            DebugCarHooks debug = DebugCarHooks.get();
            if (UpdateControls.handles(action)) {
                // updnotice: core's own update (the app's Update button's install), for real with the debug car too
                RecordingControls.Outcome o = UpdateControls.run(UpdateControls.DAEMON, text);
                phase = o.phase;
                reason = o.reason;
                why = o.why;
            } else if (RecordingControls.handles(action)) {
                // the floating status pill's own controls: core's settings, not a car action, so for real with the
                // debug car too
                RecordingControls.Outcome o = RecordingControls.run(RecordingControls.DAEMON, action, arg, text);
                phase = o.phase;
                reason = o.reason;
                why = o.why;
            } else if (RadioControls.handles(action)) {
                // lv2-conn: the head unit's radios, not the car's: switched for real with the debug car too
                RecordingControls.Outcome o = RadioControls.run(RadioControls.DAEMON, action, arg, text);
                phase = o.phase;
                reason = o.reason;
                why = o.why;
            } else if (AudioSection.handles(action)) {
                // audiosrc: the head unit's audio source, through core's one model: for real with the debug car too
                RecordingControls.Outcome o = audio.run(text, arg);
                phase = o.phase;
                reason = o.reason;
                why = o.why;
            } else if (action == WidgetsContract.ACTION_SET_SHORTCUT) {
                // lv2-fixmisc: a setting, not a car action: saved for real with the debug car too
                String why2 = setShortcut(arg, text);
                if (why2 == null) { phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK; why = "saved"; }
                else { reason = "no such automation".equals(why2) ? CommandResult.REASON_INVALID : CommandResult.REASON_FAILED; why = why2; }
            } else if (debug != null && debug.active()) {
                debug.act(action, arg, text);
                phase = CommandResult.PHASE_CONFIRMED;
                reason = CommandResult.REASON_OK;
                why = "debug car";
            } else {
                switch (action) {
                    case WidgetsContract.ACTION_RUN_SHORTCUT: {
                        WidgetsSources.Http.call(WidgetsSources.Http.AUTOMATIONS, "POST",
                                "/api/automations/test/" + URLEncoder.encode(text, "UTF-8"), "");
                        Integer code = WidgetsSources.Http.status.get();
                        int c = code != null ? code : 500;
                        if (c >= 200 && c < 300) { phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK; why = "started"; }
                        else if (c == 404) { reason = CommandResult.REASON_INVALID; why = "no such automation"; }
                        else if (c == 403) { reason = CommandResult.REASON_BLOCKED; why = "service mode"; }
                        else why = "HTTP " + c;
                        break;
                    }
                    case WidgetsContract.ACTION_APPLY_SEAT: {
                        JSONObject r = WidgetsSources.Http.call(WidgetsSources.Http.POSITIONS, "POST",
                                "/api/positions/apply?id=" + URLEncoder.encode(text, "UTF-8"),
                                new JSONObject().put("id", text).toString());
                        boolean ok = r != null && r.optBoolean("success", false) && !r.optBoolean("needsModelAck", false);
                        if (ok) { phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK; why = "moved"; }
                        else why = r == null ? "no reply" : r.optString("error", r.optString("message", "refused"));
                        break;
                    }
                    case WidgetsContract.ACTION_CHARGE_TARGET: {
                        JSONObject r = WidgetsSources.Http.call(WidgetsSources.Http.VEHICLE, "POST", "/api/vehicle/charge-cap",
                                "{\"percent\":" + arg + "}");
                        if (r != null && r.optBoolean("success", false)) {
                            // read the limit back, as the car reports it
                            if (readBack(() -> com.overdrive.app.byd.BydDataCollector.getInstance().getChargeCapPercent() == arg, 10_000L)) {
                                phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK; why = "read back";
                            } else { reason = CommandResult.REASON_TIMEOUT; why = "the limit did not change"; }
                        } else why = r == null ? "no reply" : r.optString("error", "refused");
                        break;
                    }
                    case WidgetsContract.ACTION_BATTERY_WARM: {
                        JSONObject r = WidgetsSources.Http.call(WidgetsSources.Http.VEHICLE, "POST", "/api/vehicle/battery-heat",
                                "{\"enabled\":" + (arg == 1) + "}");
                        if (r != null && r.optBoolean("success", false)) { phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK; why = "accepted"; }
                        else {
                            String outcome = r != null ? r.optString("outcome", "") : "";
                            reason = "not_supported".equals(outcome) || "auth_required".equals(outcome) ? CommandResult.REASON_UNSUPPORTED
                                    : "blocked_driving".equals(outcome) ? CommandResult.REASON_BLOCKED : CommandResult.REASON_FAILED;
                            why = r == null ? "no reply" : r.optString("error", outcome);
                        }
                        break;
                    }
                    case WidgetsContract.ACTION_SENTRY: {
                        JSONObject r = WidgetsSources.Http.call(WidgetsSources.Http.SURVEILLANCE, "POST",
                                arg == 1 ? "/api/surveillance/enable" : "/api/surveillance/disable", "");
                        if (r != null && r.optBoolean("success", false)) {
                            phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK;
                            why = r.optBoolean("deferred", false) ? "saved; arms when the car is off" : "done";
                        } else why = r == null ? "no reply" : r.optString("error", "refused");
                        break;
                    }
                    case WidgetsContract.ACTION_REFRESH:
                        worker.post(() -> bookingsAt = 0L);
                        phase = CommandResult.PHASE_CONFIRMED; reason = CommandResult.REASON_OK; why = "refreshing";
                        break;

                    default:
                        reason = CommandResult.REASON_UNSUPPORTED;
                        break;
                }
            }
        } catch (Throwable t) {
            why = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
        }
        result(cb, id, phase, reason, why);
        logger.info("Widgets action " + name + ": " + CommandResult.phaseName(phase) + " (" + why + ") after "
                + (SystemClock.elapsedRealtime() - started) + " ms");
        refreshSoon();
    }

    /** Car controls (action thread): runs control {@code id} with {@code arg} and reports its phases, as the bar's. */
    private void runControlAction(IWidgetsCallback cb, long id, String control, int arg) {
        long started = SystemClock.elapsedRealtime();
        result(cb, id, CommandResult.PHASE_REQUESTED, CommandResult.REASON_OK, "requested");
        CarControlRunner.Outcome o = controls.run(control, arg);
        // a control's message is what its tile may say (the car's own words for a refusal, else ""); the log has why
        result(cb, id, o.phase, o.reason, o.say);
        logger.info("Widgets control " + control + ": " + CommandResult.phaseName(o.phase) + " reason " + o.reason
                + (o.say.isEmpty() ? "" : " (said)") + " after " + (SystemClock.elapsedRealtime() - started) + " ms");
        refreshSoon();
    }

    /**
     * lv2-fixmisc: writes key [slot] of the glass widgets' shortcut keys (glassWidgets.shortcuts, three entries of
     * {id, name, glyph} or null, as the widgets' own chooser writes them); null when saved, else why not.
     */
    @Nullable
    private static String setShortcut(int slot, @Nullable String id) throws Exception {
        org.json.JSONObject a = null;
        if (id != null && !id.isEmpty()) {
            org.json.JSONArray all = com.overdrive.app.automation.Automations.listForShortcuts();
            for (int i = 0; all != null && i < all.length(); i++) {
                org.json.JSONObject o = all.optJSONObject(i);
                if (o != null && id.equals(o.optString("id"))) { a = o; break; }
            }
            if (a == null) return "no such automation";
        }
        org.json.JSONObject cfg = com.overdrive.app.config.UnifiedConfigManager.loadConfig();
        org.json.JSONObject gw = cfg != null ? cfg.optJSONObject("glassWidgets") : null;
        org.json.JSONArray slots = gw != null ? gw.optJSONArray("shortcuts") : null;
        org.json.JSONArray next = new org.json.JSONArray();
        for (int i = 0; i < com.overdrive.rails.widgets.WidgetsState.SHORTCUTS; i++) {
            Object v = slots != null && i < slots.length() ? slots.opt(i) : null;
            if (i == slot) {
                v = a == null ? null : new org.json.JSONObject().put("id", id).put("name", a.optString("name", ""))
                        .put("glyph", a.optString("glyph", "sparkle"));
            }
            next.put(v == null ? org.json.JSONObject.NULL : v);
        }
        boolean ok = com.overdrive.app.config.UnifiedConfigManager.updateSection("glassWidgets",
                new org.json.JSONObject().put("shortcuts", next));
        return ok ? null : "the settings could not be saved";
    }

    private interface Check {
        boolean ok() throws Exception;
    }

    private static boolean readBack(Check c, long withinMs) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + withinMs;
        while (true) {
            try {
                if (c.ok()) return true;
            } catch (Throwable ignored) {
                // unreadable this time
            }
            if (SystemClock.elapsedRealtime() >= deadline) return false;
            Thread.sleep(300L);
        }
    }

    private static void result(IWidgetsCallback cb, long id, int phase, int reason, String message) {
        try {
            cb.onResult(id, phase, reason, message);
        } catch (RemoteException gone) {
            // the client went away; nothing to tell
        }
    }

    // ── Widget Builder docs ──────────────────────────────────────────────────────────────────────────────────────

    /** The owner's Widget Builder widgets (core's store) and the ready-made ones the app ships. */
    static final class WidgetDocs {
        private static final String TEMPLATES = "web/shared/widget-builder/templates/";
        private static final String I18N = "web/i18n/";
        private static final int MAX_JSON = 32 * 1024;

        static long version() {
            try {
                JSONObject cfg = com.overdrive.app.config.UnifiedConfigManager.loadConfig();
                JSONObject gw = cfg != null ? cfg.optJSONObject("glassWidgets") : null;
                return gw != null ? gw.optLong("customVersion", 0L) : 0L;
            } catch (Throwable t) {
                return 0L;
            }
        }

        static List<WidgetDocInfo> index() {
            ArrayList<WidgetDocInfo> out = new ArrayList<>();
            try {
                java.util.Set<String> shown = new java.util.HashSet<>(com.overdrive.app.widgets.CustomWidgetStore.INSTANCE.shownIds());
                for (com.overdrive.app.widgets.CustomWidgetStore.Entry e : com.overdrive.app.widgets.CustomWidgetStore.INSTANCE.list()) {
                    WidgetDocInfo d = new WidgetDocInfo();
                    d.id = "custom:" + e.getId();
                    d.name = e.getDoc().optString("name", "");
                    d.updatedMs = e.getUpdatedMs();
                    d.shown = shown.contains(e.getId());
                    out.add(d);
                }
            } catch (Throwable t) {
                logger.warn("Widgets: store unreadable: " + t);
            }
            try {
                String raw = read(new File(com.overdrive.app.util.ScratchRoot.path(TEMPLATES + "index.json")));
                JSONArray list = raw != null ? new JSONArray(raw) : null;
                String lang = com.overdrive.app.server.LocaleManager.get();
                for (int i = 0; list != null && i < list.length(); i++) {
                    JSONObject t = list.optJSONObject(i);
                    String file = t != null ? t.optString("file", "") : "";
                    if (!file.endsWith(".json") || file.contains("/") || file.contains("..")) continue;
                    String stem = file.substring(0, file.length() - 5);
                    WidgetDocInfo d = new WidgetDocInfo();
                    d.id = "bundled:" + stem;
                    d.name = templateName(stem, t.optString("name", ""));
                    d.updatedMs = bundledStamp(new File(com.overdrive.app.util.ScratchRoot.path(TEMPLATES + file)).lastModified(), lang);
                    d.bundled = true;
                    out.add(d);
                }
            } catch (Throwable t) {
                logger.warn("Widgets: templates unreadable: " + t);
            }
            return out;
        }

        /**
         * A ready-made doc's updatedMs: its file's time moved by the app's language (English keeps it), one stamp per
         * file and language, so a launcher fetches the doc's words again after a language switch.
         */
        static long bundledStamp(long fileMs, String lang) {
            return fileMs + Math.max(com.overdrive.app.server.LocaleManager.SUPPORTED.indexOf(lang), 0);
        }

        /** A ready-made widget's name in the app's language (server-i18n widget_templates), else index.json's. */
        private static String templateName(String stem, String english) {
            String key = "widget_templates." + stem;
            try {
                String s = com.overdrive.app.server.Messages.get(key);
                return s == null || s.isEmpty() || s.equals(key) ? english : s;
            } catch (Throwable t) {
                return english;
            }
        }

        @Nullable
        static String json(String id) {
            if (id == null) return null;
            try {
                if (id.startsWith("custom:")) {
                    com.overdrive.app.widgets.CustomWidgetStore.Entry e =
                            com.overdrive.app.widgets.CustomWidgetStore.INSTANCE.get(id.substring("custom:".length()));
                    String s = e != null ? e.getDoc().toString() : null;
                    return s != null && s.length() <= MAX_JSON ? s : null;
                }
                if (id.startsWith("bundled:")) {
                    String stem = id.substring("bundled:".length());
                    if (!stem.matches("[A-Za-z0-9_-]{1,64}")) return null;
                    String s = read(new File(com.overdrive.app.util.ScratchRoot.path(TEMPLATES + stem + ".json")));
                    // the words it draws in the app's language, as the Widget Builder shows them
                    if (s != null) s = com.overdrive.app.overlay.glass.TemplateWords.localize(
                            s, com.overdrive.app.server.LocaleManager.get(), WidgetDocs::catalog);
                    return s != null && s.length() <= MAX_JSON ? s : null;
                }
            } catch (Throwable t) {
                logger.warn("Widgets: doc " + id + " unreadable: " + t);
            }
            return null;
        }

        /** The served web catalog for {@code lang} (web/i18n), where the ready-made widgets' words are; null when unreadable. */
        @Nullable
        private static String catalog(String lang) {
            try {
                File f = new File(com.overdrive.app.util.ScratchRoot.path(I18N + lang + ".json"));
                if (!f.isFile() || f.length() > 4 * 1024 * 1024) return null;
                return new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        private static String read(File f) throws java.io.IOException {
            if (!f.isFile() || f.length() > 256 * 1024) return null;
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        }
    }

    // ── the launcher's media listener ────────────────────────────────────────────────────────────────────────────

    /**
     * Allows the launcher's notification listener (its Music card follows the player's media session through it)
     * with {@code cmd notification allow_listener}, as the shell, once; the journal under the scratch root records
     * when and what, so a later repair or removal knows core did it.
     */
    static final class ListenerGrant {
        private static final String COMPONENT = "com.overdrive.launcher/com.overdrive.launcher.widgets.media.MediaListener";
        private static boolean done;

        static synchronized void ensure() {
            if (done) return;
            try {
                String enabled = shell("settings get secure enabled_notification_listeners");
                if (enabled != null && enabled.contains(COMPONENT)) {
                    done = true;
                    return;
                }
                String installed = shell("pm path com.overdrive.launcher");
                if (installed == null || !installed.contains("package:")) return;
                shell("cmd notification allow_listener " + COMPONENT);
                String after = shell("settings get secure enabled_notification_listeners");
                boolean ok = after != null && after.contains(COMPONENT);
                journal(ok);
                done = ok;
                logger.info("Launcher media listener " + (ok ? "allowed" : "could not be allowed"));
            } catch (Throwable t) {
                logger.warn("Launcher media listener grant failed: " + t);
            }
        }

        private static String shell(String cmd) {
            return com.overdrive.app.server.VehicleControlApiHandler.runShellCapture(cmd, 5_000L, 16_384);
        }

        private static void journal(boolean ok) {
            try {
                File f = new File(com.overdrive.app.util.ScratchRoot.path("launcher_grants.json"));
                JSONObject j = f.isFile() ? new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)) : new JSONObject();
                JSONObject e = new JSONObject();
                e.put("component", COMPONENT);
                e.put("atMs", System.currentTimeMillis());
                e.put("ok", ok);
                j.put("notificationListener", e);
                java.nio.file.Files.write(f.toPath(), j.toString(2).getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                logger.warn("Launcher grant journal not written: " + t);
            }
        }
    }
}

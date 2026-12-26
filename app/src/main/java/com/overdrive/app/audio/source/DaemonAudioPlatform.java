package com.overdrive.app.audio.source;

import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.rails.ProjectionApps;
import com.overdrive.rails.widgets.AudioSources;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * audiosrc: {@link AudioSourceHub}'s head unit in the camera daemon (shell UID). Everything it follows is a Binder
 * callback, since this process can't register broadcast receivers: the platform's media sessions (shell holds
 * MEDIA_CONTENT_CONTROL), each session's own callback, and BYD's media centre and radio listeners ({@link BydMediaCentre}).
 * The rest is read when the hub reads: system properties ({@code persist.sys.byd.mediaMode}, {@code persist.sys.has.dab},
 * {@code sys.carplay.connected}, {@code sys.androidauto.connect}), the phone link and core's own USB reading. The
 * installed receivers and music apps are listed only on a full read; an app holding a session is named at every read
 * (looked up once per package until the next full read).
 *
 * <p>The source that played last is kept in a small file in core's scratch directory ({@link #MEMORY}), written only
 * when it changes, so it outlives a reboot.
 *
 * <p>Tracks, stations and app names are never logged.
 */
final class DaemonAudioPlatform implements AudioSourceHub.Platform {
    private static final DaemonLogger logger = DaemonLogger.getInstance("AudioSources");
    private static final String CARPLAY_PHONE = "sys.carplay.connected";
    private static final String ANDROID_AUTO_PHONE = "sys.androidauto.connect";
    private static final String MEDIA_MODE = "persist.sys.byd.mediaMode";
    private static final String HAS_DAB = "persist.sys.has.dab";
    private static final String MEDIA_BROWSER = "android.media.browse.MediaBrowserService";
    /** The source that played last: {"id": a source id, "byd": BYD's source when it started playing}. */
    static final String MEMORY = "audio_source.json";
    private static final int MEMORY_MAX_BYTES = 4096;

    private final BydMediaCentre byd = new BydMediaCentre(DaemonAudioPlatform::context);
    private HandlerThread thread;
    private Handler handler;

    // hub thread: the package facts of the last full read
    private boolean packagesRead;
    private boolean mediaCentre;
    @Nullable private String dabApp, carplay, androidAuto;
    private List<AudioSourceRules.App> apps = Collections.emptyList();
    /** Hub thread: the name of each app a session was seen from ({@link #NOT_OFFERED} for one the picker can't offer). */
    private final HashMap<String, String> sessionApps = new HashMap<>();
    private static final String NOT_OFFERED = "";

    // hub thread: what is followed
    @Nullable private MediaSessionManager sessions;
    @Nullable private MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;
    private final ArrayList<MediaController> watched = new ArrayList<>();
    @Nullable private MediaController.Callback sessionCallback;
    @Nullable private Runnable changed;
    private boolean bydTapped;
    private boolean radioTapped;

    @Nullable
    private static Context context() {
        return com.overdrive.app.daemon.CameraDaemon.getAppContext();
    }

    private synchronized Handler handler() {
        if (handler == null) {
            thread = com.overdrive.app.daemon.DaemonThreads.handlerThread("AudioSources",
                    com.overdrive.app.daemon.DaemonThreads.Work.FEED);
            thread.start();
            handler = new Handler(thread.getLooper());
        }
        return handler;
    }

    // ── reads ────────────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void read(@NonNull AudioSourceRules.Car car, boolean full) {
        Context ctx = context();
        if (full || !packagesRead) readPackages(ctx);
        car.mediaCentre = mediaCentre;
        car.dabApp = dabApp;
        car.carplay = carplay;
        car.androidAuto = androidAuto;
        car.apps.addAll(apps);
        car.dab = prop(HAS_DAB);
        if (carplay != null) car.carplayPhone = phone(carplay, CARPLAY_PHONE);
        if (androidAuto != null) car.androidAutoPhone = phone(androidAuto, ANDROID_AUTO_PHONE);
        if (mediaCentre) {
            car.bluetoothAudio = bluetoothAudio();
            car.usb = usb();
            car.bydMode = parseInt(prop(MEDIA_MODE));
            car.bydType = byd.mediaType();
            car.bydPlay = byd.playState();
        }
        readSessions(ctx, car);
        if (mediaCentre && AudioSources.RADIO.equals(AudioSourceRules.bydSource(car.bydType, car.bydMode))) {
            int[] r = byd.radio();
            car.radioBand = r[0];
            car.radioFreq = r[1];
        }
    }

    private void readPackages(@Nullable Context ctx) {
        packagesRead = true;
        sessionApps.clear(); // an app installed, removed or renamed meanwhile is looked up again
        PackageManager pm = ctx == null ? null : ctx.getPackageManager();
        if (pm == null) return;
        mediaCentre = installed(pm, AudioSourceRules.MEDIA_CENTRE);
        dabApp = installed(pm, AudioSourceRules.DAB_APP) ? AudioSourceRules.DAB_APP : null;
        carplay = first(pm, ProjectionApps.CARPLAY, ProjectionApps.CARPLAY_DILINK5);
        androidAuto = first(pm, ProjectionApps.ANDROID_AUTO, ProjectionApps.ANDROID_AUTO_SINK, ProjectionApps.ANDROID_AUTO_DILINK5);
        apps = musicApps(pm);
        int byds = 0;
        for (AudioSourceRules.App a : apps) for (String p : AudioSourceRules.BYD_PLAYERS) if (p.equals(a.pkg)) byds++;
        logger.info("audio sources: media centre " + (mediaCentre ? "yes" : "no") + ", " + apps.size() + " music apps"
                + (byds > 0 ? " (" + byds + " of BYD's own)" : "")
                + (carplay != null ? ", CarPlay" : "") + (androidAuto != null ? ", Android Auto" : ""));
    }

    /**
     * The installed music apps: those with a media browser service or Android's music category, and BYD's own streaming
     * builds ({@link AudioSourceRules#BYD_PLAYERS}), which declare neither. Launchable ones. Any other player (one with
     * only a media button receiver, or nothing at all) is a source while it holds a session ({@link #readSessions}).
     */
    private List<AudioSourceRules.App> musicApps(PackageManager pm) {
        Set<String> all = new HashSet<>();
        collect(services(pm, new Intent(MEDIA_BROWSER)), all);
        collect(activities(pm, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)), all);
        Collections.addAll(all, AudioSourceRules.BYD_PLAYERS);
        List<AudioSourceRules.App> out = new ArrayList<>();
        for (String p : all) {
            if (AudioSourceRules.systemPlayer(p) || !AudioSources.validPackage(p)) continue;
            String label = offered(pm, p);
            if (label != null) out.add(new AudioSourceRules.App(p, label));
            if (out.size() >= AudioSources.MAX) break;
        }
        return out;
    }

    /** [pkg]'s name where the picker can offer it (installed here and launchable), else null. */
    @Nullable
    private static String offered(PackageManager pm, String pkg) {
        try {
            if (pm.getLaunchIntentForPackage(pkg) == null) return null;
            CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            return label == null || label.toString().trim().isEmpty() ? pkg : label.toString();
        } catch (Throwable notHere) {
            return null;
        }
    }

    /** The name of the app session [pkg] came from, as {@link #offered} has it, looked up once per package. */
    @Nullable
    private String sessionApp(@Nullable Context ctx, String pkg) {
        if (AudioSourceRules.systemPlayer(pkg) || !AudioSources.validPackage(pkg)) return null;
        String known = sessionApps.get(pkg);
        if (known == null) {
            PackageManager pm = ctx == null ? null : ctx.getPackageManager();
            if (pm == null) return null;
            String label = offered(pm, pkg);
            known = label == null ? NOT_OFFERED : label;
            sessionApps.put(pkg, known);
        }
        return known.isEmpty() ? null : known;
    }

    private static void collect(List<ResolveInfo> list, Set<String> into) {
        for (ResolveInfo r : list) {
            String p = r.serviceInfo != null ? r.serviceInfo.packageName : r.activityInfo != null ? r.activityInfo.packageName : null;
            if (p != null) into.add(p);
        }
    }

    private static List<ResolveInfo> services(PackageManager pm, Intent i) {
        try { return pm.queryIntentServices(i, 0); } catch (Throwable t) { return Collections.emptyList(); }
    }

    private static List<ResolveInfo> activities(PackageManager pm, Intent i) {
        try { return pm.queryIntentActivities(i, 0); } catch (Throwable t) { return Collections.emptyList(); }
    }

    private static boolean installed(PackageManager pm, String pkg) {
        try {
            return pm.getApplicationInfo(pkg, 0).enabled;
        } catch (Throwable t) {
            return false;
        }
    }

    @Nullable
    private static String first(PackageManager pm, String... pkgs) {
        for (String p : pkgs) if (installed(pm, p)) return p;
        return null;
    }

    /**
     * A phone on a projection receiver: BYD's own receivers set [prop] to "1" while one is connected and leave it "0" or
     * unset otherwise; another firmware's receiver may not set it at all, so there only "1" is known.
     */
    private static int phone(String pkg, String prop) {
        String v = prop(prop);
        if ("1".equals(v)) return AudioSourceRules.YES;
        boolean byds = ProjectionApps.CARPLAY.equals(pkg) || ProjectionApps.ANDROID_AUTO.equals(pkg)
                || ProjectionApps.ANDROID_AUTO_SINK.equals(pkg);
        return byds && (v == null || v.isEmpty() || "0".equals(v)) ? AudioSourceRules.NO : AudioSourceRules.UNKNOWN;
    }

    /** A phone connected over Bluetooth, as the phone-link rules read it from the adapter (no proxies in this process). */
    private static int bluetoothAudio() {
        try {
            com.overdrive.app.monitor.PhoneLink.Snapshot s = com.overdrive.app.monitor.PhoneLinkReader.read(
                    BluetoothAdapter.getDefaultAdapter(), null, true);
            if (!s.known) return AudioSourceRules.UNKNOWN;
            return s.carriesAudio() ? AudioSourceRules.YES : AudioSourceRules.NO;
        } catch (Throwable t) {
            return AudioSourceRules.UNKNOWN;
        }
    }

    /** A USB drive as core's storage last found one; its absence isn't proof (it is looked for when recordings use it). */
    private static int usb() {
        try {
            return com.overdrive.app.storage.StorageManager.getInstance().isUsbAvailable() ? AudioSourceRules.YES : AudioSourceRules.UNKNOWN;
        } catch (Throwable t) {
            return AudioSourceRules.UNKNOWN;
        }
    }

    private void readSessions(@Nullable Context ctx, AudioSourceRules.Car car) {
        MediaSessionManager m = sessions != null ? sessions : ctx == null ? null : ctx.getSystemService(MediaSessionManager.class);
        if (m == null) return;
        try {
            for (MediaController c : m.getActiveSessions(null)) {
                String pkg = c.getPackageName();
                if (pkg == null) continue;
                PlaybackState st = c.getPlaybackState();
                // buffering, connecting and skipping to a track play too: a player between tracks stays the one playing
                boolean playing = st != null && AudioSources.plays(st.getState());
                MediaMetadata md = c.getMetadata();
                String title = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
                if (title == null && md != null && md.getDescription() != null && md.getDescription().getTitle() != null) {
                    title = md.getDescription().getTitle().toString();
                }
                // any app holding a session is a source the picker offers, whatever its manifest declares
                car.sessions.add(new AudioSourceRules.Session(pkg, playing, title, sessionApp(ctx, pkg)));
            }
        } catch (SecurityException denied) {
            // this process may not list sessions: the car's own sources still read
        } catch (Throwable ignored) {
            // a session went away while it was read
        }
    }

    // ── following ────────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public void follow(@NonNull Runnable changed, @NonNull Runnable bydChanged, boolean radio) {
        this.changed = changed;
        Context ctx = context();
        if (sessionsListener == null && ctx != null) {
            try {
                MediaSessionManager m = ctx.getSystemService(MediaSessionManager.class);
                if (m != null) {
                    MediaSessionManager.OnActiveSessionsChangedListener l = list -> {
                        watch(list);
                        Runnable r = this.changed;
                        if (r != null) r.run();
                    };
                    m.addOnActiveSessionsChangedListener(l, null, handler());
                    sessions = m;
                    sessionsListener = l;
                    watch(m.getActiveSessions(null));
                }
            } catch (Throwable t) {
                logger.info("audio sources: media sessions can't be followed here (" + t.getClass().getSimpleName() + ")");
            }
        }
        if (mediaCentre && !bydTapped) bydTapped = byd.listen(bydChanged);
        if (radio && !radioTapped) {
            radioTapped = byd.listenRadio(bydChanged);
        } else if (!radio && radioTapped) {
            byd.unlistenRadio();
            radioTapped = false;
        }
    }

    /** Hears each active session's state and track (sessions come and go with the list). */
    private void watch(@Nullable List<MediaController> list) {
        for (MediaController c : watched) {
            try { c.unregisterCallback(callback()); } catch (Throwable ignored) { /* gone */ }
        }
        watched.clear();
        if (list == null) return;
        for (MediaController c : list) {
            try {
                c.registerCallback(callback(), handler());
                watched.add(c);
            } catch (Throwable ignored) {
                // gone meanwhile
            }
        }
    }

    private MediaController.Callback callback() {
        if (sessionCallback == null) {
            sessionCallback = new MediaController.Callback() {
                @Override
                public void onPlaybackStateChanged(@Nullable PlaybackState state) {
                    poke();
                }

                @Override
                public void onMetadataChanged(@Nullable MediaMetadata metadata) {
                    poke();
                }

                @Override
                public void onSessionDestroyed() {
                    poke();
                }
            };
        }
        return sessionCallback;
    }

    private void poke() {
        Runnable r = changed;
        if (r != null) r.run();
    }

    @Override
    public void unfollow() {
        changed = null;
        MediaSessionManager m = sessions;
        MediaSessionManager.OnActiveSessionsChangedListener l = sessionsListener;
        sessions = null;
        sessionsListener = null;
        if (m != null && l != null) {
            try { m.removeOnActiveSessionsChangedListener(l); } catch (Throwable ignored) { /* already gone */ }
        }
        watch(null);
        if (bydTapped) byd.unlisten();
        bydTapped = false;
        if (radioTapped) byd.unlistenRadio();
        radioTapped = false;
    }

    // ── switching ────────────────────────────────────────────────────────────────────────────────────────────────

    @Override
    public int start(@NonNull AudioSourceRules.Source s, @NonNull AudioSourceRules.Car car) {
        if (ownByd(s)) return byd.play(s.kind, caller()) ? AudioSourceHub.STARTED : AudioSourceHub.FAILED;
        MediaController c = controllerOf(s.pkg);
        if (c == null) return AudioSourceHub.NEEDS_SCREEN;
        try {
            c.getTransportControls().play();
            return AudioSourceHub.STARTED;
        } catch (Throwable t) {
            return AudioSourceHub.FAILED;
        }
    }

    @Override
    public boolean transport(@NonNull AudioSourceRules.Source s, int key, @NonNull AudioSourceRules.Car car) {
        if (ownByd(s)) return byd.control(s.kind, key, caller());
        MediaController c = controllerOf(s.pkg);
        if (c == null) return false;
        try {
            MediaController.TransportControls t = c.getTransportControls();
            switch (key) {
                case com.overdrive.rails.widgets.WidgetsContract.AUDIO_PAUSE: t.pause(); break;
                case com.overdrive.rails.widgets.WidgetsContract.AUDIO_NEXT: t.skipToNext(); break;
                case com.overdrive.rails.widgets.WidgetsContract.AUDIO_PREVIOUS: t.skipToPrevious(); break;
                default: t.play(); break;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public boolean canStart(@NonNull AudioSourceRules.Source s, @NonNull AudioSourceRules.Car car) {
        if (ownByd(s)) return AudioSources.DAB.equals(s.kind) ? byd.canSwitchDab() : byd.canSwitch();
        for (AudioSourceRules.Session x : car.sessions) if (x.pkg.equals(s.pkg)) return true;
        return false;
    }

    @Override
    public boolean switchesByd() {
        return byd.canSwitch();
    }

    /** A source the media centre plays itself (DAB too, unless the firmware's separate DAB player has it). */
    private static boolean ownByd(AudioSourceRules.Source s) {
        return AudioSources.byd(s.kind) && !AudioSources.MEDIA.equals(s.kind) && AudioSourceRules.MEDIA_CENTRE.equals(s.pkg);
    }

    @Nullable
    private MediaController controllerOf(@Nullable String pkg) {
        if (pkg == null) return null;
        Context ctx = context();
        MediaSessionManager m = sessions != null ? sessions : ctx == null ? null : ctx.getSystemService(MediaSessionManager.class);
        if (m == null) return null;
        try {
            for (MediaController c : m.getActiveSessions(null)) if (pkg.equals(c.getPackageName())) return c;
        } catch (Throwable ignored) {
            // unreadable
        }
        return null;
    }

    private static String caller() {
        Context ctx = context();
        String p = ctx == null ? null : ctx.getPackageName();
        return p == null ? "com.overdrive.app" : p;
    }

    // ── the source that played last ──────────────────────────────────────────────────────────────────────────────

    @Nullable
    @Override
    public AudioSourceRules.Remembered recall() {
        try {
            java.io.File f = new java.io.File(com.overdrive.app.util.ScratchRoot.path(MEMORY));
            if (!f.isFile() || f.length() > MEMORY_MAX_BYTES) return null;
            org.json.JSONObject o = new org.json.JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            return AudioSourceRules.Remembered.of(o.optString("id", null), o.optString("byd", null));
        } catch (Throwable t) {
            return null; // none kept yet, or unreadable: the car's own read decides
        }
    }

    @Override
    public void remember(@NonNull AudioSourceRules.Remembered last) {
        String path = com.overdrive.app.util.ScratchRoot.path(MEMORY);
        try {
            org.json.JSONObject o = new org.json.JSONObject().put("id", last.id);
            if (last.byd != null) o.put("byd", last.byd);
            byte[] bytes = o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.io.File target = new java.io.File(path);
            java.io.File tmp = new java.io.File(path + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(bytes);
            }
            if (!tmp.renameTo(target)) {
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                    out.write(bytes);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable t) {
            logger.warn("audio sources: the source that played last wasn't kept: " + t.getClass().getSimpleName());
        }
    }

    // ── the hub's thread and log ─────────────────────────────────────────────────────────────────────────────────

    @Override
    public long nowMs() {
        return SystemClock.uptimeMillis();
    }

    @Override
    public void post(@NonNull Runnable r, long delayMs) {
        handler().postDelayed(r, Math.max(0L, delayMs));
    }

    @Override
    public void cancel(@NonNull Runnable r) {
        Handler h;
        synchronized (this) {
            h = handler;
        }
        if (h != null) h.removeCallbacks(r);
    }

    @Override
    public void log(@NonNull String line) {
        logger.info(line);
    }

    @Nullable
    private static String prop(String key) {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
            return v instanceof String ? ((String) v).trim() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int parseInt(@Nullable String v) {
        if (v == null || v.isEmpty()) return -1;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}

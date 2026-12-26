package com.overdrive.app.audio.source;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.widgets.AudioSources;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * audiosrc: core's audio-source rules, pure (no Android types), so the launcher's source picker, the cluster's music
 * element and the "next source" key all decide from one place and the rules are tested on the JVM.
 *
 * <p>What is there ({@link #sources}): BYD's media centre's own sources on a head unit that has it (radio, DAB where the
 * firmware says it is fitted, Bluetooth, USB, music stored on the head unit), CarPlay and Android Auto where their
 * receivers are installed, the music apps installed, and any other app with a media session (whatever its manifest
 * declares: BYD's own builds take BYD's keys and may declare nothing). A source that can't play now says why (no phone
 * over Bluetooth, no phone on the projection); what core can't read stays choosable, so the car's own app has the last
 * word.
 *
 * <p>What plays ({@link #current}): a player that plays wins, in the order Android ranks its sessions; else BYD's media
 * centre playing a source it has no session for (the radio); else BYD's source when the driver changed it last (in
 * BYD's own screen or by its keys) and it isn't the one it read while the source that played last played; else the
 * source that played last ({@link Remembered}, kept across core's restarts) while it can play; else the player paused
 * most recently; else BYD's own persisted media mode (what it resumes); else what was decided before.
 */
public final class AudioSourceRules {
    private AudioSourceRules() {}

    public static final int YES = 1, NO = 0, UNKNOWN = -1;

    /** BYD's media centre, which plays the radio, DAB, Bluetooth, USB and local music on DiLink 3 and 4. */
    public static final String MEDIA_CENTRE = "com.byd.mediacenter";
    /** The DAB player some firmwares ship, when {@code persist.sys.has.dab} is {@link #DAB_APP_FLAG}. */
    public static final String DAB_APP = "com.ex.dabplayer.pad";
    /** The {@code persist.sys.has.dab} value that names the separate DAB player (BYD's MediaControl). */
    public static final String DAB_APP_FLAG = "dab1";
    /** Android's Bluetooth stack, whose controller session carries a phone's tracks on some head units. */
    public static final String BLUETOOTH_STACK = "com.android.bluetooth";
    /**
     * The streaming builds BYD preinstalls (seen on DiLink 3 and DiLink 5 cars; the first is the one the DiLink 3/4
     * framework's MediaControl sends the media keys to). They take BYD's keys and declare no media browser, music
     * category or media button receiver, so they are music apps by name even before they hold a session.
     */
    static final String[] BYD_PLAYERS = {"com.vivid.music.byd", "com.telenav.scoutivi.spotify.byd"};

    // BYDAutoMultimediaDevice.MULTIMEDIA_TYPE_* (the hud firmware's framework)
    static final int TYPE_AM = 0, TYPE_FM = 1, TYPE_LOCAL_AUDIO = 8, TYPE_LOCAL_VIDEO = 9, TYPE_USB_AUDIO = 10,
            TYPE_USB_VIDEO = 11, TYPE_SD_AUDIO = 12, TYPE_SD_VIDEO = 13, TYPE_BT = 16, TYPE_DAB = 19, TYPE_RDS = 20;
    // BYDAutoMultimediaDevice.MODE_* (persist.sys.byd.mediaMode)
    static final int MODE_RADIO = 0, MODE_MUSIC = 1, MODE_BLUETOOTH_MUSIC = 8, MODE_DAB = 9;
    /** BYDAutoMultimediaDevice.MULTIMEDIA_STATE_PLAY. */
    static final int BYD_PLAYING = 0;

    /** One installed music app. */
    public static final class App {
        public final String pkg;
        public final String label;

        public App(@NonNull String pkg, @Nullable String label) {
            this.pkg = pkg;
            this.label = label == null || label.trim().isEmpty() ? pkg : label.trim();
        }
    }

    /** One active media session, as Android ranks them (most recent first). */
    public static final class Session {
        public final String pkg;
        /** It plays ({@link AudioSources#plays}: buffering and skipping to a track too). */
        public final boolean playing;
        /** Its track's title (a radio session's station), or null; never logged. */
        @Nullable public final String title;
        /** Its app's name where the picker can offer that app (installed here and launchable), else null. */
        @Nullable public final String label;

        public Session(@NonNull String pkg, boolean playing, @Nullable String title) {
            this(pkg, playing, title, null);
        }

        public Session(@NonNull String pkg, boolean playing, @Nullable String title, @Nullable String label) {
            this.pkg = pkg;
            this.playing = playing;
            this.title = title == null || title.trim().isEmpty() ? null : title.trim();
            this.label = label == null || label.trim().isEmpty() ? null : label.trim();
        }
    }

    /** Everything one read of the head unit saw. Unread values are {@link #UNKNOWN}, -1 or null. */
    public static final class Car {
        /** BYD's media centre is installed. */
        public boolean mediaCentre;
        /** {@code persist.sys.has.dab} ("none" by default on BYD's firmware), or null where unread. */
        @Nullable public String dab;
        /** The separate DAB player's package while installed, else null. */
        @Nullable public String dabApp;
        /** The installed CarPlay and Android Auto receivers, or null. */
        @Nullable public String carplay, androidAuto;
        /** A phone on each receiver ({@code sys.carplay.connected}, {@code sys.androidauto.connect}). */
        public int carplayPhone = UNKNOWN, androidAutoPhone = UNKNOWN;
        /** A phone connected for audio (A2DP sink). */
        public int bluetoothAudio = UNKNOWN;
        /** A USB drive mounted, as core's storage reads it. */
        public int usb = UNKNOWN;
        /** The installed music apps (by their manifest, or one of {@link #BYD_PLAYERS}), by package. */
        public final List<App> apps = new ArrayList<>();
        /** The active media sessions, most recent first. */
        public final List<Session> sessions = new ArrayList<>();
        /** BYD's media mode ({@code persist.sys.byd.mediaMode}, BYDAutoMultimediaDevice's MODE_*), or -1. */
        public int bydMode = -1;
        /** BYD's media type (BYDAutoMultimediaDevice.getMediaType), or -1. */
        public int bydType = -1;
        /** BYD's play state (0 playing, 1 paused, 2 stopped), or -1. */
        public int bydPlay = -1;
        /** BYD's radio band (1 FM, 2 AM) and frequency as its radio reports it, or -1. */
        public int radioBand = -1, radioFreq = -1;
        /**
         * BYD's media centre reported a change after the players last did (its mode or play state moved last): its
         * source then outranks a player that is only paused (the driver switched in BYD's own screen or by its keys).
         */
        public boolean bydLatest;
    }

    /** One source as the picker lists it. */
    public static final class Source {
        public final String id;
        public final String kind;
        /** An app's name; null for the car's own kinds. */
        @Nullable public final String label;
        /** The app that plays it, or null. */
        @Nullable public final String pkg;
        /** AudioSources.READY or a NO_*. */
        public final int ready;

        public Source(@NonNull String id, @NonNull String kind, @Nullable String label, @Nullable String pkg, int ready) {
            this.id = id;
            this.kind = kind;
            this.label = label;
            this.pkg = pkg;
            this.ready = ready;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Source)) return false;
            Source s = (Source) o;
            return id.equals(s.id) && kind.equals(s.kind) && eq(label, s.label) && eq(pkg, s.pkg) && ready == s.ready;
        }

        @Override
        public int hashCode() {
            return id.hashCode() * 31 + ready;
        }

        @NonNull
        @Override
        public String toString() {
            return id + (ready == AudioSources.READY ? "" : "(" + ready + ")");
        }
    }

    /**
     * The source that played last, as core keeps it across its restarts (a reboot, an update), and the source BYD's
     * media centre read when it started playing (null where it has none): BYD's source changed since then outranks it.
     */
    public static final class Remembered {
        public final String id;
        @Nullable public final String byd;

        public Remembered(@NonNull String id, @Nullable String byd) {
            this.id = id;
            this.byd = byd;
        }

        /** [id] and [byd] as kept, or null when [id] isn't a source id (an older or damaged file). */
        @Nullable
        public static Remembered of(@Nullable String id, @Nullable String byd) {
            if (!AudioSources.validId(id)) return null;
            return new Remembered(id, AudioSources.validId(byd) ? byd : null);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Remembered)) return false;
            Remembered r = (Remembered) o;
            return id.equals(r.id) && eq(byd, r.byd);
        }

        @Override
        public int hashCode() {
            return id.hashCode() * 31 + (byd == null ? 0 : byd.hashCode());
        }
    }

    /** What plays: the source (null for none), whether it plays now and what it tunes. */
    public static final class Current {
        @Nullable public final String id;
        public final boolean playing;
        /** "FM 101.3", a DAB station's name; null for none. */
        @Nullable public final String detail;
        /** It was read from the car just now (a session, BYD's mode), not carried over. */
        public final boolean live;
        /** What decided it, for the log: "session", "byd-playing", "byd-latest", "remembered", "paused", "byd-mode", "kept", "none". */
        public final String why;

        Current(@Nullable String id, boolean playing, @Nullable String detail, boolean live, String why) {
            this.id = id;
            this.playing = playing;
            this.detail = detail;
            this.live = live;
            this.why = why;
        }
    }

    /** Whether the firmware says a DAB tuner is fitted ({@code persist.sys.has.dab}: anything but "none" or empty). */
    public static boolean dabFitted(@Nullable String flag) {
        if (flag == null) return false;
        String f = flag.trim().toLowerCase(Locale.ROOT);
        return !f.isEmpty() && !f.equals("none") && !f.equals("0") && !f.equals("false");
    }

    /** The package that plays DAB on this car: the separate player where the firmware names it, else the media centre. */
    @Nullable
    public static String dabPlayer(@NonNull Car car) {
        if (!dabFitted(car.dab)) return null;
        if (DAB_APP_FLAG.equalsIgnoreCase(car.dab.trim()) && car.dabApp != null) return car.dabApp;
        return car.mediaCentre ? MEDIA_CENTRE : car.dabApp;
    }

    /** Packages that are a car source of their own (or none at all), never listed as an app. */
    public static boolean systemPlayer(@Nullable String pkg) {
        return pkg == null || MEDIA_CENTRE.equals(pkg) || DAB_APP.equals(pkg) || BLUETOOTH_STACK.equals(pkg)
                || com.overdrive.rails.ProjectionApps.isProjection(pkg) || pkg.startsWith("com.overdrive.");
    }

    /**
     * The sources [car] has, in the order a picker lists them: the car's own, the projections, then apps by name: the
     * music apps installed and every app holding a session the picker can offer. When they don't all fit
     * ({@link AudioSources#MAX}), the apps with a session go first, so what plays is always there.
     */
    @NonNull
    public static List<Source> sources(@NonNull Car car) {
        List<Source> out = new ArrayList<>(8 + car.apps.size());
        if (car.mediaCentre) out.add(own(AudioSources.RADIO, MEDIA_CENTRE, AudioSources.READY));
        String dab = dabPlayer(car);
        if (dab != null) out.add(own(AudioSources.DAB, dab, AudioSources.READY));
        if (car.mediaCentre) {
            out.add(own(AudioSources.BLUETOOTH, MEDIA_CENTRE, car.bluetoothAudio == NO ? AudioSources.NO_PHONE : AudioSources.READY));
            out.add(own(AudioSources.USB, MEDIA_CENTRE, car.usb == NO ? AudioSources.NO_DRIVE : AudioSources.READY));
            out.add(own(AudioSources.LOCAL, MEDIA_CENTRE, AudioSources.READY));
        }
        if (car.carplay != null) {
            out.add(own(AudioSources.CARPLAY, car.carplay, car.carplayPhone == NO ? AudioSources.NO_PROJECTION : AudioSources.READY));
        }
        if (car.androidAuto != null) {
            out.add(own(AudioSources.ANDROID_AUTO, car.androidAuto,
                    car.androidAutoPhone == NO ? AudioSources.NO_PROJECTION : AudioSources.READY));
        }
        // the apps with a session first (in Android's order), then the installed ones, each once, as many as fit
        List<App> candidates = new ArrayList<>(car.sessions.size() + car.apps.size());
        for (Session s : car.sessions) if (s.label != null) candidates.add(new App(s.pkg, s.label));
        candidates.addAll(car.apps);
        List<App> apps = new ArrayList<>(candidates.size());
        Set<String> seen = new HashSet<>();
        for (App a : candidates) {
            if (out.size() + apps.size() >= AudioSources.MAX) break;
            if (systemPlayer(a.pkg) || !AudioSources.validPackage(a.pkg) || !seen.add(a.pkg)) continue;
            apps.add(a);
        }
        Collections.sort(apps, (a, b) -> {
            int c = a.label.compareToIgnoreCase(b.label);
            return c != 0 ? c : a.pkg.compareTo(b.pkg);
        });
        for (App a : apps) out.add(new Source(AudioSources.appId(a.pkg), AudioSources.APP, AudioSources.text(a.label), a.pkg, AudioSources.READY));
        return out;
    }

    private static Source own(String kind, String pkg, int ready) {
        return new Source(kind, kind, null, pkg, ready);
    }

    /**
     * Which of BYD's media centre's sources plays, by its media type (finer: USB or local) and else its persisted mode;
     * {@link AudioSources#MEDIA} for one it has that isn't offered (video, an SD card, online music), null when neither
     * reads.
     */
    @Nullable
    public static String bydSource(int type, int mode) {
        switch (type) {
            case TYPE_AM:
            case TYPE_FM:
            case TYPE_RDS: return AudioSources.RADIO;
            case TYPE_DAB: return AudioSources.DAB;
            case TYPE_BT: return AudioSources.BLUETOOTH;
            case TYPE_USB_AUDIO:
            case TYPE_USB_VIDEO: return AudioSources.USB;
            case TYPE_LOCAL_AUDIO:
            case TYPE_LOCAL_VIDEO: return AudioSources.LOCAL;
            case TYPE_SD_AUDIO:
            case TYPE_SD_VIDEO: return AudioSources.MEDIA;
            default: break;
        }
        switch (mode) {
            case MODE_RADIO: return AudioSources.RADIO;
            case MODE_BLUETOOTH_MUSIC: return AudioSources.BLUETOOTH;
            case MODE_DAB: return AudioSources.DAB;
            default: return mode >= 0 ? AudioSources.MEDIA : null;
        }
    }

    /** The source a session of [pkg] plays on [car] (an app's id for any other player), or null for none. */
    @Nullable
    public static String sourceOf(@Nullable String pkg, @NonNull Car car) {
        if (pkg == null || pkg.isEmpty()) return null;
        if (com.overdrive.rails.ProjectionApps.isProjection(pkg)) {
            return com.overdrive.rails.ProjectionApps.isCarPlay(pkg) ? AudioSources.CARPLAY : AudioSources.ANDROID_AUTO;
        }
        if (MEDIA_CENTRE.equals(pkg)) {
            String s = bydSource(car.bydType, car.bydMode);
            return s != null ? s : AudioSources.MEDIA;
        }
        if (BLUETOOTH_STACK.equals(pkg)) return AudioSources.BLUETOOTH;
        if (pkg.equals(car.dabApp) || DAB_APP.equals(pkg)) return AudioSources.DAB;
        if (pkg.startsWith("com.overdrive.") || !AudioSources.validPackage(pkg)) return null;
        return AudioSources.appId(pkg);
    }

    /** What plays on [car]; [before] is the last decision (kept while nothing on the car says otherwise). */
    @NonNull
    public static Current current(@NonNull Car car, @Nullable String before) {
        return current(car, before, null);
    }

    /**
     * What plays on [car]; [before] is the last decision (kept while nothing on the car says otherwise) and [last] the
     * source that played last, as core remembers it across its restarts (null for none): while nothing plays it is the
     * current source, so a reboot, a switch-off or an app the head unit stopped doesn't lose the driver's choice.
     */
    @NonNull
    public static Current current(@NonNull Car car, @Nullable String before, @Nullable Remembered last) {
        for (Session s : car.sessions) {
            if (!s.playing) continue;
            String id = sourceOf(s.pkg, car);
            if (id != null) return new Current(id, true, detail(id, car, s), true, "session");
        }
        String byd = car.mediaCentre ? bydSource(car.bydType, car.bydMode) : null;
        if (byd != null && car.bydPlay == BYD_PLAYING) return new Current(byd, true, detail(byd, car, sessionOf(MEDIA_CENTRE, car)), true, "byd-playing");
        Source kept = recalled(car, last);
        // the driver changed BYD's source last (its own screen, its keys): that outranks a player left paused, and the
        // source that played last once BYD reads another source than it did while that one played
        if (byd != null && car.bydLatest && (kept == null || !eq(byd, last.byd))) {
            return new Current(byd, false, detail(byd, car, sessionOf(MEDIA_CENTRE, car)), true, "byd-latest");
        }
        if (kept != null) {
            // read from the car too when it is BYD's own source and BYD's media centre reads it
            return new Current(kept.id, false, detail(kept.id, car, sessionFor(kept.id, car)), kept.id.equals(byd), "remembered");
        }
        for (Session s : car.sessions) {
            if (s.title == null) continue;
            String id = sourceOf(s.pkg, car);
            if (id != null) return new Current(id, false, detail(id, car, s), true, "paused");
        }
        if (byd != null) return new Current(byd, false, detail(byd, car, null), true, "byd-mode");
        if (before != null) return new Current(before, false, null, false, "kept");
        return new Current(null, false, null, false, "none");
    }

    /**
     * The player whose session carries source [id]'s track on [car] (the one [current] read it from, else the first
     * session that plays it), or null when no session does.
     */
    @Nullable
    public static String player(@Nullable String id, @NonNull Car car) {
        if (id == null) return null;
        for (Session s : car.sessions) if (s.playing && id.equals(sourceOf(s.pkg, car))) return s.pkg;
        for (Session s : car.sessions) if (id.equals(sourceOf(s.pkg, car))) return s.pkg;
        return null;
    }

    /**
     * The source that played last ([last]) as [car] has it now, or null: it must be there and able to play, and one of
     * BYD's media centre's own only while BYD reads it (or reads no source): BYD resumes its own source, not ours.
     */
    @Nullable
    static Source recalled(@NonNull Car car, @Nullable Remembered last) {
        if (last == null) return null;
        Source found = null;
        for (Source s : sources(car)) if (s.id.equals(last.id)) { found = s; break; }
        if (found == null || found.ready != AudioSources.READY) return null;
        if (AudioSources.byd(found.kind) && MEDIA_CENTRE.equals(found.pkg)) {
            String byd = car.mediaCentre ? bydSource(car.bydType, car.bydMode) : null;
            if (byd != null && !byd.equals(found.id)) return null;
        }
        return found;
    }

    /** The session that carries source [id] on [car] (one that plays first), or null. */
    @Nullable
    private static Session sessionFor(@NonNull String id, @NonNull Car car) {
        String pkg = player(id, car);
        return pkg == null ? null : sessionOf(pkg, car);
    }

    @Nullable
    private static Session sessionOf(String pkg, Car car) {
        for (Session s : car.sessions) if (pkg.equals(s.pkg)) return s;
        return null;
    }

    /** What source [id] tunes: the radio's frequency, else a radio or DAB session's title (its station); null for others. */
    @Nullable
    static String detail(@NonNull String id, @NonNull Car car, @Nullable Session s) {
        if (AudioSources.RADIO.equals(id)) {
            String f = radioText(car.radioBand, car.radioFreq);
            if (f != null) return f;
        }
        if ((AudioSources.RADIO.equals(id) || AudioSources.DAB.equals(id)) && s != null) return AudioSources.text(s.title);
        return null;
    }

    /**
     * The source after [current] in [list] that can play now and that [startable] can start, cycling; null when none
     * other can. With no current source, the first one.
     */
    @Nullable
    public static String next(@NonNull List<Source> list, @Nullable String current, @NonNull Startable startable) {
        int n = list.size();
        if (n == 0) return null;
        int at = -1;
        for (int i = 0; i < n; i++) if (list.get(i).id.equals(current)) { at = i; break; }
        for (int step = 1; step <= n; step++) {
            Source s = list.get(((at < 0 ? -1 : at) + step + n) % n);
            if (s.id.equals(current)) continue;
            if (s.ready == AudioSources.READY && startable.can(s)) return s.id;
        }
        return null;
    }

    /** Whether core can start a source by itself (without its app's screen). */
    public interface Startable {
        boolean can(@NonNull Source s);
    }

    /**
     * The radio's band and frequency as the car shows them ("FM 101.3", "AM 774"), whatever unit the firmware reports
     * it in (kHz, tens of kHz or hundreds of kHz for FM, kHz for AM); null when it doesn't read as a station.
     */
    @Nullable
    public static String radioText(int band, int freq) {
        if (freq <= 0) return null;
        double fm = fmMhz(freq);
        int am = amKhz(freq);
        if (band == 1) return Double.isNaN(fm) ? null : "FM " + trim(fm);
        if (band == 2) return am < 0 ? null : "AM " + am;
        // no band: only a value that can be one band alone (FM in hundreds of kHz reads like an AM frequency)
        if (!Double.isNaN(fm) && am < 0) return "FM " + trim(fm);
        if (am >= 0 && Double.isNaN(fm)) return "AM " + am;
        return null;
    }

    /** An FM frequency in MHz from kHz, tens of kHz, hundreds of kHz or MHz; NaN outside the FM bands (64–108 MHz). */
    static double fmMhz(int f) {
        double mhz;
        if (f >= 64_000) mhz = f / 1000.0;
        else if (f >= 6_400) mhz = f / 100.0;
        else if (f >= 640) mhz = f / 10.0;
        else mhz = f;
        return mhz >= 64.0 && mhz <= 108.0 ? mhz : Double.NaN;
    }

    /** A long- or medium-wave frequency in kHz (144–1710), from kHz or Hz; -1 otherwise. */
    static int amKhz(int f) {
        int khz = f >= 144_000 ? f / 1000 : f;
        return khz >= 144 && khz <= 1_710 ? khz : -1;
    }

    /** 101.3 → "101.3", 101.35 → "101.35", 98.0 → "98.0". */
    private static String trim(double mhz) {
        long hundredths = Math.round(mhz * 100.0);
        long whole = hundredths / 100;
        long frac = hundredths % 100;
        if (frac % 10 == 0) return whole + "." + (frac / 10);
        return whole + "." + (frac < 10 ? "0" : "") + frac;
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }
}

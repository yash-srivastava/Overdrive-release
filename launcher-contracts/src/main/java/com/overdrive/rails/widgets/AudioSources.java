package com.overdrive.rails.widgets;

import androidx.annotation.Nullable;

/**
 * audiosrc: the car's audio sources (WidgetsContract.VERSION 9), as core's one audio-source model has them: what this
 * head unit can play, whether each can play now, and which one plays. The OverDrive Launcher's Music card and its source
 * picker show them (WidgetsState.SECTION_AUDIO), and so does the cluster's music element in Custom Layouts. Kinds and
 * ids are wire words: the launcher names the car's own kinds itself, and an app by the label core sends.
 *
 * <p>An id is its kind for the car's own sources and the phone projections ({@link #RADIO} … {@link #MEDIA}), and
 * {@link #appId} for an installed music app. Pure: core, the launcher and their tests share it.
 */
public final class AudioSources {
    private AudioSources() {}

    /** FM and AM, in BYD's media centre. */
    public static final String RADIO = "radio";
    /** Digital radio: BYD's media centre, or the head unit's own DAB player where the firmware ships one. */
    public static final String DAB = "dab";
    /** The phone's own audio over Bluetooth, played by BYD's media centre. */
    public static final String BLUETOOTH = "bluetooth";
    /** Music on a USB drive, in BYD's media centre. */
    public static final String USB = "usb";
    /** Music stored on the head unit, in BYD's media centre. */
    public static final String LOCAL = "local";
    /** Apple CarPlay, through BYD's receiver. */
    public static final String CARPLAY = "carplay";
    /** Android Auto, through BYD's receiver. */
    public static final String ANDROID_AUTO = "androidauto";
    /** BYD's media centre while it plays but doesn't say which of its sources. */
    public static final String MEDIA = "media";
    /** An installed music app (its id is {@link #appId}). */
    public static final String APP = "app";

    /** The car's own sources and the projections, in the order a picker lists them; apps follow, by name. */
    public static final String[] ORDER = {RADIO, DAB, BLUETOOTH, USB, LOCAL, CARPLAY, ANDROID_AUTO, MEDIA};

    private static final String APP_PREFIX = "app:";

    // ── WidgetsState.audioReady: whether a source can play now ───────────────────────────────────────────────────
    /** It can be chosen. */
    public static final int READY = 0;
    /** Bluetooth: no phone is connected for audio. */
    public static final int NO_PHONE = 1;
    /** CarPlay or Android Auto: no phone is connected to it. */
    public static final int NO_PROJECTION = 2;
    /** USB: core reads no drive in. Shown only when known: an unknown drive stays {@link #READY}. */
    public static final int NO_DRIVE = 3;

    // ── WidgetsState.audioFlags ──────────────────────────────────────────────────────────────────────────────────
    /** Core switches the car's own sources itself (this head unit has BYD's media centre and its command). */
    public static final int FLAG_SWITCHES = 1;
    /** The current source was read from the car just now (its player or BYD's own media mode), not remembered. */
    public static final int FLAG_LIVE = 1 << 1;

    /** The most sources one section carries. */
    public static final int MAX = 24;
    /** The longest label or detail sent; longer ones are cut. */
    public static final int TEXT_MAX = 64;

    /** The id of the music app {@code pkg}. */
    public static String appId(String pkg) {
        return APP_PREFIX + pkg;
    }

    /** The app's package of an {@link #appId}, or null for any other id. */
    @Nullable
    public static String appOf(@Nullable String id) {
        if (id == null || !id.startsWith(APP_PREFIX)) return null;
        String pkg = id.substring(APP_PREFIX.length());
        return validPackage(pkg) ? pkg : null;
    }

    /** The kind of source {@code id} ({@link #APP} for an app's), or null for one this contract doesn't know. */
    @Nullable
    public static String kindOf(@Nullable String id) {
        if (id == null) return null;
        if (appOf(id) != null) return APP;
        for (String k : ORDER) if (k.equals(id)) return k;
        return null;
    }

    /** Whether {@code id} names a source: one of the kinds above, or a valid {@link #appId}. */
    public static boolean validId(@Nullable String id) {
        return kindOf(id) != null;
    }

    /** CarPlay or Android Auto. */
    public static boolean projection(@Nullable String kind) {
        return CARPLAY.equals(kind) || ANDROID_AUTO.equals(kind);
    }

    /** One of BYD's media centre's own sources. */
    public static boolean byd(@Nullable String kind) {
        return RADIO.equals(kind) || DAB.equals(kind) || BLUETOOTH.equals(kind) || USB.equals(kind)
                || LOCAL.equals(kind) || MEDIA.equals(kind);
    }

    /** Where {@code kind} goes in {@link #ORDER}; apps after them all. */
    public static int rank(@Nullable String kind) {
        for (int i = 0; i < ORDER.length; i++) if (ORDER[i].equals(kind)) return i;
        return ORDER.length;
    }

    /**
     * Whether a media session in playback state {@code state} ({@code PlaybackState.STATE_*}) plays: playing, and every
     * state Android itself counts as active playback (buffering, connecting, skipping to a track, seeking), so a player
     * still buffering or between tracks stays the one that plays. Paused, stopped, none and error don't.
     */
    public static boolean plays(int state) {
        switch (state) {
            case android.media.session.PlaybackState.STATE_PLAYING:
            case android.media.session.PlaybackState.STATE_BUFFERING:
            case android.media.session.PlaybackState.STATE_CONNECTING:
            case android.media.session.PlaybackState.STATE_FAST_FORWARDING:
            case android.media.session.PlaybackState.STATE_REWINDING:
            case android.media.session.PlaybackState.STATE_SKIPPING_TO_NEXT:
            case android.media.session.PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case android.media.session.PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return true;
            default:
                return false;
        }
    }

    /** {@code s} trimmed and cut to {@link #TEXT_MAX}; null when empty. */
    @Nullable
    public static String text(@Nullable CharSequence s) {
        if (s == null) return null;
        String t = s.toString().trim();
        if (t.isEmpty()) return null;
        return t.length() > TEXT_MAX ? t.substring(0, TEXT_MAX) : t;
    }

    /** An Android package name, as the dock and the panes accept one. */
    public static boolean validPackage(@Nullable String s) {
        if (s == null || s.isEmpty() || s.length() > 255) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '.' || c == '_')) return false;
        }
        return true;
    }
}

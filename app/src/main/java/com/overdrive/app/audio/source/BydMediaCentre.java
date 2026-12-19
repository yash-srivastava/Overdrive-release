package com.overdrive.app.audio.source;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.widgets.AudioSources;

import java.lang.reflect.Method;
import java.util.HashMap;

/**
 * audiosrc: BYD's media centre and its radio, through the firmware's own classes, each looked up by reflection (any may
 * be missing on a firmware; then that part reads unknown and does nothing). Daemon only.
 *
 * <p>Switching follows the DiLink 3/4 framework's {@code android.media.MediaControl.controlMedia}: an intent
 * {@code byd.intent.action.START_MEDIA} to {@code com.byd.mediacenter}'s service with its mode, its action and a map of
 * parameters (with or without its screen, the music source). The names and numbers are read from that class itself, so
 * they are always the firmware's own. Its own start would fail in this process (Android knows no app for it), so the
 * intent goes out as the shell does it ({@code VehicleActuatorBridge.startDiLink5BackgroundServiceAsShell}). DAB, which
 * MediaControl doesn't take, and a firmware without MediaControl go through
 * {@code BYDAutoMultimediaDevice.controlMedia}, whose own mode numbers include it. Reading the source back is the
 * caller's: nothing here says the media centre obeyed.
 *
 * <p>Reads: {@code BYDAutoMultimediaDevice.getMediaType()} and {@code getPlayState()} (as BYD's own CarPlay app reads
 * them), and {@code BYDAutoRadioDevice.getRadioBand()} and {@code getCurFreq()}. Taps: their listeners, which BYD calls
 * on the main looper.
 */
final class BydMediaCentre {
    static final String MULTIMEDIA = "android.hardware.bydauto.multimedia.BYDAutoMultimediaDevice";
    static final String MEDIA_CONTROL = "android.media.MediaControl";
    static final String RADIO = "android.hardware.bydauto.radio.BYDAutoRadioDevice";
    /** BYDAutoMultimediaDevice.MULTIMEDIA_COMMAND_SUCCESS. */
    private static final int COMMAND_SUCCESS = 0;

    interface ContextSource {
        @Nullable Context get();
    }

    private final ContextSource contexts;
    private Object multimedia;
    private boolean multimediaProbed;
    private Object radio;
    private boolean radioProbed;
    private Class<?> mediaControl;
    private boolean mediaControlProbed;
    @Nullable private Object tap;
    @Nullable private Object radioTap;

    BydMediaCentre(@NonNull ContextSource contexts) {
        this.contexts = contexts;
    }

    // ── reads ────────────────────────────────────────────────────────────────────────────────────────────────────

    /** BYDAutoMultimediaDevice.getMediaType(), or -1. */
    int mediaType() {
        return intCall(multimedia(), "getMediaType");
    }

    /** BYDAutoMultimediaDevice.getPlayState() (0 playing, 1 paused, 2 stopped), or -1. */
    int playState() {
        return intCall(multimedia(), "getPlayState");
    }

    /** {band, frequency} as BYDAutoRadioDevice reports them, -1 each where unread. */
    @NonNull
    int[] radio() {
        Object r = radioDevice();
        return new int[]{intCall(r, "getRadioBand"), intCall(r, "getCurFreq")};
    }

    // ── switching ────────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether this firmware takes the media centre's switch (MediaControl, or the multimedia device's controlMedia). */
    boolean canSwitch() {
        return mediaControl() != null || controlMethod(multimedia()) != null;
    }

    /** Whether DAB can be switched to (only the multimedia device's controlMedia takes its mode). */
    boolean canSwitchDab() {
        Object dev = multimedia();
        return controlMethod(dev) != null && intField(dev == null ? null : dev.getClass(), "MODE_DAB", -1) >= 0;
    }

    /** Asks the media centre to play [kind] (AudioSources RADIO, DAB, BLUETOOTH, USB, LOCAL) without its screen. */
    boolean play(@NonNull String kind, @NonNull String caller) {
        return send(kind, "ACTION_PLAY", 1, caller);
    }

    /**
     * The media centre's own transport for [kind] (WidgetsContract AUDIO_PAUSE, AUDIO_NEXT, AUDIO_PREVIOUS, else play):
     * MediaControl's ACTION_PAUSE, ACTION_PLAY_NEXT and ACTION_PLAY_PRE, which its controlMedia takes for the radio and
     * the music sources alike (the radio's next and previous station).
     */
    boolean control(@NonNull String kind, int key, @NonNull String caller) {
        switch (key) {
            case com.overdrive.rails.widgets.WidgetsContract.AUDIO_PAUSE: return send(kind, "ACTION_PAUSE", 2, caller);
            case com.overdrive.rails.widgets.WidgetsContract.AUDIO_NEXT: return send(kind, "ACTION_PLAY_NEXT", 4, caller);
            case com.overdrive.rails.widgets.WidgetsContract.AUDIO_PREVIOUS: return send(kind, "ACTION_PLAY_PRE", 3, caller);
            default: return play(kind, caller);
        }
    }

    /** [kind]'s mode with MediaControl's (else the multimedia device's) action [action] ([fallback] its usual number). */
    private boolean send(String kind, String action, int fallback, String caller) {
        if (!AudioSources.DAB.equals(kind)) {
            Class<?> mc = mediaControl();
            if (mc != null) return startMedia(mc, kind, intField(mc, action, fallback), caller);
        }
        return controlMedia(kind, action, fallback);
    }

    /** MediaControl's intent, as its controlMedia builds it, started as the shell. */
    private boolean startMedia(Class<?> mc, String kind, int action, String caller) {
        int mode;
        int source = -1;
        switch (kind) {
            case AudioSources.RADIO: mode = intField(mc, "MODE_RADIO", 0); break;
            case AudioSources.BLUETOOTH: mode = intField(mc, "MODE_MUSIC", 1); source = intField(mc, "SOURCE_BTMUSIC", -1); break;
            case AudioSources.USB: mode = intField(mc, "MODE_MUSIC", 1); source = intField(mc, "SOURCE_USB", -1); break;
            case AudioSources.LOCAL: mode = intField(mc, "MODE_MUSIC", 1); source = intField(mc, "SOURCE_LOCAL", -1); break;
            default: return false;
        }
        if (mode < 0 || (!AudioSources.RADIO.equals(kind) && source < 0)) return false;
        Context ctx = contexts.get();
        if (ctx == null) return false;
        HashMap<String, String> param = new HashMap<>();
        param.put(stringField(mc, "PARAM_WITH_UI", "withui"), "false");
        param.put(stringField(mc, "PARAM_PACKAGE", "package"), caller);
        if (source >= 0) param.put(stringField(mc, "PARAM_SOURCE", "source"), String.valueOf(source));
        Intent i = new Intent(stringField(mc, "ACTION_START_MEDIA", "byd.intent.action.START_MEDIA"));
        i.setPackage(AudioSourceRules.MEDIA_CENTRE);
        i.putExtra(stringField(mc, "MEDIA_MODE", "MediaMode"), mode);
        i.putExtra(stringField(mc, "MEDIA_ACTION", "MediaAction"), action);
        i.putExtra(stringField(mc, "MEDIA_PARAM", "MediaParam"), param);
        ComponentName started = com.overdrive.app.byd.VehicleActuatorBridge.startDiLink5BackgroundServiceAsShell(ctx, i);
        return started != null;
    }

    /** BYDAutoMultimediaDevice.controlMedia(mode, [action], param), its own numbers. */
    private boolean controlMedia(String kind, String action, int fallback) {
        Object dev = multimedia();
        Method m = controlMethod(dev);
        if (dev == null || m == null) return false;
        Class<?> c = dev.getClass();
        int mode;
        int source = -1;
        switch (kind) {
            case AudioSources.RADIO: mode = intField(c, "MODE_RADIO", 0); break;
            case AudioSources.DAB: mode = intField(c, "MODE_DAB", -1); break;
            case AudioSources.BLUETOOTH: mode = intField(c, "MODE_MUSIC", 1); source = intField(c, "SOURCE_BTMUSIC", -1); break;
            case AudioSources.USB: mode = intField(c, "MODE_MUSIC", 1); source = intField(c, "SOURCE_USB", -1); break;
            case AudioSources.LOCAL: mode = intField(c, "MODE_MUSIC", 1); source = intField(c, "SOURCE_LOCAL", -1); break;
            default: return false;
        }
        if (mode < 0 || (kind.equals(AudioSources.BLUETOOTH) || kind.equals(AudioSources.USB) || kind.equals(AudioSources.LOCAL)) && source < 0) {
            return false;
        }
        try {
            Class<?> pc = m.getParameterTypes()[2];
            Object param = pc.getDeclaredConstructor(c).newInstance(dev);
            Method set = pc.getMethod("setParam", String.class, String.class);
            set.invoke(param, stringField(c, "PARAM_WITH_UI", "with_ui"), "false");
            if (source >= 0) set.invoke(param, stringField(c, "PARAM_SOURCE", "source"), String.valueOf(source));
            Object r = m.invoke(dev, mode, intField(c, action, fallback), param);
            return r instanceof Integer && (Integer) r == COMMAND_SUCCESS;
        } catch (Throwable t) {
            return false;
        }
    }

    @Nullable
    private static Method controlMethod(@Nullable Object dev) {
        if (dev == null) return null;
        for (Method m : dev.getClass().getMethods()) {
            if (!"controlMedia".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 3 && p[0] == int.class && p[1] == int.class) return m;
        }
        return null;
    }

    // ── taps ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Calls [changed] whenever the media centre changes its source or its play state; false where it can't. */
    boolean listen(@NonNull Runnable changed) {
        if (tap != null) return true;
        Object dev = multimedia();
        if (dev == null) return false;
        try {
            Object t = MediaTap.create(changed);
            if (!call(dev, "registerListener", t)) return false;
            tap = t;
            return true;
        } catch (Throwable unavailable) {
            // no AbsBYDAutoMultimediaListener on this firmware
            return false;
        }
    }

    void unlisten() {
        Object t = tap;
        tap = null;
        if (t != null) call(multimedia(), "unregisterListener", t);
    }

    /** Calls [changed] whenever the radio retunes; false where it can't. */
    boolean listenRadio(@NonNull Runnable changed) {
        if (radioTap != null) return true;
        Object dev = radioDevice();
        if (dev == null) return false;
        try {
            Object t = RadioTap.create(changed);
            if (!call(dev, "registerListener", t)) return false;
            radioTap = t;
            return true;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    void unlistenRadio() {
        Object t = radioTap;
        radioTap = null;
        if (t != null) call(radioDevice(), "unregisterListener", t);
    }

    /** Kept apart so a firmware without the class fails here, caught, and nowhere else. */
    private static final class MediaTap {
        static Object create(Runnable changed) {
            return new android.hardware.bydauto.multimedia.AbsBYDAutoMultimediaListener() {
                @Override
                public void onMediaTypeChanged(int type) {
                    changed.run();
                }

                @Override
                public void onPlayStateChanged(int state) {
                    changed.run();
                }
            };
        }
    }

    private static final class RadioTap {
        static Object create(Runnable changed) {
            return new android.hardware.bydauto.radio.AbsBYDAutoRadioListener() {
                @Override
                public void onCurFreqChanged(int radioState, int band, int frequency) {
                    changed.run();
                }

                @Override
                public void onRadioStateChanged(int state) {
                    changed.run();
                }
            };
        }
    }

    // ── reflection ───────────────────────────────────────────────────────────────────────────────────────────────

    @Nullable
    private Object multimedia() {
        if (multimediaProbed) return multimedia;
        multimediaProbed = true;
        Object dev = null;
        try {
            dev = com.overdrive.app.byd.BydDataCollector.getInstance().getMultimediaDevice();
        } catch (Throwable ignored) {
            // the collector isn't up
        }
        if (dev == null || !MULTIMEDIA.equals(dev.getClass().getName())) dev = instance(MULTIMEDIA);
        multimedia = dev;
        return dev;
    }

    @Nullable
    private Object radioDevice() {
        if (radioProbed) return radio;
        radioProbed = true;
        radio = instance(RADIO);
        return radio;
    }

    @Nullable
    private Class<?> mediaControl() {
        if (mediaControlProbed) return mediaControl;
        mediaControlProbed = true;
        try {
            Class<?> c = Class.forName(MEDIA_CONTROL);
            mediaControl = c.getField("ACTION_START_MEDIA").get(null) != null ? c : null;
        } catch (Throwable absent) {
            mediaControl = null;
        }
        return mediaControl;
    }

    @Nullable
    private Object instance(String className) {
        Context ctx = contexts.get();
        if (ctx == null) return null;
        try {
            return Class.forName(className).getMethod("getInstance", Context.class).invoke(null, ctx);
        } catch (Throwable absent) {
            return null;
        }
    }

    private static int intCall(@Nullable Object target, String method) {
        if (target == null) return -1;
        try {
            Object r = target.getClass().getMethod(method).invoke(target);
            return r instanceof Integer ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Calls [target].[method](arg) on the one-argument overload that takes [arg]; false when none does or it threw. */
    private static boolean call(@Nullable Object target, String method, Object arg) {
        if (target == null) return false;
        for (Method m : target.getClass().getMethods()) {
            if (!method.equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 1 || !p[0].isInstance(arg)) continue;
            try {
                m.invoke(target, arg);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    static int intField(@Nullable Class<?> c, String name, int fallback) {
        if (c == null) return fallback;
        try {
            return c.getField(name).getInt(null);
        } catch (Throwable t) {
            return fallback;
        }
    }

    static String stringField(@Nullable Class<?> c, String name, String fallback) {
        if (c == null) return fallback;
        try {
            Object v = c.getField(name).get(null);
            return v instanceof String && !((String) v).isEmpty() ? (String) v : fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }
}

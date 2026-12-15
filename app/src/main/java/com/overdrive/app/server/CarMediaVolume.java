package com.overdrive.app.server;

import android.media.AudioAttributes;

import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Lowers the car's media volume group for a turn on head units whose focus matrix does not duck
 * media (DiLink 5) and restores it afterwards; the shell daemon holds
 * android.car.permission.CAR_CONTROL_AUDIO_VOLUME. A marker lets the next daemon restore a
 * lowering a dead daemon left behind. Every entry point is called under MediaDuckControl's lock
 * except {@link #hasMarker()}.
 */
final class CarMediaVolume {

    private static final DaemonLogger logger = DaemonLogger.getInstance("CarMediaVolume");
    private static final String MARKER = ScratchRoot.path("overdrive_media_volume.state");
    private static final int ZONE = 0;
    private static Object audio;
    private static Method groupForUsage, groupVolume, groupMinVolume, setGroupVolume;

    private CarMediaVolume() {}

    /** A third of current, rounded, clamped to [max(1, min), current]. */
    static int loweredIndex(int current, int min) {
        return (int) Math.min(current, Math.max(Math.max(1, min), Math.round(current / 3.0)));
    }

    /** The saved index when the volume is still at the lowered one; -1 when the driver moved it. */
    static int restoreIndex(int saved, int lowered, int now) {
        return now == lowered ? saved : -1;
    }

    /** {saved, lowered} from the marker text, or null unless it is two non-negative integers with lowered < saved. */
    static int[] parseMarker(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (!t.matches("[0-9]{1,4} [0-9]{1,4}")) return null;
        int saved = Integer.parseInt(t.substring(0, t.indexOf(' ')));
        int lowered = Integer.parseInt(t.substring(t.indexOf(' ') + 1));
        return lowered < saved ? new int[] {saved, lowered} : null;
    }

    static boolean hasMarker() {
        try { return new File(MARKER).exists(); } catch (Throwable t) { return false; }
    }

    /** True on DiLink 5 once the car service and the media group resolve; the selection is checked each call. */
    static boolean available() {
        try { return DiLink5Platform.isSelected() && mediaGroup() >= 0; } catch (Throwable t) { return false; }
    }

    static boolean lower() {
        try {
            recover();
            if (hasMarker()) return false;
            int group = mediaGroup();
            if (group < 0) return false;
            int current = call(groupVolume, ZONE, group);
            int lowered = loweredIndex(current, call(groupMinVolume, ZONE, group));
            if (lowered >= current) return false;
            try {
                Files.write(new File(MARKER).toPath(), (current + " " + lowered).getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                logger.warn("Media volume marker not written: " + t.getMessage());
                return false;
            }
            try {
                call(setGroupVolume, ZONE, group, lowered, 0);
            } catch (Throwable t) {
                audio = null;
                logger.warn("Media volume write failed: " + t.getMessage());
                recover();
                return false;
            }
            logger.info("Media volume lowered: " + current + " -> " + lowered);
            return true;
        } catch (Throwable t) {
            audio = null;
            logger.warn("Media volume lower failed: " + t.getMessage());
            return false;
        }
    }

    static void recover() {
        File marker = new File(MARKER);
        try {
            if (!marker.exists()) return;
            int[] m = parseMarker(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8));
            if (m == null) { deleteMarker(); return; }
            int group = mediaGroup();
            if (group < 0) return;
            int now = call(groupVolume, ZONE, group);
            int target = restoreIndex(m[0], m[1], now);
            if (target < 0) {
                deleteMarker();
                logger.info("Media volume left at " + now + " (moved during the turn)");
                return;
            }
            call(setGroupVolume, ZONE, group, target, 0);
            deleteMarker();
            logger.info("Media volume restored: " + now + " -> " + target);
        } catch (Throwable t) {
            audio = null;
            logger.warn("Media volume recover failed: " + t.getMessage());
        }
    }

    private static int call(Method m, Object... args) throws Exception {
        Object r = m.invoke(audio, args);
        return r instanceof Number ? ((Number) r).intValue() : 0;
    }

    private static int mediaGroup() {
        if (audio == null && !resolveLocked()) return -1;
        try {
            Object id = groupForUsage.invoke(audio, ZONE, AudioAttributes.USAGE_MEDIA);
            return id instanceof Integer ? (Integer) id : -1;
        } catch (Throwable t) { audio = null; return -1; }
    }

    private static boolean resolveLocked() {
        if (audio != null) return true;
        try {
            Object binder = staticCall("android.os.ServiceManager", "getService", String.class, "car_service");
            Object car = binder == null ? null : staticCall("android.car.ICar$Stub", "asInterface", android.os.IBinder.class, binder);
            Object ab = car == null ? null : Class.forName("android.car.ICar").getMethod("getCarService", String.class).invoke(car, "audio");
            Object service = ab == null ? null : staticCall("android.car.media.ICarAudio$Stub", "asInterface", android.os.IBinder.class, ab);
            if (service == null) return false;
            Class<?> api = Class.forName("android.car.media.ICarAudio");
            groupForUsage = api.getMethod("getVolumeGroupIdForUsage", int.class, int.class);
            groupVolume = api.getMethod("getGroupVolume", int.class, int.class);
            groupMinVolume = api.getMethod("getGroupMinVolume", int.class, int.class);
            setGroupVolume = api.getMethod("setGroupVolume", int.class, int.class, int.class, int.class);
            audio = service;
            return true;
        } catch (Throwable t) { return false; }
    }

    private static Object staticCall(String cls, String name, Class<?> param, Object arg) throws Exception {
        return Class.forName(cls).getMethod(name, param).invoke(null, arg);
    }

    private static void deleteMarker() {
        File marker = new File(MARKER);
        if (marker.exists() && !marker.delete()) logger.warn("Media volume marker not deleted");
    }
}

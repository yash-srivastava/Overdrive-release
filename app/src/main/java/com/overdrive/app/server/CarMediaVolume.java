package com.overdrive.app.server;

import android.media.AudioAttributes;

import com.overdrive.app.camera.dilink5.DiLink5Platform;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.util.ScratchRoot;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Lowers the car's media volume group for a turn on head units whose focus matrix does not duck
 * media (DiLink 5) and restores it afterwards; the shell daemon holds
 * android.car.permission.CAR_CONTROL_AUDIO_VOLUME. A marker (saved level, lowered level and the
 * boot id) lets the next daemon restore a lowering a dead daemon left behind, and never applies to
 * another boot. Every entry point is called under MediaDuckControl's lock except
 * {@link #hasMarker()}.
 */
final class CarMediaVolume {

    /** The car calls, behind an interface so tests can fake the car service. */
    interface Car {
        /** The volume group for an AudioAttributes usage; -1 when the car has none. */
        int group(int usage) throws Exception;
        int volume(int group) throws Exception;
        int minVolume(int group) throws Exception;
        int maxVolume(int group) throws Exception;
        /** Older car services cannot say: false. */
        boolean muted(int group);
        void setVolume(int group, int index) throws Exception;
    }

    private static final DaemonLogger logger = DaemonLogger.getInstance("CarMediaVolume");
    private static final String BOOT_ID_PATH = "/proc/sys/kernel/random/boot_id";
    private static final String BOOT_ID = "[0-9a-fA-F-]{16,64}";
    private static final int ZONE = 0;

    // Test hooks: the car supplier, the marker file and the boot id; replaced, never edited.
    static Supplier<Car> resolver = CarMediaVolume::resolveCar;
    static File marker = new File(ScratchRoot.path("overdrive_media_volume.state"));
    static Supplier<String> bootId = CarMediaVolume::readBootId;
    /** The resolved car service; dropped when a call fails so the next one resolves afresh. */
    static Car car;

    private CarMediaVolume() {}

    /** The lowered volume never goes above this; a third of loud music would otherwise stay loud. */
    static final int LOWERED_MAX = 3;

    /** A third of current, capped at LOWERED_MAX, rounded, clamped to [max(1, min), current]. */
    static int loweredIndex(int current, int min) {
        int third = (int) Math.min(LOWERED_MAX, Math.round(current / 3.0));
        return (int) Math.min(current, Math.max(Math.max(1, min), third));
    }

    /** The saved index when the volume is still at the lowered one; -1 when the driver moved it. */
    static int restoreIndex(int saved, int lowered, int now) {
        return now == lowered ? saved : -1;
    }

    /**
     * {saved, lowered} from the marker text, or null unless it is exactly three fields: two
     * 1-4 digit numbers, then this boot's id.
     */
    static int[] parseMarker(String text, String bootId) {
        if (text == null || bootId == null) return null;
        String t = text.trim();
        if (!t.matches("[0-9]{1,4} [0-9]{1,4} \\S+")) return null;
        String[] fields = t.split(" ");
        if (!fields[2].equals(bootId)) return null;
        return new int[] {Integer.parseInt(fields[0]), Integer.parseInt(fields[1])};
    }

    /** The AudioAttributes usage for a channel name, or -1 when unknown. */
    static int usageForChannel(String channel) {
        if (channel == null) return -1;
        switch (channel.trim().toLowerCase(Locale.ROOT)) {
            case "media": return AudioAttributes.USAGE_MEDIA;
            case "navigation": return AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE;
            case "voice": return AudioAttributes.USAGE_ASSISTANT;
            case "phone":
            case "call": return AudioAttributes.USAGE_VOICE_COMMUNICATION;
            default: return -1;
        }
    }

    /** The marker file's text. */
    private static String readMarkerText() throws Exception {
        return new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8);
    }

    /** The parsed marker for this boot, or null when absent, unreadable or from another boot. */
    private static int[] markerFor(String boot) {
        if (boot == null || !hasMarker()) return null;
        try {
            return parseMarker(readMarkerText(), boot);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Writes the marker; false when it cannot be written. */
    private static boolean writeMarker(int saved, int lowered, String boot) {
        try {
            Files.write(marker.toPath(), (saved + " " + lowered + " " + boot)
                    .getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Throwable t) {
            logger.warn("Media volume marker not written: " + t.getMessage());
            return false;
        }
    }

    /** True when a channel's group is the media group (the group of USAGE_MEDIA). */
    private static boolean isMediaGroup(int usage, int group) {
        if (usage == AudioAttributes.USAGE_MEDIA) return true;
        return group >= 0 && groupFor(AudioAttributes.USAGE_MEDIA) == group;
    }

    /** {current, min, max} of a channel's car volume group, or null. */
    static int[] level(String channel) {
        try {
            int usage = usageForChannel(channel);
            if (usage < 0) return null;
            int group = groupFor(usage);
            if (group < 0) return null;
            boolean media = isMediaGroup(usage, group);
            Car c = car;
            if (c == null) return null;
            int min = c.minVolume(group);
            int max = c.maxVolume(group);
            if (max <= 0) return null;
            int current = c.volume(group);
            if (media) {
                int[] m = markerFor(bootId.get());
                if (m != null && current == m[1]) current = m[0];
            }
            return new int[] {current, min, max};
        } catch (Throwable t) {
            car = null;
            return null;
        }
    }

    /** Clamps {@code index} to the group's range and applies it; the applied index, or -1. */
    static int set(String channel, int index) {
        try {
            int usage = usageForChannel(channel);
            if (usage < 0) return -1;
            int group = groupFor(usage);
            if (group < 0) return -1;
            boolean media = isMediaGroup(usage, group);
            Car c = car;
            if (c == null) return -1;
            int min = c.minVolume(group);
            int max = c.maxVolume(group);
            if (max <= 0) return -1;
            int applied = Math.max(min, Math.min(max, index));
            if (media) {
                String boot = bootId.get();
                int[] m = markerFor(boot);
                if (m != null) {
                    if (c.volume(group) == m[1]) {
                        if (!writeMarker(applied, m[1], boot)) return -1;
                        logger.info("Media volume after the turn: " + m[0] + " -> " + applied);
                        return applied;
                    }
                    deleteMarker();
                }
            }
            c.setVolume(group, applied);
            logger.info("Car volume set: " + channel + " -> " + applied);
            return applied;
        } catch (Throwable t) {
            car = null;
            return -1;
        }
    }

    /** The kernel's boot id, trimmed, or null when it cannot be read or does not look like one. */
    static String readBootId() {
        try {
            String id = new String(Files.readAllBytes(new File(BOOT_ID_PATH).toPath()),
                    StandardCharsets.UTF_8).trim();
            return id.matches(BOOT_ID) ? id : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean hasMarker() {
        try { return marker.exists(); } catch (Throwable t) { return false; }
    }

    /** True on DiLink 5 once the car service resolves and the assistant's own group is usable. */
    static boolean available() {
        try { return DiLink5Platform.isSelected() && usable(); } catch (Throwable t) { return false; }
    }

    /**
     * True when media and the assistant have separate groups, the assistant's one is not muted and
     * can be heard: only then does lowering media leave the assistant audible.
     */
    static boolean usable() {
        try {
            int media = groupFor(AudioAttributes.USAGE_MEDIA);
            int reply = groupFor(AudioAttributes.USAGE_ASSISTANT);
            Car c = car;
            if (c == null || reply < 0) return false;
            return replyGroupUsable(media, reply, c.volume(reply), c.muted(reply));
        } catch (Throwable t) {
            car = null;
            return false;
        }
    }

    /** The assistant's reply must come out of a group of its own that is not muted and is audible. */
    static boolean replyGroupUsable(int mediaGroup, int replyGroup, int replyVolume, boolean replyMuted) {
        return mediaGroup >= 0 && replyGroup >= 0 && replyGroup != mediaGroup
                && !replyMuted && replyVolume > 0;
    }

    static boolean lower() {
        try {
            String boot = bootId.get();
            if (boot == null) {
                logger.warn("Media volume not lowered: no boot id");
                return false;
            }
            recover();
            if (hasMarker()) return false;
            int group = groupFor(AudioAttributes.USAGE_MEDIA);
            if (group < 0) return false;
            Car c = car;
            if (c == null) return false;
            int current = c.volume(group);
            int lowered = loweredIndex(current, c.minVolume(group));
            if (lowered >= current) return false;
            if (!writeMarker(current, lowered, boot)) return false;
            try {
                c.setVolume(group, lowered);
            } catch (Throwable t) {
                car = null;
                logger.warn("Media volume write failed: " + t.getMessage());
                recover();
                return false;
            }
            logger.info("Media volume lowered: " + current + " -> " + lowered);
            return true;
        } catch (Throwable t) {
            car = null;
            logger.warn("Media volume lower failed: " + t.getMessage());
            return false;
        }
    }

    static void recover() {
        File file = marker;
        try {
            if (!file.exists()) return;
            String boot = bootId.get();
            if (boot == null) return;
            int[] m = parseMarker(readMarkerText(), boot);
            if (m == null) {
                deleteMarker();
                logger.info("Media volume marker from another boot or unreadable; volume left alone");
                return;
            }
            int group = groupFor(AudioAttributes.USAGE_MEDIA);
            if (group < 0) return;
            Car c = car;
            if (c == null) return;
            int now = c.volume(group);
            int target = restoreIndex(m[0], m[1], now);
            if (target < 0) {
                deleteMarker();
                logger.info("Media volume left at " + now + " (moved during the turn)");
                return;
            }
            c.setVolume(group, target);
            deleteMarker();
            logger.info("Media volume restored: " + now + " -> " + target);
        } catch (Throwable t) {
            car = null;
            logger.warn("Media volume recover failed: " + t.getMessage());
        }
    }

    static void deleteMarker() {
        File file = marker;
        if (file.exists() && !file.delete()) logger.warn("Media volume marker not deleted");
    }

    /** The group for {@code usage}, with one fresh-binder retry after a failed or missing answer. */
    private static int groupFor(int usage) {
        int group = groupOnce(usage);
        if (group >= 0) return group;
        car = null;
        return groupOnce(usage);
    }

    private static int groupOnce(int usage) {
        Car c = carOrResolve();
        try {
            return c == null ? -1 : c.group(usage);
        } catch (Throwable t) {
            car = null;
            return -1;
        }
    }

    private static Car carOrResolve() {
        if (car == null) car = resolver.get();
        return car;
    }

    private static Car resolveCar() {
        try {
            Object binder = staticCall("android.os.ServiceManager", "getService", String.class, "car_service");
            Object carService = binder == null ? null
                    : staticCall("android.car.ICar$Stub", "asInterface", android.os.IBinder.class, binder);
            Object audioBinder = carService == null ? null
                    : Class.forName("android.car.ICar").getMethod("getCarService", String.class)
                            .invoke(carService, "audio");
            Object service = audioBinder == null ? null
                    : staticCall("android.car.media.ICarAudio$Stub", "asInterface",
                            android.os.IBinder.class, audioBinder);
            return service == null ? null : new ReflectionCar(service);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object staticCall(String cls, String name, Class<?> param, Object arg) throws Exception {
        return Class.forName(cls).getMethod(name, param).invoke(null, arg);
    }

    /** The car service reached through ICarAudio's binder, as the daemon did before the Car seam. */
    private static final class ReflectionCar implements Car {
        private final Object service;
        private final Method groupForUsage;
        private final Method groupVolume;
        private final Method groupMinVolume;
        private final Method groupMaxVolume;
        private final Method setGroupVolume;
        /** Null on car services that predate isVolumeGroupMuted ("not muted" then). */
        private final Method isGroupMuted;

        ReflectionCar(Object service) throws Exception {
            Class<?> api = Class.forName("android.car.media.ICarAudio");
            this.service = service;
            groupForUsage = api.getMethod("getVolumeGroupIdForUsage", int.class, int.class);
            groupVolume = api.getMethod("getGroupVolume", int.class, int.class);
            groupMinVolume = api.getMethod("getGroupMinVolume", int.class, int.class);
            groupMaxVolume = api.getMethod("getGroupMaxVolume", int.class, int.class);
            setGroupVolume = api.getMethod("setGroupVolume", int.class, int.class, int.class, int.class);
            isGroupMuted = mutedMethod(api);
        }

        private static Method mutedMethod(Class<?> api) {
            try {
                return api.getMethod("isVolumeGroupMuted", int.class, int.class);
            } catch (Throwable t) {
                return null;
            }
        }

        @Override
        public int group(int usage) throws Exception {
            Object id = groupForUsage.invoke(service, ZONE, usage);
            return id instanceof Integer ? (Integer) id : -1;
        }

        @Override
        public int volume(int group) throws Exception {
            return number(groupVolume.invoke(service, ZONE, group));
        }

        @Override
        public int minVolume(int group) throws Exception {
            return number(groupMinVolume.invoke(service, ZONE, group));
        }

        @Override
        public int maxVolume(int group) throws Exception {
            return number(groupMaxVolume.invoke(service, ZONE, group));
        }

        @Override
        public boolean muted(int group) {
            if (isGroupMuted == null) return false;
            try {
                return Boolean.TRUE.equals(isGroupMuted.invoke(service, ZONE, group));
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public void setVolume(int group, int index) throws Exception {
            setGroupVolume.invoke(service, ZONE, group, index, 0);
        }

        private static int number(Object value) {
            return value instanceof Number ? ((Number) value).intValue() : 0;
        }
    }
}

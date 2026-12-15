package com.overdrive.app.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The DiLink 5 media-volume lowering: the lowered index, whether the driver moved the volume
 * during the turn, the marker's format (it carries the boot id), the retry after a stale binder,
 * and when the assistant's own group makes the lowering worthwhile at all.
 */
public class CarMediaVolumeTest {

    private static final int MEDIA = 1;
    private static final int ASSISTANT = 5;
    private static final String BOOT = "3f1a9c2e-5b7d-4a10-9e88-0c2d6f4b1a77";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private FakeCar car;
    /** Binders handed out in order; the last one repeats. */
    private final List<CarMediaVolume.Car> supplied = new ArrayList<>();
    private int suppliedAt;

    // The hooks as they were, restored in tearDown.
    private Supplier<CarMediaVolume.Car> originalResolver;
    private File originalMarker;
    private Supplier<String> originalBootId;

    @Before
    public void setUp() {
        originalResolver = CarMediaVolume.resolver;
        originalMarker = CarMediaVolume.marker;
        originalBootId = CarMediaVolume.bootId;
        car = new FakeCar();
        supplied.add(car);
        CarMediaVolume.resolver = this::next;
        CarMediaVolume.marker = new File(folder.getRoot(), "overdrive_media_volume.state");
        CarMediaVolume.bootId = () -> BOOT;
        CarMediaVolume.car = null;
    }

    @After
    public void tearDown() {
        CarMediaVolume.resolver = originalResolver;
        CarMediaVolume.marker = originalMarker;
        CarMediaVolume.bootId = originalBootId;
        CarMediaVolume.car = null;
    }

    @Test
    public void theLoweredIndexIsAThirdRoundedAndClamped() {
        assertEquals(3, CarMediaVolume.loweredIndex(10, 0));
        assertEquals(1, CarMediaVolume.loweredIndex(4, 0));
        assertEquals(1, CarMediaVolume.loweredIndex(2, 0));
        assertEquals(1, CarMediaVolume.loweredIndex(1, 0));
        assertEquals(0, CarMediaVolume.loweredIndex(0, 0));
        assertEquals(13, CarMediaVolume.loweredIndex(39, 0));
        assertEquals(5, CarMediaVolume.loweredIndex(6, 5));
        assertEquals(3, CarMediaVolume.loweredIndex(3, 5));
    }

    @Test
    public void theSavedIndexComesBackOnlyWhileTheVolumeIsStillLowered() {
        assertEquals(9, CarMediaVolume.restoreIndex(9, 3, 3));
        assertEquals(-1, CarMediaVolume.restoreIndex(9, 3, 8));
        assertEquals(-1, CarMediaVolume.restoreIndex(9, 3, 1));
    }

    @Test
    public void theMarkerIsTwoOneToFourDigitNumbersThenThisBootsId() {
        assertArrayEquals(new int[] {9, 3}, CarMediaVolume.parseMarker("9 3 " + BOOT, BOOT));
        assertArrayEquals(new int[] {12, 4}, CarMediaVolume.parseMarker(" 12 4 " + BOOT + " ", BOOT));
        assertNull(CarMediaVolume.parseMarker("garbage", BOOT));
        assertNull(CarMediaVolume.parseMarker(null, BOOT));
        assertNull(CarMediaVolume.parseMarker("", BOOT));
        assertNull(CarMediaVolume.parseMarker("9", BOOT));
        assertNull(CarMediaVolume.parseMarker("-9 3 " + BOOT, BOOT));
        assertNull(CarMediaVolume.parseMarker("9 -3 " + BOOT, BOOT));
        assertNull(CarMediaVolume.parseMarker("3 3 " + BOOT, BOOT));
        assertNull(CarMediaVolume.parseMarker("2 3 " + BOOT, BOOT));
        assertNull(CarMediaVolume.parseMarker("9 3", BOOT));
        assertNull(CarMediaVolume.parseMarker("9 3 1", BOOT));
        assertNull(CarMediaVolume.parseMarker("9 3 " + BOOT + " extra", BOOT));
        assertNull(CarMediaVolume.parseMarker("9 3 " + BOOT, "another-boot-id-0000"));
        assertNull(CarMediaVolume.parseMarker("9 3 " + BOOT, null));
    }

    @Test
    public void lowerThenRecoverPutsTheSavedLevelBackAndDeletesTheMarker() {
        assertTrue(CarMediaVolume.lower());
        assertEquals(3, car.levels.get(MEDIA).intValue());
        assertTrue(CarMediaVolume.hasMarker());
        assertEquals("10 3 " + BOOT, readMarker());

        CarMediaVolume.recover();
        assertEquals(10, car.levels.get(MEDIA).intValue());
        assertFalse(CarMediaVolume.hasMarker());
        assertEquals(2, car.setCalls);
    }

    @Test
    public void aFailedRecoverLeavesTheMarkerForALaterOneThatRestores() {
        assertTrue(CarMediaVolume.lower());
        car.failing = true;
        CarMediaVolume.recover();
        assertTrue(CarMediaVolume.hasMarker());
        assertEquals(3, car.levels.get(MEDIA).intValue());

        car.failing = false;
        CarMediaVolume.recover();
        assertEquals(10, car.levels.get(MEDIA).intValue());
        assertFalse(CarMediaVolume.hasMarker());
    }

    @Test
    public void aStaleBinderIsReplacedWithinOneRecover() throws Exception {
        writeMarker("10 3 " + BOOT);
        FakeCar fresh = new FakeCar();
        fresh.levels.put(MEDIA, 3);
        supplied.clear();
        supplied.add(car);      // the stale binder: every call throws
        supplied.add(fresh);
        car.failing = true;

        CarMediaVolume.recover();
        assertEquals(10, fresh.levels.get(MEDIA).intValue());
        assertFalse(CarMediaVolume.hasMarker());
    }

    @Test
    public void aStaleCachedBinderIsReplacedWithinOneLower() {
        FakeCar fresh = new FakeCar();
        supplied.clear();
        supplied.add(fresh);
        car.failing = true;
        CarMediaVolume.car = car;

        assertTrue(CarMediaVolume.lower());
        assertEquals(3, fresh.levels.get(MEDIA).intValue());
        assertTrue(CarMediaVolume.hasMarker());
    }

    @Test
    public void theDriverMovedTheVolumeSoRecoverKeepsIt() {
        assertTrue(CarMediaVolume.lower());
        car.levels.put(MEDIA, 7);
        CarMediaVolume.recover();
        assertEquals(7, car.levels.get(MEDIA).intValue());
        assertFalse(CarMediaVolume.hasMarker());
        assertEquals(1, car.setCalls);
    }

    @Test
    public void aMarkerFromAnotherBootIsDeletedAndTheVolumeIsNotTouched() throws Exception {
        writeMarker("10 3 0000-1111-2222-3333");
        car.levels.put(MEDIA, 3);
        CarMediaVolume.recover();
        assertEquals(3, car.levels.get(MEDIA).intValue());
        assertFalse(CarMediaVolume.hasMarker());
        assertEquals(0, car.setCalls);
    }

    @Test
    public void nothingIsLoweredWithoutABootId() {
        CarMediaVolume.bootId = () -> null;
        assertFalse(CarMediaVolume.lower());
        assertEquals(10, car.levels.get(MEDIA).intValue());
        assertFalse(CarMediaVolume.hasMarker());
    }

    @Test
    public void theAssistantGroupMustBeSeparateAudibleAndUnmuted() {
        assertTrue(CarMediaVolume.replyGroupUsable(MEDIA, ASSISTANT, 8, false));
        assertFalse(CarMediaVolume.replyGroupUsable(MEDIA, MEDIA, 8, false));
        assertFalse(CarMediaVolume.replyGroupUsable(MEDIA, -1, 8, false));
        assertFalse(CarMediaVolume.replyGroupUsable(-1, ASSISTANT, 8, false));
        assertFalse(CarMediaVolume.replyGroupUsable(MEDIA, ASSISTANT, 0, false));
        assertFalse(CarMediaVolume.replyGroupUsable(MEDIA, ASSISTANT, 8, true));

        assertTrue(CarMediaVolume.usable());
        car.levels.put(ASSISTANT, 0);
        assertFalse(CarMediaVolume.usable());
        car.levels.put(ASSISTANT, 8);
        car.mutedGroups.add(ASSISTANT);
        assertFalse(CarMediaVolume.usable());
        car.mutedGroups.clear();
        car.groups.remove(android.media.AudioAttributes.USAGE_ASSISTANT);
        assertFalse(CarMediaVolume.usable());
        car.groups.put(android.media.AudioAttributes.USAGE_ASSISTANT, MEDIA);
        assertFalse(CarMediaVolume.usable());
    }

    @Test
    public void aStaleBinderIsReplacedForUsableToo() {
        car.failing = true;
        FakeCar fresh = new FakeCar();
        supplied.clear();
        supplied.add(car);
        supplied.add(fresh);
        assertTrue(CarMediaVolume.usable());
    }

    @Test
    public void deleteMarkerRemovesTheMarker() {
        assertTrue(CarMediaVolume.lower());
        assertTrue(CarMediaVolume.hasMarker());
        CarMediaVolume.deleteMarker();
        assertFalse(CarMediaVolume.hasMarker());
        assertEquals(3, car.levels.get(MEDIA).intValue());
    }

    // ---- fixtures ----

    private CarMediaVolume.Car next() {
        CarMediaVolume.Car c = supplied.get(Math.min(suppliedAt, supplied.size() - 1));
        suppliedAt++;
        return c;
    }

    private void writeMarker(String text) throws Exception {
        Files.write(CarMediaVolume.marker.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private String readMarker() {
        try {
            return new String(Files.readAllBytes(CarMediaVolume.marker.toPath()),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** A car service stand-in: media level 10, assistant level 8, one group each. */
    private static final class FakeCar implements CarMediaVolume.Car {
        final Map<Integer, Integer> groups = new HashMap<>();
        final Map<Integer, Integer> levels = new HashMap<>();
        final Set<Integer> mutedGroups = new HashSet<>();
        boolean failing;
        int setCalls;

        FakeCar() {
            groups.put(android.media.AudioAttributes.USAGE_MEDIA, MEDIA);
            groups.put(android.media.AudioAttributes.USAGE_ASSISTANT, ASSISTANT);
            levels.put(MEDIA, 10);
            levels.put(ASSISTANT, 8);
        }

        @Override
        public int group(int usage) throws Exception {
            if (failing) throw new IllegalStateException("car service gone");
            Integer group = groups.get(usage);
            return group == null ? -1 : group;
        }

        @Override
        public int volume(int group) throws Exception {
            if (failing) throw new IllegalStateException("car service gone");
            Integer level = levels.get(group);
            return level == null ? 0 : level;
        }

        @Override
        public int minVolume(int group) {
            return 0;
        }

        @Override
        public boolean muted(int group) {
            return mutedGroups.contains(group);
        }

        @Override
        public void setVolume(int group, int index) throws Exception {
            if (failing) throw new IllegalStateException("car service gone");
            setCalls++;
            levels.put(group, index);
        }
    }
}

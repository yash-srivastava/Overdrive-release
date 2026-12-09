package com.overdrive.app.launcher.layout;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.launcher.ClusterTask;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

public class ClusterLayoutAppOverlayTest {
    private static final List<ClusterTask> TASKS = Arrays.asList(
            new ClusterTask(5, 0, "com.example.launcher", true),
            new ClusterTask(31, 7, "com.example.phone", true));

    @Test public void taskOnDisplayIsFound() {
        assertTrue(ClusterLayoutAppOverlay.hasTask(TASKS, 7));
        assertTrue(ClusterLayoutAppOverlay.hasTask(TASKS, 0));
    }

    @Test public void emptyOrMissingDisplayHasNoTask() {
        assertFalse(ClusterLayoutAppOverlay.hasTask(TASKS, 17));
        assertFalse(ClusterLayoutAppOverlay.hasTask(Collections.emptyList(), 7));
    }

    @Test public void unreadableListKeepsTheOverlay() {
        assertTrue(ClusterLayoutAppOverlay.hasTask(null, 7));
    }

    @Test public void overlayCoversTheMapSlotOnly() {
        List<int[]> boxes = Arrays.asList(
                new int[] {0, 0, 1200, 720}, new int[] {1200, 0, 600, 720});
        assertArrayEquals(new int[] {1200, 0, 600, 720}, ClusterLayoutAppOverlay.chooseArea(boxes, 1));
    }

    @Test public void withoutMapSlotTheLargestSlotIsUsed() {
        List<int[]> boxes = Arrays.asList(
                new int[] {0, 0, 400, 720}, new int[] {400, 0, 900, 720}, new int[] {1300, 0, 0, 720});
        assertArrayEquals(new int[] {400, 0, 900, 720}, ClusterLayoutAppOverlay.chooseArea(boxes, -1));
    }

    @Test public void noSlotsNoArea() {
        assertNull(ClusterLayoutAppOverlay.chooseArea(Collections.emptyList(), -1));
    }
}

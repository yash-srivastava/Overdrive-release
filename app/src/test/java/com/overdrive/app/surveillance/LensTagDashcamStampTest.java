package com.overdrive.app.surveillance;

import org.junit.Test;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LensTagDashcamStampTest {
    @Test public void composedLayoutWinsOverTheSetting() {
        // Dashcam setting, but the capture took the full-frame branch: the file is the native mosaic.
        assertFalse(LensTag.stampsDashcam(true, Boolean.FALSE, false));
        assertTrue(LensTag.stampsDashcam(true, Boolean.TRUE, false));
        assertTrue(LensTag.stampsDashcam(false, Boolean.TRUE, false));
    }

    @Test public void unknownCompositionFollowsTheSetting() {
        assertTrue(LensTag.stampsDashcam(true, null, false));
        assertFalse(LensTag.stampsDashcam(false, null, false));
    }

    @Test public void gridTaggedClipIsNeverDashcam() {
        assertFalse(LensTag.stampsDashcam(true, Boolean.TRUE, true));
        assertFalse(LensTag.stampsDashcam(true, null, true));
    }

    @Test public void rememberedStateIsKeyedByPathAndClearable() {
        File clip = new File("lens-tag-dashcam-test/cam_1.mp4");
        assertNull(LensTag.dashcamForFile(clip));
        LensTag.rememberDashcam(clip, Boolean.FALSE);
        assertEquals(Boolean.FALSE, LensTag.dashcamForFile(new File(clip.getPath())));
        assertFalse(LensTag.stampsDashcam(clip, true, null, null));
        LensTag.rememberDashcam(clip, null);
        assertNull(LensTag.dashcamForFile(clip));
        assertTrue(LensTag.stampsDashcam(clip, true, null, null));
    }
}

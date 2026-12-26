package com.overdrive.app.daemon.telegram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EventCommandHandlerTest {
    @Test
    public void manualEventsUseSplitLargeVideosSetting() {
        long large = EventCommandHandler.MAX_VIDEO_SIZE_BYTES + 1;
        assertFalse(EventCommandHandler.canDownload(large, false));
        assertTrue(EventCommandHandler.canDownload(large, true));
        assertTrue(EventCommandHandler.canDownload(
                EventCommandHandler.MAX_VIDEO_SIZE_BYTES, false));
    }

    @Test
    public void legendOmitsSizeWarningWhenSplittingIsOn() {
        String all = "⏺️ Recording  ⚠️ >50 MB  📥 Ready";
        assertEquals(all, EventCommandHandler.legend(all, false));
        assertEquals("⏺️ Recording  📥 Ready", EventCommandHandler.legend(all, true));
    }
}

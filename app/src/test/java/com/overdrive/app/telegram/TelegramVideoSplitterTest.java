package com.overdrive.app.telegram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TelegramVideoSplitterTest {
    @Test
    public void splitsOnlyAtSyncFrameAfterTarget() {
        assertFalse(TelegramVideoSplitter.shouldSplit(
                TelegramVideoSplitter.TARGET_PART_BYTES - 1, true, 10));
        assertFalse(TelegramVideoSplitter.shouldSplit(
                TelegramVideoSplitter.TARGET_PART_BYTES, false, 10));
        assertFalse(TelegramVideoSplitter.shouldSplit(
                TelegramVideoSplitter.TARGET_PART_BYTES, true, 0));
        assertTrue(TelegramVideoSplitter.shouldSplit(
                TelegramVideoSplitter.TARGET_PART_BYTES, true, 10));
    }

    @Test
    public void keepsAReserveFreeOnInternalStorage() {
        assertTrue(TelegramVideoSplitter.hasRoom(2_500_000_000L, 500_000_000L));
        assertFalse(TelegramVideoSplitter.hasRoom(2_499_999_999L, 500_000_000L));
        assertFalse(TelegramVideoSplitter.hasRoom(0L, 60_000_000L));
    }

    @Test
    public void estimatesPartsWithHeadroom() {
        assertEquals(0, TelegramVideoSplitter.estimatedParts(0));
        assertEquals(1, TelegramVideoSplitter.estimatedParts(45_000_000L));
        assertEquals(2, TelegramVideoSplitter.estimatedParts(60_000_000L));
        assertEquals(3, TelegramVideoSplitter.estimatedParts(91_000_000L));
    }

    @Test
    public void captionsKeepOriginalTextAndPartNumber() {
        assertEquals("Part 1/2", TelegramVideoSplitter.partCaption(null, 1, 2));
        assertEquals("Critical event\nPart 2/2",
                TelegramVideoSplitter.partCaption("Critical event", 2, 2));
    }
}

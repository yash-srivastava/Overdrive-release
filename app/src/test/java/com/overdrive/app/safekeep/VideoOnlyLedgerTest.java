package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class VideoOnlyLedgerTest {
    private final Ledger ledger = new Ledger();

    @Before
    public void openLedger() {
        assertTrue(ledger.open("jdbc:h2:mem:videoOnlyLedger"));
    }

    @After
    public void closeLedger() {
        ledger.close();
    }

    private Ledger.Item item(String dest, Naming.Kind kind, String name) {
        Ledger.Item it = new Ledger.Item();
        it.destId = dest;
        it.lane = SafeKeepConfig.Lane.ARCHIVE.id;
        it.kind = kind.name();
        it.logicalKey = Naming.fileKey(name);
        it.remotePath = "old/" + name;
        return it;
    }

    @Test
    public void skippingCompanionsLeavesVideosHistoryAndOtherDestinationsAlone() {
        Ledger.Item video = item("phone", Naming.Kind.LOOP_CLIP, "cam1_20240229_140312.mp4");
        long done = ledger.insertIfAbsent(video);
        assertTrue(done > 0);
        ledger.markDone(done, video.remotePath, null, null, 100L);
        Ledger.Item metadata = item("phone", Naming.Kind.CLIP_SIDECAR, "cam1_20240229_140312.json");
        long sidecar = ledger.insertIfAbsent(metadata);
        long thumbnail = ledger.insertIfAbsent(item("phone", Naming.Kind.EVENT_SIDECAR, "event_20240229_140312.jpg"));
        long other = ledger.insertIfAbsent(item("nas", Naming.Kind.CLIP_SIDECAR, "cam1_20240229_140312.json"));
        long pending = ledger.insertIfAbsent(item("phone", Naming.Kind.LOOP_CLIP, "cam1_20240229_140412.mp4"));
        assertTrue(sidecar > 0 && thumbnail > 0 && other > 0 && pending > 0);

        assertEquals(1, ledger.skipExcludedSidecars("phone", false));
        assertEquals(Ledger.SKIPPED, ledger.get(thumbnail).state);
        assertEquals(Ledger.PENDING, ledger.get(sidecar).state);
        assertEquals(1, ledger.skipExcludedSidecars("phone", true));
        assertEquals(Ledger.SKIPPED, ledger.get(sidecar).state);
        assertEquals(Ledger.PENDING, ledger.get(other).state);
        assertEquals(Ledger.PENDING, ledger.get(pending).state);
        assertEquals("old/cam1_20240229_140412.mp4", ledger.get(pending).remotePath);
        assertFalse(ledger.hasRowFor("phone", metadata.logicalKey));

        // Re-enabling sidecars can revive a system-skipped row, but a completed clip remains known.
        assertEquals(1, ledger.reviveSkipped("phone", metadata.logicalKey, metadata.lane, 2, 100L, 100L));
        assertEquals(Ledger.PENDING, ledger.get(sidecar).state);
        video.remotePath = "2024-02-29/cam1_20240229_140312.mp4";
        assertTrue(ledger.hasRowFor("phone", video.logicalKey));
        assertEquals(-1L, ledger.insertIfAbsent(video));
        assertEquals(Ledger.DONE, ledger.get(done).state);
        assertEquals("old/cam1_20240229_140312.mp4", ledger.get(done).remotePath);
    }

    @Test
    public void offlineDeferralDoesNotSpendRetryBudgetOrDiscardSession() {
        long id = ledger.insertIfAbsent(item("phone", Naming.Kind.LOOP_CLIP, "cam1_20240229_140312.mp4"));
        assertTrue(id > 0);
        ledger.saveSession(id, "{}", 42L);
        ledger.markRetry(id, "NETWORK", "connection lost", 10L, true);
        ledger.markRetry(id, "waiting_destination", "waiting_destination", 20L, false);
        Ledger.Item row = ledger.get(id);
        assertEquals(Ledger.PENDING, row.state);
        assertEquals(1, row.attempts);
        assertEquals(1, row.totalAttempts);
        assertEquals(42L, row.bytesConfirmed);
        assertEquals("{}", row.sessionJson);
        assertEquals(20L, row.nextAttemptAt);
    }
}

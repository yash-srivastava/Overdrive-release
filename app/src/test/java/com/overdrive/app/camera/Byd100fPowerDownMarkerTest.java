package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** #1911: the BYD100F parked power-down survives a daemon restart in the same boot only. */
public class Byd100fPowerDownMarkerTest {

    private static final String BOOT = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0";
    private static final String OTHER_BOOT = "11111111-2222-3333-4444-555555555555";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void noRecordNothingToDo() {
        for (Boolean acc : new Boolean[] {Boolean.TRUE, Boolean.FALSE, null}) {
            assertEquals(Byd100fPowerDownMarker.RESTORE_NONE,
                Byd100fPowerDownMarker.restoreDecision(null, false, BOOT, acc));
        }
    }

    @Test
    public void sameBootParkedHolds() {
        // The 21:06 restart: same boot, still parked. The camera must stay closed.
        assertEquals(Byd100fPowerDownMarker.RESTORE_HOLD,
            Byd100fPowerDownMarker.restoreDecision(BOOT, true, BOOT, Boolean.TRUE));
        // ACC not known yet: hold; an ACC ON report ends the hold right after.
        assertEquals(Byd100fPowerDownMarker.RESTORE_HOLD,
            Byd100fPowerDownMarker.restoreDecision(BOOT, true, BOOT, null));
    }

    @Test
    public void accOnRebootOrUnreadableRecordClears() {
        assertEquals(Byd100fPowerDownMarker.RESTORE_CLEAR,
            Byd100fPowerDownMarker.restoreDecision(BOOT, true, BOOT, Boolean.FALSE));
        assertEquals(Byd100fPowerDownMarker.RESTORE_CLEAR,
            Byd100fPowerDownMarker.restoreDecision(OTHER_BOOT, true, BOOT, Boolean.TRUE));
        assertEquals(Byd100fPowerDownMarker.RESTORE_CLEAR,
            Byd100fPowerDownMarker.restoreDecision(null, true, BOOT, Boolean.TRUE));
        // Boot id unknown: a reboot could not be told apart, so never hold on it.
        assertEquals(Byd100fPowerDownMarker.RESTORE_CLEAR,
            Byd100fPowerDownMarker.restoreDecision(BOOT, true, null, Boolean.TRUE));
    }

    @Test
    public void writeReadClearRoundTrip() throws Exception {
        File f = new File(tmp.getRoot(), Byd100fPowerDownMarker.FILE_NAME);
        Byd100fPowerDownMarker m = new Byd100fPowerDownMarker(f);
        assertFalse(m.exists());
        assertNull(m.readBootId());
        assertTrue(m.write(BOOT, 1_796_928_275_840L));
        assertTrue(m.exists());
        assertEquals(BOOT, m.readBootId());
        assertEquals(Byd100fPowerDownMarker.RESTORE_HOLD, Byd100fPowerDownMarker.restoreDecision(
            m.readBootId(), m.exists(), BOOT, Boolean.TRUE));
        assertEquals(Byd100fPowerDownMarker.RESTORE_CLEAR, Byd100fPowerDownMarker.restoreDecision(
            m.readBootId(), m.exists(), OTHER_BOOT, Boolean.TRUE));
        assertTrue(m.clear());
        assertFalse(m.exists());
        assertTrue(m.clear());
        // No temp files left behind.
        assertEquals(0, tmp.getRoot().list().length);
    }

    @Test
    public void invalidBootIdIsNeverWritten() {
        File f = new File(tmp.getRoot(), Byd100fPowerDownMarker.FILE_NAME);
        Byd100fPowerDownMarker m = new Byd100fPowerDownMarker(f);
        assertFalse(m.write(null, 1L));
        assertFalse(m.write("unknown-boot", 1L));
        assertFalse(m.exists());
    }

    @Test
    public void corruptRecordReadsAsNone() throws Exception {
        File f = new File(tmp.getRoot(), Byd100fPowerDownMarker.FILE_NAME);
        Files.write(f.toPath(), "garbage\n".getBytes(StandardCharsets.UTF_8));
        Byd100fPowerDownMarker m = new Byd100fPowerDownMarker(f);
        assertTrue(m.exists());
        assertNull(m.readBootId());
        assertEquals(Byd100fPowerDownMarker.RESTORE_CLEAR, Byd100fPowerDownMarker.restoreDecision(
            m.readBootId(), m.exists(), BOOT, Boolean.TRUE));
    }
}

package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Open trip telemetry uploads remain protected while SafeKeep is armed. */
public class SafeKeepTripTelemetryProtectionTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private Field engineField;
    private Field armedField;
    private Engine previousEngine;
    private boolean previousArmed;
    private Ledger ledger;

    @Before
    public void captureSafeKeepState() throws Exception {
        engineField = SafeKeep.class.getDeclaredField("engine");
        engineField.setAccessible(true);
        armedField = SafeKeep.class.getDeclaredField("armed");
        armedField.setAccessible(true);
        previousEngine = (Engine) engineField.get(null);
        previousArmed = armedField.getBoolean(null);
    }

    @After
    public void restoreSafeKeepState() throws Exception {
        engineField.set(null, previousEngine);
        armedField.setBoolean(null, previousArmed);
        if (ledger != null) ledger.close();
    }

    @Test
    public void pendingTripTelemetryRowProtectsItsPathAndIsRestoredAsAPin() throws Exception {
        ledger = new Ledger("jdbc:h2:mem:safekeep-trip-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        assertTrue(ledger.open());

        String path = new File(temporary.newFolder("trip"), "42.jsonl.gz").getAbsolutePath();
        Ledger.Item item = new Ledger.Item();
        item.destId = "nas";
        item.lane = "trips";
        item.kind = "TRIP_TELEMETRY";
        item.logicalKey = "telemetry:42";
        item.generation = 0;
        item.localPath = path;
        item.sizeBytes = 10L;
        item.mtime = System.currentTimeMillis();
        item.remotePath = "trips/42.jsonl.gz";
        item.pclass = 0;
        item.pscore = 0L;
        item.metaJson = "{}";
        item.createdAt = System.currentTimeMillis();
        assertTrue(ledger.insertIfAbsent(item) > 0L);

        Engine engine = new Engine(new Retention(), ledger);
        engineField.set(null, engine);
        armedField.setBoolean(null, true);
        engine.rebuildPins();

        assertTrue(engine.retention.isPinned(new File(path)));
        assertTrue(SafeKeep.isTripTelemetryWaitingToUpload(new File(path)));
        List<Ledger.Item> pending = ledger.pendingWithLocalFiles();
        assertEquals(1, pending.size());
        assertEquals(path, pending.get(0).localPath);
    }

    @Test
    public void armedSafeKeepWithoutAnEngineProtectsTripTelemetry() throws Exception {
        engineField.set(null, null);
        armedField.setBoolean(null, true);

        assertTrue(SafeKeep.isTripTelemetryWaitingToUpload(new File("42.jsonl.gz")));
    }

    @Test
    public void armedSafeKeepWithoutAnEngineDoesNotHoldAClip() throws Exception {
        engineField.set(null, null);
        armedField.setBoolean(null, true);

        assertFalse(SafeKeep.isWaitingToUpload(new File("clip-" + System.nanoTime() + ".mp4")));
    }
}

package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Failed files of a storage turned off, or of content no longer sent there, are not counted or retried, and not lost. */
public class LedgerFailedRetryTest {

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static SafeKeepConfig config(boolean nasOn, String... nasLanes) throws Exception {
        JSONArray routes = new JSONArray();
        for (String lane : nasLanes) routes.put(new JSONObject().put("lane", lane).put("dest", new JSONArray().put("nas")));
        return SafeKeepConfig.from(new JSONObject().put(SafeKeepConfig.SECTION, new JSONObject()
                .put("destinations", new JSONArray().put(new JSONObject().put("id", "nas").put("type", "webdav")
                        .put("name", "NAS").put("enabled", nasOn)))
                .put("routes", routes)));
    }

    private static void failed(Ledger ledger, String kind, String key, boolean manual) {
        Ledger.Item it = new Ledger.Item();
        it.destId = "nas";
        it.lane = "evidence";
        it.kind = kind;
        it.logicalKey = key;
        it.remotePath = key;
        it.manual = manual;
        ledger.markState(ledger.insertIfAbsent(it), Ledger.FAILED, "OTHER", "no");
    }

    @Test
    public void onlyFilesThatCanStillGoAreCountedAndRetried() throws Exception {
        Ledger ledger = new Ledger("jdbc:h2:file:" + new File(temp.getRoot(), "safekeep").getAbsolutePath());
        assertTrue(ledger.open());
        failed(ledger, "EVENT", "clip.mp4", false);
        failed(ledger, "EVENT", "asked.mp4", true);

        SafeKeepConfig off = config(false, "evidence");
        assertEquals(0, ledger.countFailed(off, SafeKeepConfig.Lane.EVIDENCE));
        assertEquals(0, ledger.retryFailed(off, null));

        // No rule for clips any more: only the one asked for by hand can go.
        assertEquals(1, ledger.countFailed(config(true, "trips"), SafeKeepConfig.Lane.EVIDENCE));

        // Turned on again: both are still there to retry.
        SafeKeepConfig on = config(true, "evidence");
        assertEquals(2, ledger.countFailed(on, SafeKeepConfig.Lane.EVIDENCE));
        assertEquals(0, ledger.countFailed(on, SafeKeepConfig.Lane.ARCHIVE));
        assertEquals(0, ledger.retryFailed(on, "other"));
        assertEquals(2, ledger.retryFailed(on, "nas"));
        assertEquals(0, ledger.countFailed(on, SafeKeepConfig.Lane.EVIDENCE));
        ledger.close();
    }

    @Test
    public void thumbnailsNoLongerSentAreLeftOut() throws Exception {
        Ledger ledger = new Ledger("jdbc:h2:file:" + new File(temp.getRoot(), "safekeep").getAbsolutePath());
        assertTrue(ledger.open());
        failed(ledger, "EVENT_SIDECAR", "clip.jpg", false);
        assertEquals(1, ledger.countFailed(config(true, "evidence"), SafeKeepConfig.Lane.EVIDENCE));
        SafeKeepConfig without = SafeKeepConfig.from(new JSONObject().put(SafeKeepConfig.SECTION, new JSONObject()
                .put("destinations", new JSONArray().put(new JSONObject().put("id", "nas").put("type", "webdav").put("name", "NAS")))
                .put("routes", new JSONArray().put(new JSONObject().put("lane", "evidence")
                        .put("dest", new JSONArray().put("nas")).put("includeSentryThumbnails", false)))));
        assertEquals(0, ledger.countFailed(without, SafeKeepConfig.Lane.EVIDENCE));
        assertEquals(0, ledger.retryFailed(without, null));
        ledger.close();
    }
}

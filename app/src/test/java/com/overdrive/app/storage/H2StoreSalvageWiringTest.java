package com.overdrive.app.storage;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Stores whose file path is fixed open through their salvage at start, as RoadSenseStore does (tested on
 * real files in RoadSenseStoreCorruptFileTest), so a corrupt file is replaced instead of staying dead.
 */
public class H2StoreSalvageWiringTest {

    @Test
    public void notificationLogOpensThroughItsSalvage() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/notifications/NotificationStore.java");
        assertTrue(body(src, "public void init() {").contains("storeSalvage.open("));
    }

    @Test
    public void dataUsageOpensThroughItsSalvage() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/monitor/DataUsageMonitor.java");
        assertTrue(body(src, "private void init() {").contains("storeSalvage.open("));
    }

    @Test
    public void roadSenseLabelsOpenThroughTheirSalvage() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/roadsense/label/GroundTruthStore.kt");
        assertTrue(body(src, "fun init() {").contains("storeSalvage.open("));
    }

    @Test
    public void roadSenseFetchesItsCrowdHazardsAgainAfterTheStoreFileWasReplaced() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/roadsense/RoadSenseController.kt");
        String start = body(src, "fun start() {");
        assertTrue(start.contains("if (store.takeFileReplaced()) tileCursor.clear()"));
        assertTrue(start.indexOf("store.init()") < start.indexOf("store.takeFileReplaced()"));
    }

    @Test
    public void deletingTheDataAlsoDeletesTheCorruptCopies() throws Exception {
        String notif = read("app/src/main/java/com/overdrive/app/notifications/NotificationStore.java");
        assertTrue(body(notif, "public int clear(long fromMs, long toMs) {")
                .contains("H2StoreSalvage.deleteIncidents(DB_PATH)"));
        String usage = read("app/src/main/java/com/overdrive/app/monitor/DataUsageMonitor.java");
        assertTrue(body(usage, "public boolean resetHistory() {")
                .contains("H2StoreSalvage.deleteIncidents(DB_PATH)"));
        String labels = read("app/src/main/java/com/overdrive/app/roadsense/label/GroundTruthStore.kt");
        assertTrue(body(labels, "fun deleteAll(): Int {").contains("H2StoreSalvage.deleteIncidents(DB_PATH)"));
    }

    private static String body(String src, String opening) {
        int start = src.indexOf(opening);
        assertTrue("missing " + opening, start >= 0);
        int depth = 0;
        for (int i = src.indexOf('{', start); i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return src.substring(start, i + 1);
        }
        throw new AssertionError("unbalanced " + opening);
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}

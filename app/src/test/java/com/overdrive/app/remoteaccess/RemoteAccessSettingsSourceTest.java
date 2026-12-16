package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.config.BluetoothKeepAlivePolicy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Random;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/**
 * A settings source holds exactly while read() would derive the same settings from the config:
 * any change to the remoteAccess section (value, type, key, nesting), to the keep-alive answer
 * or to the DI5 fallback detail releases it; changes elsewhere in the config do not.
 */
public class RemoteAccessSettingsSourceTest {

    private static JSONObject config() throws Exception {
        JSONObject section = new JSONObject()
                .put("enabled", true).put("deviceAddress", "AA:BB:CC:DD:EE:01").put("deviceName", "Phone")
                .put("lockEnabled", true).put("keyFobEnabled", true).put("advancedMode", true)
                .put("windowMs", 8000).put("dwellMs", 3000).put("revision", 7L)
                .put("proximitySafeZoneIds", new JSONArray().put("home"))
                .put("parkedBluetoothSafeZoneEnabled", true)
                .put("phones", new JSONArray()
                        .put(new JSONObject().put("address", "AA:BB:CC:DD:EE:01").put("name", "Phone")
                                .put("enabled", true).put("nearThreshold", -10).put("awayThreshold", -30))
                        .put(new JSONObject().put("address", "AA:BB:CC:DD:EE:02").put("name", "Other")
                                .put("enabled", false).put("nearThreshold", -12).put("awayThreshold", -24)));
        return new JSONObject()
                .put(RemoteAccessSettings.SECTION, section)
                .put(BluetoothKeepAlivePolicy.SECTION, new JSONObject().put(BluetoothKeepAlivePolicy.KEY, true))
                .put("trips", new JSONObject().put("count", 1));
    }

    /** What read() derives from this config. */
    private static JSONObject read(JSONObject config) {
        return RemoteAccessSettings.read(config.optJSONObject(RemoteAccessSettings.SECTION),
                BluetoothKeepAlivePolicy.enabled(config));
    }

    private static RemoteAccessSettingsSource derived(JSONObject config) throws Exception {
        RemoteAccessSettingsSource source = RemoteAccessSettingsSource.of(config);
        assertNotNull(source);
        assertEquals(canonical(read(config)), canonical(source.settings()));
        return source;
    }

    @Test public void aSourceDerivesWhatReadDerivesAndHoldsWhileTheConfigDoes() throws Exception {
        JSONObject config = config();
        RemoteAccessSettingsSource source = RemoteAccessSettingsSource.of(config);
        assertFalse("not before its settings are derived", source.holdsThisSource(config));
        JSONObject settings = source.settings();
        assertEquals(canonical(read(config)), canonical(settings));
        assertTrue(settings.getBoolean("enabled") && settings.getBoolean("keepBluetoothOn"));
        assertTrue(source.holdsThisSource(config));
        // Changes outside the inputs keep it.
        config.getJSONObject("trips").put("count", 2);
        config.put("vehicle", new JSONObject().put("driveSide", "lhd"));
        assertTrue(source.holdsThisSource(config));
    }

    @Test public void everyChangeToTheSectionReleasesTheSource() throws Exception {
        String[] edits = {"value", "type", "added", "removed", "nested", "array", "arrayOrder", "absent",
                "notAnObject"};
        for (String edit : edits) {
            JSONObject config = config();
            RemoteAccessSettingsSource source = derived(config);
            JSONObject section = config.getJSONObject(RemoteAccessSettings.SECTION);
            switch (edit) {
                case "value": section.put("lockEnabled", false); break;
                case "type": section.put("windowMs", 8000L); break; // same number, different type
                case "added": section.put("cooldownMs", 20000); break;
                case "removed": section.remove("dwellMs"); break;
                case "nested":
                    section.getJSONArray("phones").getJSONObject(1).put("awayThreshold", -25);
                    break;
                case "array": section.getJSONArray("proximitySafeZoneIds").put("work"); break;
                case "arrayOrder": {
                    JSONArray phones = section.getJSONArray("phones");
                    section.put("phones", new JSONArray().put(phones.get(1)).put(phones.get(0)));
                    break;
                }
                case "absent": config.remove(RemoteAccessSettings.SECTION); break;
                default: config.put(RemoteAccessSettings.SECTION, "corrupt");
            }
            assertFalse(edit, source.holdsThisSource(config));
        }
    }

    @Test public void theKeepAliveAnswerAndTheFallbackDetailAreInputsToo() throws Exception {
        JSONObject config = config();
        RemoteAccessSettingsSource source = derived(config);
        config.getJSONObject(BluetoothKeepAlivePolicy.SECTION).put(BluetoothKeepAlivePolicy.KEY, false);
        assertFalse(source.holdsThisSource(config));

        // A persisted invalid DI5 value falls back to its default and leaves a detail behind; a
        // different detail left by another read must release a source derived before it.
        RemoteAccessSettings.resetDi5PersistedFallbackForTest();
        try {
            JSONObject first = config();
            first.getJSONObject(RemoteAccessSettings.SECTION)
                    .put(RemoteAccessSettings.DI5_LOCK_SETTINGS_EXPLICIT_KEY, true)
                    .put(RemoteAccessSettings.DI5_LOCK_RAILS_KEY, "bogus");
            RemoteAccessSettingsSource firstSource = derived(first);
            assertEquals("di5LockRails=bogus", RemoteAccessSettings.di5PersistedFallbackDetail());
            assertTrue(firstSource.holdsThisSource(first));
            JSONObject second = new JSONObject(first.toString());
            second.getJSONObject(RemoteAccessSettings.SECTION).put(RemoteAccessSettings.DI5_LOCK_RAILS_KEY, "other");
            derived(second);
            assertFalse(firstSource.holdsThisSource(first));
        } finally {
            RemoteAccessSettings.resetDi5PersistedFallbackForTest();
        }
    }

    @Test public void aValueWithNoExactCopyGivesNoSource() throws Exception {
        JSONObject config = config();
        config.getJSONObject(RemoteAccessSettings.SECTION).put("unexpected", new StringBuilder("mutable"));
        assertNull(RemoteAccessSettingsSource.of(config));
        assertNull(RemoteAccessSettingsSource.of(null));
        // No section at all is a source: read() derives the defaults from it.
        JSONObject empty = new JSONObject();
        RemoteAccessSettingsSource none = derived(empty);
        assertTrue(none.holdsThisSource(new JSONObject().put("trips", 1)));
        assertFalse(none.holdsThisSource(config()));
    }

    @Test public void wheneverASourceHoldsReadDerivesItsSettingsAgain() throws Exception {
        Random random = new Random(1205L);
        JSONObject config = config();
        RemoteAccessSettingsSource source = derived(config);
        JSONObject settings = source.settings();
        int held = 0, released = 0;
        for (int step = 0; step < 4000; step++) {
            JSONObject section = config.optJSONObject(RemoteAccessSettings.SECTION);
            if (section == null) {
                section = config().getJSONObject(RemoteAccessSettings.SECTION);
                config.put(RemoteAccessSettings.SECTION, section);
            }
            switch (random.nextInt(9)) {
                case 0: section.put("lockEnabled", random.nextBoolean()); break; // often a no-op
                case 1: section.put("windowMs", random.nextBoolean() ? 8000 : 9000); break;
                case 2: section.put("revision", random.nextBoolean() ? 7L : 8L); break;
                case 3: section.getJSONArray("phones").getJSONObject(0)
                        .put("nearThreshold", random.nextBoolean() ? -10 : -11); break;
                case 4: config.getJSONObject(BluetoothKeepAlivePolicy.SECTION)
                        .put(BluetoothKeepAlivePolicy.KEY, random.nextInt(4) != 0); break;
                case 5: config.getJSONObject("trips").put("count", step); break;
                case 6: if (random.nextInt(20) == 0) config.remove(RemoteAccessSettings.SECTION); break;
                case 7: section.put("enabled", random.nextInt(6) != 0); break;
                default: section.put("deviceName", random.nextBoolean() ? "Phone" : "Phone ");
            }
            if (source.holdsThisSource(config)) {
                held++;
                assertEquals("step " + step, canonical(settings), canonical(read(config)));
            } else {
                released++;
                source = derived(config);
                settings = source.settings();
            }
        }
        assertTrue(held > 500 && released > 500);
    }

    @Test public void theHandlerSkipsOnlyWhenEveryInputOfItsComparisonIsUnchanged() throws Exception {
        String handler = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        int refresh = handler.indexOf("    private static void refreshSettings() throws Exception {");
        String body = handler.substring(refresh, handler.indexOf("\n    }\n", refresh));
        assertTrue(body.contains(
                "if (matchedSource == null || matchedConfig != config || !matchedSource.isCurrent()\n"
                + "                || requireAwayBeforeDisconnect != requireAwayBeforeDisconnect(config)\n"
                + "                || !java.util.Objects.equals(presenceModeGeneration, "
                + "DiLink5Platform.currentActiveModeGeneration())) {"));
        // Otherwise the comparison and reset are as before; only an equal comparison is remembered.
        int compare = body.indexOf("if (!disk.toString().equals(config.toString())\n"
                + "                    || requireAwayBeforeDisconnect != requireAwayBeforeDisconnect(disk)\n"
                + "                    || !java.util.Objects.equals(presenceModeGeneration, "
                + "DiLink5Platform.currentActiveModeGeneration())) {\n"
                + "                reset(disk);\n"
                + "            } else if (source != null) {\n"
                + "                matchedSource = source;\n"
                + "                matchedConfig = config;\n");
        assertTrue(compare > body.indexOf("matchedSource = null;"));
        assertTrue(body.indexOf("syncAutomationRosterLocked();") > compare);
        // The handler never edits its config in place, which the identity check relies on.
        assertFalse(handler.contains("config.put("));
        assertFalse(handler.contains("config.remove("));
        assertEquals(2, count(handler, "config = "));
        assertTrue(handler.contains("        config = new JSONObject(next.toString());"));
    }

    /** Order-independent text of a JSON value (the JVM org.json keeps no key order). */
    private static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.TreeSet<String> keys = new java.util.TreeSet<>();
            for (java.util.Iterator<String> it = object.keys(); it.hasNext(); ) keys.add(it.next());
            StringBuilder text = new StringBuilder("{");
            for (String key : keys) text.append(key).append('=').append(canonical(object.get(key))).append(',');
            return text.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            StringBuilder text = new StringBuilder("[");
            for (int i = 0; i < array.length(); i++) text.append(canonical(array.get(i))).append(',');
            return text.append(']').toString();
        }
        return value.getClass().getSimpleName() + ":" + value;
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) n++;
        return n;
    }

    private static String readRepositoryFile(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) {
            path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        }
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}

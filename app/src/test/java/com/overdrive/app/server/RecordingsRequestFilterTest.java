package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public class RecordingsRequestFilterTest {
    @Test
    public void listAndPlaylistKeepAllFiltersIncludingParking() {
        Map<String, String> params = new HashMap<>();
        params.put("type", " NORMAL, oem_dashcam, Proximity, custom ");
        params.put("date", "2026-11-30");
        params.put("class", " PERSON, Vehicle ");
        params.put("severity", "alert, critical");
        params.put("proximity", "close");
        params.put("place", "Marina Bay+");
        params.put("placeContains", "BAY");
        params.put("country", "SG");
        params.put("storage", "sd_card, usb");
        params.put("parkingSessionId", "park_123");
        params.put("camera", "Front, rear, invalid");
        params.put("minConfidence", "0.5");

        RecordingsIndex.Filter full = RecordingsApiHandler.buildFilter(params, true);
        assertNull(full.type);
        assertEquals(Set.of("normal", "oemDashcam", "proximity", "custom"), full.types);
        assertEquals("2026-11-30", full.date);
        assertEquals(Set.of("person", "vehicle"), full.classes);
        assertEquals(Set.of("ALERT", "CRITICAL"), full.severities);
        assertEquals(Set.of("CLOSE"), full.proximities);
        assertEquals("marina bay+", full.place);
        assertEquals("bay", full.placeContains);
        assertEquals("sg", full.country);
        assertEquals(Set.of("SD_CARD", "USB"), full.storages);
        assertEquals("park_123", full.parkingSessionId);
        assertEquals(Set.of("front", "rear"), full.cameras);
        assertEquals(Double.valueOf(0.5), full.minConfidence);

        // Place buckets retain their previous scope, not the current chip or parking selection.
        RecordingsIndex.Filter places = RecordingsApiHandler.buildFilter(params, false);
        assertNull(places.place);
        assertNull(places.parkingSessionId);
        assertNull(places.cameras);
        assertNull(places.minConfidence);
        assertEquals(full.types, places.types);
        assertEquals(full.date, places.date);
        assertEquals(full.classes, places.classes);
        assertEquals(full.severities, places.severities);
        assertEquals(full.proximities, places.proximities);
        assertEquals(full.placeContains, places.placeContains);
        assertEquals(full.country, places.country);
        assertEquals(full.storages, places.storages);
    }

    @Test
    public void rawFiltersStillGateReconciliationEvenWhenInvalid() {
        Map<String, String> params = new HashMap<>();
        params.put("page", "1");
        params.put("pageSize", "12");
        params.put("unwatchedOnly", "1");
        assertTrue(RecordingsApiHandler.isUnfilteredRequest(params));
        for (String key : new String[] {"type", "date", "class", "severity", "proximity",
                "place", "placeContains", "country", "storage", "parkingSessionId",
                "camera", "minConfidence"}) {
            params.put(key, "  ");
            assertTrue(key, RecordingsApiHandler.isUnfilteredRequest(params));
            params.put(key, "invalid!");
            assertFalse(key, RecordingsApiHandler.isUnfilteredRequest(params));
            params.remove(key);
        }
        params.put("type", "normal");
        params.put("parkingSessionId", "../invalid");
        params.put("camera", "invalid");
        params.put("minConfidence", "NaN");
        RecordingsIndex.Filter filter = RecordingsApiHandler.buildFilter(params, true);
        assertEquals("normal", filter.type);
        assertNull(filter.types);
        assertNull(filter.parkingSessionId);
        assertNull(filter.cameras);
        assertNull(filter.minConfidence);
    }

    @Test
    public void pageSizeDefaultsAndBoundsAreShared() {
        assertEquals(12, RecordingsApiHandler.pageSize(Map.of()));
        assertEquals(12, RecordingsApiHandler.pageSize(Map.of("pageSize", "broken")));
        assertEquals(12, RecordingsApiHandler.pageSize(Map.of("pageSize", "")));
        assertEquals(1, RecordingsApiHandler.pageSize(Map.of("pageSize", "-1")));
        assertEquals(30, RecordingsApiHandler.pageSize(Map.of("pageSize", "30")));
        assertEquals(200, RecordingsApiHandler.pageSize(Map.of("pageSize", "201")));
    }

    @Test
    public void groupEventIsAListAndPlaylistModeNotAFilter() {
        Map<String, String> params = new HashMap<>();
        params.put("group", "event");
        assertTrue(RecordingsApiHandler.buildFilter(params, true).groupEvents);
        // Place chips keep counting files.
        assertFalse(RecordingsApiHandler.buildFilter(params, false).groupEvents);
        // Repair-on-read still runs for an unfiltered Events list.
        assertTrue(RecordingsApiHandler.isUnfilteredRequest(params));
        // The echo is the mode applied: "video" when recording_pairs is missing.
        RecordingsIndex.Filter f = RecordingsApiHandler.buildFilter(params, true);
        assertEquals("event", RecordingsApiHandler.applyGroup(params, f, true));
        assertEquals("video", RecordingsApiHandler.applyGroup(params, f, false));
        assertFalse(f.groupEvents);
        // No group parameter: no echo, so today's replies stay byte for byte the same.
        assertNull(RecordingsApiHandler.applyGroup(new HashMap<>(), f, true));
        params.put("group", "video");
        assertFalse(RecordingsApiHandler.buildFilter(params, true).groupEvents);
        assertEquals("video", RecordingsApiHandler.applyGroup(params, f, true));
    }
}

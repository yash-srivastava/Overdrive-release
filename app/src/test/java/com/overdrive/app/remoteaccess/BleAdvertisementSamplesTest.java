package com.overdrive.app.remoteaccess;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class BleAdvertisementSamplesTest {
    @Test public void diagnosticAllowsDisabledOrKeyFobOnlyMonitoring() throws Exception {
        JSONObject settings = new JSONObject().put("enabled", false);
        assertTrue(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
        settings.put("enabled", true).put("keyFobEnabled", true)
                .put("phones", new JSONArray());
        assertTrue(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
        settings.getJSONArray("phones").put(new JSONObject().put("enabled", false));
        assertTrue(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
        assertFalse(BleAdvertisementProbe.allowsDiagnostic(settings, true, false));
        assertFalse(BleAdvertisementProbe.allowsDiagnostic(settings, false, true));
        settings.getJSONArray("phones").put(new JSONObject().put("enabled", true));
        settings.put("keepBluetoothOn", false);
        assertFalse(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
        settings.put("phones", new JSONArray()).put("keyFobEnabled", false);
        assertFalse(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
    }

    @Test public void diagnosticRejectsUnknownRosterWhileMonitoring() throws Exception {
        JSONObject settings = new JSONObject().put("enabled", true).put("keyFobEnabled", true);
        assertFalse(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
        settings.put("phones", new JSONArray().put(new JSONObject()));
        assertFalse(BleAdvertisementProbe.allowsDiagnostic(settings, false, false));
    }

    @Test public void ignoresOldFutureAndInvalidReadings() {
        BleAdvertisementSamples samples = new BleAdvertisementSamples(100, 200);
        samples.add(99, -40);
        samples.add(201, -40);
        samples.add(120, 127);
        samples.add(120, -128);
        BleAdvertisementSamples.Result result = samples.finish();
        assertFalse(result.failed);
        assertEquals(0, result.count);
        assertNull(result.latestRssi);
    }

    @Test public void usesLatestTimestampRatherThanCallbackOrder() {
        BleAdvertisementSamples samples = new BleAdvertisementSamples(100, 200);
        samples.add(180, -42);
        samples.add(110, -75);
        BleAdvertisementSamples.Result result = samples.finish();
        assertEquals(2, result.count);
        assertEquals(Integer.valueOf(-42), result.latestRssi);
        samples.add(190, -30);
        assertEquals(Integer.valueOf(-42), samples.finish().latestRssi);
    }

    @Test public void failureDiscardsPreviouslyReceivedSamples() {
        BleAdvertisementSamples samples = new BleAdvertisementSamples(100, 200);
        samples.add(120, -42);
        samples.fail();
        samples.add(130, -30);
        BleAdvertisementSamples.Result result = samples.finish();
        assertTrue(result.failed);
        assertEquals(0, result.count);
        assertNull(result.latestRssi);
    }
}

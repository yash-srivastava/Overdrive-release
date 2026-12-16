package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.Test;

/**
 * Two ways the Sentry step-up was skipped: a higher low-battery cutoff through
 * /api/surveillance/config (Sentry then stops sooner), and a quick control whose api step turns
 * Sentry off through that route (the phone got a 428 mid-run instead of one prompt up front).
 */
public class SentryOffGapsTest {

    @Test
    public void aHigherLowBatteryCutoffAsks() throws Exception {
        assertTrue(SurveillanceApiHandler.raisesLowSocCutoff(cutoff(20), 10));
        assertTrue(SurveillanceApiHandler.raisesLowSocCutoff(cutoff(5), 0));    // off -> on
        assertFalse(SurveillanceApiHandler.raisesLowSocCutoff(cutoff(10), 10)); // unchanged
        assertFalse(SurveillanceApiHandler.raisesLowSocCutoff(cutoff(5), 10));  // lower: Sentry runs longer
        assertFalse(SurveillanceApiHandler.raisesLowSocCutoff(new JSONObject(), 0));
    }

    @Test
    public void theCutoffIsReadTheWaySavingReadsIt() throws Exception {
        // Clamped to 30, and a value that isn't a number saves as 10, so it counts as 10 here too.
        assertEquals(30, SurveillanceApiHandler.requestedLowSocCutoff(cutoff(90)));
        assertEquals(0, SurveillanceApiHandler.requestedLowSocCutoff(cutoff(-4)));
        assertEquals(10, SurveillanceApiHandler.requestedLowSocCutoff(
                new JSONObject().put("lowSocCutoffPercent", "abc")));
        assertTrue(SurveillanceApiHandler.raisesLowSocCutoff(
                new JSONObject().put("lowSocCutoffPercent", "abc"), 0));
        assertEquals(-1, SurveillanceApiHandler.requestedLowSocCutoff(new JSONObject()));
    }

    @Test
    public void theConfigRouteAsksBeforeSavingAndSavesTheSameValue() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java");
        int gate = api.indexOf("String ask = configStepUpText(parseOrEmpty(body));");
        int save = api.indexOf("handleConfigPost(out, body);", gate);
        assertTrue(gate > 0 && save > gate);
        assertTrue(api.contains("int pct = requestedLowSocCutoff(configJson);"));
    }

    @Test
    public void aHigherCutoffSaysWhatItDoesNotTurnSentryOff() throws Exception {
        assertEquals("stepup.turn_off_sentry", SurveillanceApiHandler.configStepUpKey(
                new JSONObject().put("surveillanceEnabled", false), 10));
        assertEquals("stepup.stop_sentry_sooner", SurveillanceApiHandler.configStepUpKey(cutoff(25), 10));
        assertNull(SurveillanceApiHandler.configStepUpKey(cutoff(5), 10));
        JSONObject en = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        assertTrue(en.getJSONObject("stepup").getString("stop_sentry_sooner").length() > 0);
    }

    @Test
    public void aQuickControlThatStopsSentryThroughTheConfigRouteAsksOnce() throws Exception {
        java.lang.reflect.Method need = KeymapApiHandler.class.getDeclaredMethod(
                "stepUpNeed", JSONObject.class, int.class);
        need.setAccessible(true);
        JSONObject off = apiStep(new JSONObject().put("surveillanceEnabled", false));
        assertEquals("run", need.invoke(null, off, 8));
        JSONObject sooner = apiStep(cutoff(30));
        assertEquals("run", need.invoke(null, sooner, 8));
        JSONObject sensitivity = apiStep(new JSONObject().put("sensitivity", "high"));
        assertNull(need.invoke(null, sensitivity, 8));
        JSONObject read = apiStep(new JSONObject().put("surveillanceEnabled", false)).put("method", "GET");
        assertNull(need.invoke(null, read, 8));
    }

    private static JSONObject cutoff(int pct) throws Exception {
        return new JSONObject().put("lowSocCutoffPercent", pct);
    }

    private static JSONObject apiStep(JSONObject body) throws Exception {
        return new JSONObject().put("kind", "api").put("method", "POST")
                .put("path", "/api/surveillance/config").put("body", body.toString());
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}

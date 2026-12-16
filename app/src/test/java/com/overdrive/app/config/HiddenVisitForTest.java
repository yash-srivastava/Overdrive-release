package com.overdrive.app.config;

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

/** {@link ServiceVisit}'s package-private test seams, for tests in other packages. */
public final class HiddenVisitForTest {
    private HiddenVisitForTest() {}

    /**
     * Other processes' view (the app process): the shared config holds an active hidden visit that keeps [keep] (null:
     * the defaults). Starts from a fresh state, so the next read sees it.
     */
    public static void hiddenInConfig(JSONObject keep) throws Exception {
        JSONObject section = new JSONObject()
                .put("enabled", true)
                .put("hidden", true)
                .put("ending", false)
                .put("endsAtEpochMs", System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1));
        if (keep != null) section.put("keep", keep);
        ServiceVisit.resetForTest();
        ServiceVisit.configSourceForTest(() -> section);
    }

    /** The shared config holds no visit. Starts from a fresh state, so the next read sees it. */
    public static void noVisitInConfig() {
        ServiceVisit.resetForTest();
        ServiceVisit.configSourceForTest(() -> null);
    }

    /** Back to the defaults: nothing hidden, no listeners, the real config. */
    public static void reset() {
        ServiceVisit.resetForTest();
    }
}

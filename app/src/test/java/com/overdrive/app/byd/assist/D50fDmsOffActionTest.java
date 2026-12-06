package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationCategories;
import com.overdrive.app.automation.action.Action;
import com.overdrive.app.automation.action.Actions;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1252: "Driver monitoring off" as an automation action, a fallback to the ignition opt-in. */
public class D50fDmsOffActionTest {

    @Test
    public void actionIsOfferedAndCategorised() {
        Action action = new Actions().getAction("dmsOff");
        assertTrue(action != null);
        assertEquals(AutomationCategories.ADAS_SAFETY, AutomationCategories.forId("dmsOff"));
    }

    @Test
    public void requestNowNeedsNoOptInButKeepsTheSafetyRules() throws Exception {
        String applier = read("app/src/main/java/com/overdrive/app/byd/assist/D50fDmsOffApplier.java");
        assertTrue(applier.contains("return MANUAL.get() == Boolean.TRUE || optedIn(DiLink5AssistOffProfile.KEY_DMS);"));
        assertTrue(applier.contains("if (!MANUAL_RUNNING.compareAndSet(false, true)) return false;"));
        assertTrue(applier.contains("Thread t = new Thread(r, \"D50fDmsOffNow\");"));
        // Same pass as the ignition one: runDms waits for readiness and stationary, verifies by readback.
        assertTrue(applier.contains("runDms(app, cycle);"));
        String api = read("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        assertTrue(api.contains("cleanPath.equals(\"/api/vehicle/dms-off\") && method.equals(\"POST\")"));
        assertTrue(api.contains("D50fDmsOffApplier.available()"));
        JSONObject server = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        assertTrue(server.getJSONObject("automation").has("dms_off"));
        assertTrue(server.getJSONObject("errors").has("dms_off_not_supported"));
        assertTrue(server.getJSONObject("messages").has("dms_off_requested"));
        assertFalse(read("app/src/main/java/com/overdrive/app/voice/daemon/VoiceExecutionPolicy.java")
                .contains("\"dmsOff\""));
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

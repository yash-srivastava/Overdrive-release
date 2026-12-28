package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1252: D50F DMS / SLW off works in any ingestion mode (DiLink 5 mode breaks the Seal's cameras). */
public class D50fAssistOffContractTest {

    @Test
    public void d50fModelMatchesTheSealHeadUnitOnly() {
        assertTrue(D50fDmsOffApplier.isD50fModel("D50F_LC for BYD AUTO"));
        assertTrue(D50fDmsOffApplier.isD50fModel(" d50f_lc "));
        assertFalse(D50fDmsOffApplier.isD50fModel("DI5_SEALION7"));
        assertFalse(D50fDmsOffApplier.isD50fModel(""));
        assertFalse(D50fDmsOffApplier.isD50fModel(null));
    }

    @Test
    public void availabilityNoLongerRequiresDiLink5Mode() throws Exception {
        String applier = read("app/src/main/java/com/overdrive/app/byd/assist/D50fDmsOffApplier.java");
        String available = applier.substring(applier.indexOf("public static boolean available()"));
        available = available.substring(0, available.indexOf('}'));
        assertTrue(available.contains("return isD50fPlatform();"));
        assertFalse(available.contains("DiLink5Platform.isSelected()"));
        assertTrue(applier.contains("public static final String KEY_SLW = \"assistOffSlw\";"));
        assertTrue(applier.contains("collector.setSpeedLimitWarning(false)"));
    }

    @Test
    public void ignitionHooksRunOutsideDiLink5ModeInOneProcess() throws Exception {
        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(collector.contains("D50fDmsOffApplier.isD50fPlatform()\n"
                + "                && (isDiLink5Vehicle() ? isDiLink5ProducerActive() : !isMainAppProcess())) {"));
        assertTrue(collector.contains("public Boolean readSpeedLimitWarningNow()"));
        // The Sealion 7 block no longer schedules the D50F applier (no double run).
        String di5Block = collector.substring(collector.indexOf(
                "if (wasOn != isOn && isDiLink5ProducerActive()) {"));
        di5Block = di5Block.substring(0, di5Block.indexOf("// D50F DMS / SLW off"));
        assertFalse(di5Block.contains("D50fDmsOffApplier"));
    }

    @Test
    public void apiAndUiCarryTheSlwToggle() throws Exception {
        assertTrue(D50fDmsOffApplier.KEY_SLW.equals(DiLink5AssistOffProfile.KEY_SLW));
        String handler = read("app/src/main/java/com/overdrive/app/server/SurveillanceApiHandler.java");
        assertTrue(handler.contains("DiLink5AssistOffProfile\n                .fromVehicle(vehicleConfig).toJson()"));
        assertTrue(handler.contains("DiLink5AssistOffGate.Control.values()"));
        assertTrue(handler.contains("assistOff must name at least one of cpd, lda, elka, dms, slw"));
        String js = read("app/src/main/assets/web/shared/surveillance.js");
        assertTrue(js.contains(
                "_assistOffControls: ['cpd', 'lda', 'elka', 'dms', 'slw', 'chime', 'whileDriving'],"));
        String html = read("app/src/main/assets/web/local/surveillance.html");
        assertTrue(html.contains("id=\"survAssistOffSlw\""));
        assertTrue(html.contains("SurvSettings.toggleAssistOff('slw')"));
        JSONObject surveillance = new JSONObject(read("app/src/main/assets/web/i18n/en.json"))
                .getJSONObject("surveillance");
        for (String key : new String[] {"assist_off_slw", "assist_off_slw_desc",
                "assist_off_section_d50f", "assist_off_dms_desc_d50f"}) {
            assertTrue("Missing surveillance." + key, surveillance.has(key));
        }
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
